#!/bin/sh
# Writes a settings file with new random test keys and passwords, for `docker compose up`
# (docs/design.md section 41). It never changes a file that exists.
# Usage, with Docker only, from the root of the clone:
#   docker run --rm -v "${PWD}:/repo" postgres:18.7-alpine3.24 sh /repo/demo/make-env.sh /repo/.env
set -eu
out="${1:?usage: make-env.sh <file>}"
if [ -e "$out" ]; then
  echo "$out exists, nothing changed" >&2
  exit 1
fi
key() { head -c 32 /dev/urandom | base64; }
password() { head -c 24 /dev/urandom | base64 | tr '+/' '-_'; }
cat > "$out" <<END
PAN_ENCRYPTION_KEY=$(key)
PAN_HMAC_KEY=$(key)
PAN_KEY_VERSION=1
DB_URL=jdbc:postgresql://127.0.0.1:5433/cardswitch
DB_USER=cardswitch
DB_PASSWORD=$(password)
CONSOLE_DB_PASSWORD=$(password)
GRAFANA_ADMIN_PASSWORD=$(password)
END
echo "wrote $out"
