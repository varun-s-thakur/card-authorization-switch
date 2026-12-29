# A network of its own, so that nothing depends on what the account already has. None of it costs money.

# Not every zone of a region has every instance type.
data "aws_ec2_instance_type_offerings" "zones" {
  location_type = "availability-zone"

  filter {
    name   = "instance-type"
    values = [var.instance_type]
  }
}

resource "aws_vpc" "box" {
  cidr_block = "10.20.0.0/16"

  tags = { Name = "card-switch" }
}

resource "aws_internet_gateway" "box" {
  vpc_id = aws_vpc.box.id

  tags = { Name = "card-switch" }
}

resource "aws_subnet" "box" {
  vpc_id            = aws_vpc.box.id
  cidr_block        = "10.20.1.0/24"
  availability_zone = sort(data.aws_ec2_instance_type_offerings.zones.locations)[0]

  tags = { Name = "card-switch" }
}

resource "aws_route_table" "box" {
  vpc_id = aws_vpc.box.id

  route {
    cidr_block = "0.0.0.0/0"
    gateway_id = aws_internet_gateway.box.id
  }

  tags = { Name = "card-switch" }
}

resource "aws_route_table_association" "box" {
  subnet_id      = aws_subnet.box.id
  route_table_id = aws_route_table.box.id
}

resource "aws_security_group" "box" {
  name        = "card-switch"
  description = "SSH from one address. Every other port is reached through it."
  vpc_id      = aws_vpc.box.id

  tags = { Name = "card-switch" }
}

# The only way in. The switch has no authentication and is never opened here.
resource "aws_vpc_security_group_ingress_rule" "ssh" {
  security_group_id = aws_security_group.box.id
  description       = "SSH from my address"
  cidr_ipv4         = var.my_ip_cidr
  from_port         = 22
  to_port           = 22
  ip_protocol       = "tcp"
}

resource "aws_vpc_security_group_egress_rule" "all" {
  security_group_id = aws_security_group.box.id
  description       = "Packages, images, the repository and Gradle"
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "-1"
}
