#!/usr/bin/env bash
# Writes .env (ignored by Git) with a random value for every password and key of the system. No secret has a default
# in this repository: docker-compose, scripts/run-local.sh, the VS Code launch configurations and k8s/deploy.sh read
# them from this file.
#
#   ./scripts/generate-dev-secrets.sh
#
# An existing .env is never changed. To keep a value (databases or certificates made earlier with another password):
#   SSL_PASSWORD=... DB_PASSWORD=... ./scripts/generate-dev-secrets.sh
set -euo pipefail
cd "$(dirname "$0")/.."

if [[ -f .env ]]; then
  echo ".env exists already: nothing changed."
  exit 0
fi
if [[ -f certs/ca.p12 && -z "${SSL_PASSWORD:-}" ]]; then
  echo "certs/ exists already and its files have a password. Either give it (SSL_PASSWORD=... $0)"
  echo "or delete certs/ and run ./scripts/generate-dev-certs.sh again afterwards."
  exit 1
fi

random() { openssl rand -hex "$1"; }   # hexadecimal: safe inside a URL (MongoDB) and in a shell

umask 077
cat > .env <<EOF
# Written by scripts/generate-dev-secrets.sh. Never commit this file.
# signs the tokens when Keycloak is not used; the same value in the three services
JWT_SECRET=${JWT_SECRET:-$(random 32)}
# encryption at rest: 256 bits, base64. Changing it makes the stored values unreadable.
DATA_ENCRYPTION_KEY=${DATA_ENCRYPTION_KEY:-$(openssl rand -base64 32)}
DB_PASSWORD=${DB_PASSWORD:-$(random 16)}
READ_DB_PASSWORD=${READ_DB_PASSWORD:-$(random 16)}
RABBITMQ_USER=${RABBITMQ_USER:-aisafe}
RABBITMQ_PASSWORD=${RABBITMQ_PASSWORD:-$(random 16)}
# in Kubernetes that user is only the administrator: each service has its own (k8s/rabbitmq-users.json)
FLIGHTOPS_RABBITMQ_PASSWORD=${FLIGHTOPS_RABBITMQ_PASSWORD:-$(random 16)}
AIRCRAFT_RABBITMQ_PASSWORD=${AIRCRAFT_RABBITMQ_PASSWORD:-$(random 16)}
AIRPORTS_RABBITMQ_PASSWORD=${AIRPORTS_RABBITMQ_PASSWORD:-$(random 16)}
# keystores and truststore in certs/
SSL_PASSWORD=${SSL_PASSWORD:-$(random 16)}
# the sample users: atcc, operator, technician, supervisor, admin (and the ones of the Keycloak realm)
DEMO_USER_PASSWORD=${DEMO_USER_PASSWORD:-$(random 6)}
# Keycloak: its administrator and one client per service (Client Credentials)
KC_BOOTSTRAP_ADMIN_PASSWORD=${KC_BOOTSTRAP_ADMIN_PASSWORD:-$(random 12)}
FLIGHTOPS_OAUTH2_CLIENT_SECRET=${FLIGHTOPS_OAUTH2_CLIENT_SECRET:-$(random 24)}
AIRCRAFT_OAUTH2_CLIENT_SECRET=${AIRCRAFT_OAUTH2_CLIENT_SECRET:-$(random 24)}
AIRPORTS_OAUTH2_CLIENT_SECRET=${AIRPORTS_OAUTH2_CLIENT_SECRET:-$(random 24)}
# the user "admin" of Grafana
GRAFANA_ADMIN_PASSWORD=${GRAFANA_ADMIN_PASSWORD:-$(random 12)}
EOF
echo "Written: .env (password of the sample users: DEMO_USER_PASSWORD)"
