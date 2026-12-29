# The newest Ubuntu 24.04 image, as Canonical publishes it.
data "aws_ssm_parameter" "ubuntu" {
  name = "/aws/service/canonical/ubuntu/server/24.04/stable/current/amd64/hvm/ebs-gp3/ami-id"
}

resource "aws_key_pair" "box" {
  key_name   = "card-switch"
  public_key = file(pathexpand(var.ssh_public_key_file))
}

resource "aws_instance" "box" {
  ami                         = data.aws_ssm_parameter.ubuntu.insecure_value
  instance_type               = var.instance_type
  subnet_id                   = aws_subnet.box.id
  vpc_security_group_ids      = [aws_security_group.box.id]
  key_name                    = aws_key_pair.box.key_name
  associate_public_ip_address = true

  # A shutdown from inside ends the instance and its volume, so that the timer of the start script
  # stops the cost and not only the machine.
  instance_initiated_shutdown_behavior = "terminate"

  user_data = templatefile("${path.module}/user-data.sh.tftpl", {
    repo_url  = var.repo_url
    repo_ref  = var.repo_ref
    max_hours = var.max_hours
  })
  user_data_replace_on_change = true

  root_block_device {
    volume_type           = "gp3"
    volume_size           = var.volume_gb
    encrypted             = true
    delete_on_termination = true
    tags                  = merge(local.tags, { Name = "card-switch" })
  }

  # IMDSv2 only, and one hop, which keeps containers away from the metadata service.
  metadata_options {
    http_endpoint               = "enabled"
    http_tokens                 = "required"
    http_put_response_hop_limit = 1
  }

  tags = { Name = "card-switch" }

  # The start script needs the way out from its first second.
  depends_on = [aws_route_table_association.box, aws_vpc_security_group_egress_rule.all]

  lifecycle {
    # A newer image must not replace a running instance in the middle of a benchmark.
    ignore_changes = [ami]
  }
}
