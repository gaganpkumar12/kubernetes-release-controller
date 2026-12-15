output "cluster_name" {
  value = module.eks.cluster_name
}
output "region" {
  value = var.region
}
output "vpc_id" {
  value = module.vpc.vpc_id
}
output "certificate_arn" {
  value = aws_acm_certificate_validation.orders.certificate_arn
}
output "alb_access_log_bucket" {
  value = aws_s3_bucket.alb_access.bucket
}
output "rds" {
  value = {
    for key, db in aws_db_instance.postgres : key => {
      identifier        = db.identifier
      address           = db.address
      port              = db.port
      database          = db.db_name
      admin_secret_arn  = db.master_user_secret[0].secret_arn
      subnet_group      = db.db_subnet_group_name
      security_group_id = aws_security_group.database.id
    }
  }
}
output "publisher_role_arn" {
  value = one(aws_iam_role.publisher[*].arn)
}
output "ecr_repositories" {
  value = { for key, repo in aws_ecr_repository.images : key => repo.repository_url }
}
output "gitops_read_role_arn" {
  value = one(aws_iam_role.gitops_read[*].arn)
}
