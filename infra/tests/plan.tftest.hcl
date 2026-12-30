# `terraform -chdir=infra test`. AWS is mocked: no account, no cost.

mock_provider "aws" {
  mock_data "aws_ssm_parameter" {
    defaults = {
      insecure_value = "ami-mocked"
    }
  }

  mock_data "aws_ec2_instance_type_offerings" {
    defaults = {
      locations = ["us-east-1b", "us-east-1a"]
    }
  }
}

variables {
  my_ip_cidr          = "203.0.113.10/32"
  ssh_public_key_file = "tests/test-key.pub"
  budget_email        = "budget@example.com"
}

run "ssh_from_my_address_only" {
  command = plan

  assert {
    condition = (
      aws_vpc_security_group_ingress_rule.ssh.cidr_ipv4 == "203.0.113.10/32" &&
      aws_vpc_security_group_ingress_rule.ssh.from_port == 22 &&
      aws_vpc_security_group_ingress_rule.ssh.to_port == 22
    )
    error_message = "The way in must be port 22 from my_ip_cidr."
  }
}

run "ends_itself" {
  command = plan

  variables {
    max_hours = 3
  }

  assert {
    condition     = aws_instance.box.instance_initiated_shutdown_behavior == "terminate"
    error_message = "A shutdown must end the instance, not only stop it."
  }

  assert {
    condition     = strcontains(aws_instance.box.user_data, "+ 3 * 3600))")
    error_message = "The start script must set the deadline to max_hours."
  }
}

run "refuses_a_range" {
  command = plan

  variables {
    my_ip_cidr = "203.0.113.0/24"
  }

  expect_failures = [var.my_ip_cidr]
}

run "refuses_everyone" {
  command = plan

  variables {
    my_ip_cidr = "0.0.0.0/0"
  }

  expect_failures = [var.my_ip_cidr]
}

run "refuses_a_private_key_path" {
  command = plan

  variables {
    ssh_public_key_file = "~/.ssh/cardswitch-bench"
  }

  expect_failures = [var.ssh_public_key_file]
}

run "refuses_no_lifetime" {
  command = plan

  variables {
    max_hours = 0
  }

  expect_failures = [var.max_hours]
}

run "refuses_a_url_without_tls" {
  command = plan

  variables {
    repo_url = "http://example.com/repo.git"
  }

  expect_failures = [var.repo_url]
}

run "refuses_a_url_the_shell_would_read" {
  command = plan

  variables {
    repo_url = "https://example.com/repo.git;id"
  }

  expect_failures = [var.repo_url]
}

run "refuses_a_ref_that_looks_like_an_option" {
  command = plan

  variables {
    repo_ref = "-main"
  }

  expect_failures = [var.repo_ref]
}

# The console, Grafana and Prometheus have no login of their own that would hold on the internet, so
# they stay on the instance's loopback address and are reached through SSH.
run "the_console_through_the_tunnel" {
  # The mocked provider makes the address up; nothing is created anywhere.
  command = apply

  assert {
    condition     = strcontains(output.tunnel, " -L 8080:127.0.0.1:8080 ")
    error_message = "The tunnel must forward the console."
  }
}

run "no_other_way_in" {
  command = plan

  # A plan can't list the rules of a group, so the files are read: one ingress rule, the one for SSH.
  assert {
    condition = length(regexall(
      "(?m)^(resource \"aws_(vpc_security_group_ingress_rule|security_group_rule)\"|\\s*ingress\\s*[{=])",
      join("\n", [for name in fileset(".", "*.tf") : file(name)]),
    )) == 1 && aws_vpc_security_group_ingress_rule.ssh.from_port == 22
    error_message = "There must be one way in only."
  }
}
