locals {
  pod_identity_trust = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Service = "pods.eks.amazonaws.com" }
      Action    = ["sts:AssumeRole", "sts:TagSession"]
    }]
  })
}

resource "aws_iam_role" "load_balancer" {
  name               = "${local.name}-lbc"
  assume_role_policy = local.pod_identity_trust
}
resource "aws_iam_role_policy" "load_balancer" {
  role   = aws_iam_role.load_balancer.name
  policy = file("${path.module}/lbc-iam-policy.json")
}
resource "aws_eks_pod_identity_association" "load_balancer" {
  cluster_name    = module.eks.cluster_name
  namespace       = "kube-system"
  service_account = "aws-load-balancer-controller"
  role_arn        = aws_iam_role.load_balancer.arn
}

resource "aws_iam_role" "routing_reader" {
  name               = "${local.name}-route-reader"
  assume_role_policy = local.pod_identity_trust
}
resource "aws_iam_role_policy" "routing_reader" {
  name = "describe-alb-observations"
  role = aws_iam_role.routing_reader.name
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect = "Allow"
      Action = [
        "elasticloadbalancing:DescribeLoadBalancers",
        "elasticloadbalancing:DescribeListeners",
        "elasticloadbalancing:DescribeRules",
        "elasticloadbalancing:DescribeTargetGroups",
        "elasticloadbalancing:DescribeTargetHealth",
        "elasticloadbalancing:DescribeTags"
      ]
      Resource  = "*"
      Condition = { StringEquals = { "aws:RequestedRegion" = var.region } }
    }]
  })
}
resource "aws_eks_pod_identity_association" "routing_reader" {
  for_each        = toset(["control-plane", "argo-rollouts"])
  cluster_name    = module.eks.cluster_name
  namespace       = each.key == "argo-rollouts" ? "argo-rollouts" : "release-system"
  service_account = each.key
  role_arn        = aws_iam_role.routing_reader.arn
}

resource "aws_ecr_repository" "images" {
  for_each             = var.publish_repositories ? local.repositories : toset([])
  name                 = each.value
  image_tag_mutability = "IMMUTABLE_WITH_EXCLUSION"

  # Cosign's legacy signature/attestation tags may be updated after signing.
  image_tag_mutability_exclusion_filter {
    filter      = "sha256-*"
    filter_type = "WILDCARD"
  }
  image_scanning_configuration {
    scan_on_push = true
  }
  encryption_configuration {
    encryption_type = "AES256"
  }
}

resource "aws_iam_role" "publisher" {
  count = var.publish_repositories ? 1 : 0
  name  = "${local.name}-publisher"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Federated = var.github_oidc_provider_arn }
      Action    = "sts:AssumeRoleWithWebIdentity"
      Condition = {
        StringEquals = {
          "token.actions.githubusercontent.com:aud" = "sts.amazonaws.com"
          "token.actions.githubusercontent.com:sub" = "repo:${var.github_repository}:environment:release-publish-${var.environment}:workflow_ref:${var.github_repository}/.github/workflows/publish.yml@refs/heads/${var.github_branch}"
        }
      }
    }]
  })
  lifecycle {
    precondition {
      condition     = can(regex("^arn:[^:]+:iam::${var.account_id}:oidc-provider/token\\.actions\\.githubusercontent\\.com$", var.github_oidc_provider_arn))
      error_message = "Supply the AWS GitHub OIDC provider ARN in this account."
    }
  }
}
resource "aws_iam_role_policy" "publisher" {
  count = var.publish_repositories ? 1 : 0
  name  = "push-approved-repositories"
  role  = aws_iam_role.publisher[0].name
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect = "Allow", Action = ["ecr:GetAuthorizationToken"], Resource = "*"
      },
      {
        Effect = "Allow"
        Action = ["ecr:BatchCheckLayerAvailability", "ecr:BatchGetImage", "ecr:CompleteLayerUpload", "ecr:DescribeImages",
        "ecr:GetDownloadUrlForLayer", "ecr:InitiateLayerUpload", "ecr:PutImage", "ecr:UploadLayerPart"]
        Resource = [for repo in aws_ecr_repository.images : repo.arn]
      }
    ]
  })
}

resource "aws_iam_role" "ebs_csi" {
  name               = "${local.name}-ebs-csi"
  assume_role_policy = local.pod_identity_trust
}
resource "aws_iam_role_policy_attachment" "ebs_csi" {
  role       = aws_iam_role.ebs_csi.name
  policy_arn = "arn:${data.aws_partition.current.partition}:iam::aws:policy/service-role/AmazonEBSCSIDriverPolicy"
}
resource "aws_iam_role" "admission" {
  name               = "${local.name}-admission"
  assume_role_policy = local.pod_identity_trust
}
resource "aws_iam_role_policy" "admission" {
  name = "read-release-images"
  role = aws_iam_role.admission.name
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect = "Allow", Action = "ecr:GetAuthorizationToken", Resource = "*"
      },
      {
        Effect = "Allow", Action = ["ecr:BatchGetImage", "ecr:BatchCheckLayerAvailability", "ecr:GetDownloadUrlForLayer"]
        Resource = [for name in local.repositories :
          "arn:${data.aws_partition.current.partition}:ecr:${var.region}:${var.account_id}:repository/${name}"
        ]
      }
    ]
  })
}
resource "aws_eks_pod_identity_association" "admission" {
  cluster_name    = module.eks.cluster_name
  namespace       = "kyverno"
  service_account = "kyverno-admission-controller"
  role_arn        = aws_iam_role.admission.arn
}

resource "aws_iam_role" "gitops_read" {
  count = var.publish_repositories ? 1 : 0
  name  = "${local.name}-gitops-read"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Federated = var.github_oidc_provider_arn }
      Action    = "sts:AssumeRoleWithWebIdentity"
      Condition = {
        StringEquals = {
          "token.actions.githubusercontent.com:aud" = "sts.amazonaws.com"
          "token.actions.githubusercontent.com:sub" = "repo:${var.github_repository}:environment:release-gitops-${var.environment}:workflow_ref:${var.github_repository}/.github/workflows/gitops.yml@refs/heads/${var.github_branch}"
        }
      }
    }]
  })
}
resource "aws_iam_role_policy" "gitops_read" {
  count = var.publish_repositories ? 1 : 0
  name  = "verify-release-repositories"
  role  = aws_iam_role.gitops_read[0].name
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      { Effect = "Allow", Action = ["ecr:GetAuthorizationToken"], Resource = "*" },
      {
        Effect   = "Allow"
        Action   = ["ecr:BatchGetImage", "ecr:BatchCheckLayerAvailability", "ecr:GetDownloadUrlForLayer"]
        Resource = [for repo in aws_ecr_repository.images : repo.arn]
      }
    ]
  })
}
