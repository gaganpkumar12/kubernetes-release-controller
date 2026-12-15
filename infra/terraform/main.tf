data "aws_availability_zones" "available" {
  state = "available"
}
data "aws_partition" "current" {}

locals {
  name       = "release-${var.environment}-${var.cell_id}"
  student    = var.capacity_profile == "student"
  az_count   = local.student ? 2 : 3
  azs        = slice(data.aws_availability_zones.available.names, 0, local.az_count)
  node_types = coalesce(var.node_instance_types, local.student ? ["t3.large"] : ["m7i.large"])
  repositories = toset(concat(
    ["release-controller/orders", "release-controller/fulfillment", "release-controller/control-plane"],
    var.environment == "sandbox" ? ["release-sandbox/orders-fault"] : []
  ))
}

module "vpc" {
  source  = "terraform-aws-modules/vpc/aws"
  version = "6.4.0"

  name = local.name
  cidr = var.vpc_cidr
  azs  = local.azs

  private_subnets  = [for i in range(local.az_count) : cidrsubnet(var.vpc_cidr, 4, i)]
  public_subnets   = [for i in range(local.az_count) : cidrsubnet(var.vpc_cidr, 8, 64 + i)]
  database_subnets = [for i in range(local.az_count) : cidrsubnet(var.vpc_cidr, 8, 80 + i)]

  enable_nat_gateway           = true
  single_nat_gateway           = local.student
  one_nat_gateway_per_az       = !local.student
  enable_dns_hostnames         = true
  create_database_subnet_group = true

  public_subnet_tags  = { "kubernetes.io/role/elb" = "1" }
  private_subnet_tags = { "kubernetes.io/role/internal-elb" = "1" }
}

module "eks" {
  source  = "terraform-aws-modules/eks/aws"
  version = "21.8.0"

  name                         = local.name
  kubernetes_version           = var.kubernetes_version
  endpoint_public_access       = length(var.cluster_api_public_cidrs) > 0
  endpoint_public_access_cidrs = var.cluster_api_public_cidrs
  endpoint_private_access      = true
  vpc_id                       = module.vpc.vpc_id
  subnet_ids                   = module.vpc.private_subnets

  access_entries = {
    bootstrap = {
      principal_arn = var.cluster_admin_principal_arn
      policy_associations = {
        cluster_admin = {
          policy_arn   = "arn:${data.aws_partition.current.partition}:eks::aws:cluster-access-policy/AmazonEKSClusterAdminPolicy"
          access_scope = { type = "cluster" }
        }
      }
    }
  }
  enabled_log_types                      = ["api", "audit", "authenticator", "controllerManager", "scheduler"]
  cloudwatch_log_group_retention_in_days = 30

  addons = {
    coredns                = {}
    kube-proxy             = {}
    eks-pod-identity-agent = { before_compute = true }
    aws-ebs-csi-driver = {
      pod_identity_association = [{
        role_arn        = aws_iam_role.ebs_csi.arn
        service_account = "ebs-csi-controller-sa"
      }]
    }
    vpc-cni = {
      before_compute = true
      configuration_values = jsonencode({
        env = { ENABLE_PREFIX_DELEGATION = "true", WARM_PREFIX_TARGET = "1" }
      })
    }
  }

  eks_managed_node_groups = {
    for index, az in local.azs : az => {
      instance_types = local.node_types
      subnet_ids     = [module.vpc.private_subnets[index]]
      capacity_type  = "ON_DEMAND"
      ami_type       = "AL2023_x86_64_STANDARD"
      min_size       = var.nodes_per_az
      desired_size   = var.nodes_per_az
      max_size       = var.max_nodes_per_az
    }
  }

  node_security_group_additional_rules = {
    control_to_lbc = {
      description                   = "Admission webhooks on managed nodes"
      protocol                      = "tcp"
      from_port                     = 9443
      to_port                       = 9443
      type                          = "ingress"
      source_cluster_security_group = true
    }
  }
}

resource "aws_security_group" "database" {
  name_prefix = "${local.name}-database-"
  description = "PostgreSQL from this cell's worker nodes"
  vpc_id      = module.vpc.vpc_id
}

resource "aws_vpc_security_group_ingress_rule" "database" {
  security_group_id            = aws_security_group.database.id
  referenced_security_group_id = module.eks.node_security_group_id
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
}

resource "aws_db_parameter_group" "postgres" {
  name   = "${local.name}-postgres17"
  family = "postgres17"

  parameter {
    name  = "rds.force_ssl"
    value = "1"
  }
}

resource "aws_db_instance" "postgres" {
  for_each = {
    data    = "orders"
    control = "releases"
  }

  identifier                      = "${local.name}-${each.key}"
  engine                          = "postgres"
  engine_version                  = "17"
  instance_class                  = coalesce(var.db_instance_class, local.student ? "db.t4g.micro" : "db.m7g.large")
  db_name                         = each.value
  username                        = "release_admin"
  manage_master_user_password     = true
  multi_az                        = !local.student
  storage_encrypted               = true
  storage_type                    = "gp3"
  allocated_storage               = coalesce(var.db_allocated_gib, local.student ? 20 : 100)
  max_allocated_storage           = coalesce(var.db_max_gib, local.student ? 50 : 250)
  publicly_accessible             = false
  parameter_group_name            = aws_db_parameter_group.postgres.name
  db_subnet_group_name            = module.vpc.database_subnet_group_name
  vpc_security_group_ids          = [aws_security_group.database.id]
  backup_retention_period         = 14
  copy_tags_to_snapshot           = true
  auto_minor_version_upgrade      = true
  deletion_protection             = var.db_deletion_protection
  final_snapshot_identifier       = "${local.name}-${each.key}-final"
  enabled_cloudwatch_logs_exports = ["postgresql", "upgrade"]
}

resource "aws_acm_certificate" "orders" {
  domain_name       = var.orders_host
  validation_method = "DNS"

  lifecycle {
    create_before_destroy = true
  }
}

resource "aws_route53_record" "validation" {
  zone_id = var.dns_zone_id
  name    = one(aws_acm_certificate.orders.domain_validation_options).resource_record_name
  type    = one(aws_acm_certificate.orders.domain_validation_options).resource_record_type
  records = [one(aws_acm_certificate.orders.domain_validation_options).resource_record_value]
  ttl     = 60
}

resource "aws_acm_certificate_validation" "orders" {
  certificate_arn         = aws_acm_certificate.orders.arn
  validation_record_fqdns = [aws_route53_record.validation.fqdn]
}

resource "aws_s3_bucket" "alb_access" {
  bucket_prefix = "${local.name}-alb-"
}
resource "aws_s3_bucket_public_access_block" "alb_access" {
  bucket                  = aws_s3_bucket.alb_access.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}
resource "aws_s3_bucket_server_side_encryption_configuration" "alb_access" {
  bucket = aws_s3_bucket.alb_access.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}
resource "aws_s3_bucket_lifecycle_configuration" "alb_access" {
  bucket = aws_s3_bucket.alb_access.id
  rule {
    id     = "expire-access-logs"
    status = "Enabled"
    filter {}
    expiration {
      days = 30
    }
  }
}
resource "aws_s3_bucket_policy" "alb_access" {
  bucket = aws_s3_bucket.alb_access.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Service = "logdelivery.elasticloadbalancing.amazonaws.com" }
      Action    = "s3:PutObject"
      Resource  = "${aws_s3_bucket.alb_access.arn}/release/AWSLogs/${var.account_id}/*"
      Condition = {
        ArnLike = { "aws:SourceArn" = "arn:${data.aws_partition.current.partition}:elasticloadbalancing:${var.region}:${var.account_id}:loadbalancer/*" }
      }
    }]
  })
}
