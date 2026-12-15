variable "account_id" {
  type        = string
  description = "Explicit guard against applying to the wrong AWS account."
  validation {
    condition     = can(regex("^[0-9]{12}$", var.account_id))
    error_message = "Supply a 12-digit AWS account ID."
  }
}
variable "region" {
  type = string
}
variable "environment" {
  type = string
  validation {
    condition     = contains(["sandbox", "production"], var.environment)
    error_message = "The supplied GitOps overlays support sandbox and production."
  }
}
variable "cell_id" {
  type = string
  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{0,15}$", var.cell_id))
    error_message = "Use at most 16 lowercase DNS-safe characters."
  }
}
variable "vpc_cidr" {
  type = string
  validation {
    condition     = can(cidrsubnet(var.vpc_cidr, 8, 33)) && split("/", var.vpc_cidr)[1] == "16"
    error_message = "Provide a cell-specific IPv4 /16 CIDR."
  }
}
variable "cluster_admin_principal_arn" {
  type        = string
  description = "Existing IAM role for explicitly identified bootstrap operators."
}
variable "cluster_api_public_cidrs" {
  type        = list(string)
  default     = []
  description = "VPN/build egress CIDRs, empty for private-only endpoint."
  validation {
    condition     = alltrue([for cidr in var.cluster_api_public_cidrs : can(cidrnetmask(cidr)) && cidr != "0.0.0.0/0"])
    error_message = "Use bounded IPv4 CIDRs for the Kubernetes API."
  }
}
variable "kubernetes_version" {
  type    = string
  default = "1.34"
}
variable "capacity_profile" {
  type        = string
  default     = "student"
  description = "Student uses the small topology. Qualification keeps independent AZ capacity."
  validation {
    condition     = contains(["student", "qualification"], var.capacity_profile)
    error_message = "Choose student or qualification."
  }
}
variable "node_instance_types" {
  type    = list(string)
  default = null
}
variable "nodes_per_az" {
  type    = number
  default = 1
  validation {
    condition     = var.nodes_per_az >= 1
    error_message = "Maintain capacity in every configured AZ."
  }
}
variable "max_nodes_per_az" {
  type    = number
  default = 3
}
variable "db_instance_class" {
  type    = string
  default = null
}
variable "db_allocated_gib" {
  type    = number
  default = null
}
variable "db_max_gib" {
  type    = number
  default = null
}
variable "db_deletion_protection" {
  type    = bool
  default = true
}
variable "publish_repositories" {
  type        = bool
  default     = false
  description = "Create account-wide ECR repositories and publisher identity in one designated stack."
}
variable "github_oidc_provider_arn" {
  type        = string
  default     = ""
  description = "Pre-existing AWS GitHub Actions OIDC provider with sts.amazonaws.com audience."
}
variable "github_repository" {
  type        = string
  description = "Case-sensitive GitHub owner/repository for publisher workflow."
  validation {
    condition     = can(regex("^[a-zA-Z0-9_.-]+/[a-zA-Z0-9_.-]+$", var.github_repository))
    error_message = "Use the owner/repository form."
  }
}
variable "github_branch" {
  type    = string
  default = "main"
}
variable "dns_zone_id" {
  type        = string
  description = "Existing public Route 53 hosted zone for certificate validation."
}
variable "orders_host" {
  type        = string
  description = "Public DNS name of this cell's ALB."
}
