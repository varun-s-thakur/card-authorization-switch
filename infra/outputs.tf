locals {
  ssh = "ssh -i \"${trimsuffix(var.ssh_public_key_file, ".pub")}\" -o StrictHostKeyChecking=accept-new ubuntu@${aws_instance.box.public_ip}"
}

output "instance_id" {
  value = aws_instance.box.id
}

output "public_ip" {
  value = aws_instance.box.public_ip
}

output "ssh" {
  description = "Log in."
  value       = local.ssh
}

output "wait_for_setup" {
  description = "Returns when the start script has ended, with an error if it failed."
  value       = "${local.ssh} cloud-init status --wait"
}

output "tunnel" {
  description = "Grafana on http://127.0.0.1:3000 and Prometheus on http://127.0.0.1:9090 while it runs."
  value       = "${local.ssh} -N -L 3000:127.0.0.1:3000 -L 9090:127.0.0.1:9090"
}
