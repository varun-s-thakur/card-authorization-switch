variable "region" {
  type        = string
  description = "AWS region. It must offer the instance type."
  default     = "us-east-1"
}

variable "instance_type" {
  type        = string
  description = "x86-64 type. c7a has 8 real cores for 8 vCPUs, and no CPU credits that run out."
  default     = "c7a.2xlarge"
}

variable "volume_gb" {
  type        = number
  description = "Size of the gp3 root volume in GiB: the images, the build cache and the journal."
  default     = 30
}

variable "my_ip_cidr" {
  type        = string
  description = "The one address that may reach SSH: your public IPv4 with /32."

  validation {
    condition     = can(cidrnetmask(var.my_ip_cidr)) && endswith(var.my_ip_cidr, "/32")
    error_message = "my_ip_cidr must be one IPv4 address with /32, such as 203.0.113.10/32."
  }
}

variable "ssh_public_key_file" {
  type        = string
  description = "Path of the public key that may log in. The private key stays on your machine."

  validation {
    condition     = endswith(var.ssh_public_key_file, ".pub")
    error_message = "ssh_public_key_file must be the public key, a file that ends in .pub."
  }
}

variable "budget_email" {
  type        = string
  description = "Address that the budget alert writes to."
  sensitive   = true
}

variable "budget_limit_usd" {
  type        = number
  description = "Monthly cost of the whole account at which the second alert is sent. The first is at half of it."
  default     = 10
}

variable "max_hours" {
  type        = number
  description = "The instance ends itself this long after its start, in case nobody destroys it."
  default     = 8

  validation {
    condition     = var.max_hours >= 1 && var.max_hours <= 72 && floor(var.max_hours) == var.max_hours
    error_message = "max_hours must be a whole number from 1 to 72."
  }
}

# Both go into the start script, so only characters that a shell takes as they are.
variable "repo_url" {
  type        = string
  description = "HTTPS URL of the public repository that the instance clones."
  default     = "https://github.com/varun-s-thakur/card-authorization-switch.git"

  validation {
    condition     = can(regex("^https://[A-Za-z0-9._/-]+$", var.repo_url))
    error_message = "repo_url must be a plain HTTPS URL."
  }
}

variable "repo_ref" {
  type        = string
  description = "Branch, tag or commit to run. It must be on GitHub."
  default     = "main"

  validation {
    condition     = can(regex("^[A-Za-z0-9][A-Za-z0-9._/-]*$", var.repo_ref))
    error_message = "repo_ref must be a branch, tag or commit."
  }
}
