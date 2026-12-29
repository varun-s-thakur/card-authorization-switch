# One EC2 instance for the benchmark of T33 (docs/design.md section 42). The state is a local file that
# git ignores, so destroy from the same checkout.

terraform {
  required_version = ">= 1.9"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
  }
}

provider "aws" {
  region = var.region

  default_tags {
    tags = local.tags
  }
}

locals {
  # Everything made here carries it, so that what is left after a destroy can be found.
  tags = {
    Project = "card-authorization-switch"
  }
}
