#!/usr/bin/env bash
# Deploys the AISafe system on k3s, from nothing. Running it again updates what changed and keeps the data.
#
#   ./k8s/deploy.sh           the whole system: the 3 services (2 replicas each), their databases, RabbitMQ, Keycloak
#                             and the observability stack. The other two repositories must be next to this one.
#   ./k8s/deploy.sh --stub    only Flight Operations, with built-in aircraft and route data and local sign-in
#   ./k8s/deploy.sh --down    removes everything (namespace aisafe, including the databases)
#
#   OBSERVABILITY=no  without Prometheus, Grafana, Loki and Jaeger (less memory)
#   QUERY_INSTANCES=2 also query pods (CQRS with separate processes, flightops-query.yaml; 1 to 4)
#   SKIP_BUILD=yes    use the images already in the cluster
#   FLIGHTOPS_IMAGE   image of Flight Operations (default flightops:dev, built here; another one is pulled)
#
# The entry is https://localhost (edge.yaml). Needs Docker (to build the images), k3s or k3d, and Java's keytool.
# Secrets come from .env and certificates from certs/; both are made here if missing and are never in Git.
set -euo pipefail
cd "$(dirname "$0")/.."

STUB=""
case "${1:-}" in
  "") ;;
  --stub) STUB=yes ;;
  --down) . k8s/cluster.sh; k delete namespace "$NS" --ignore-not-found; exit 0 ;;
  *) echo "usage: $0 [--stub | --down]"; exit 1 ;;
esac
QUERIES="${QUERY_INSTANCES:-0}"
[[ "$QUERIES" =~ ^[0-4]$ ]] || { echo "QUERY_INSTANCES must be 0..4"; exit 1; }
FLIGHTOPS_IMAGE="${FLIGHTOPS_IMAGE:-flightops:dev}"
AIRCRAFT=../aircraft-maintenance-service
AIRPORTS=../airports-routes-service
if [[ -z "$STUB" ]]; then
  for repo in "$AIRCRAFT" "$AIRPORTS"; do
    [[ -d "$repo/k8s" ]] || { echo "$repo/k8s not found: clone the other two repositories next to this one, or use --stub."; exit 1; }
  done
fi

# ---------- secrets and certificates ----------
[[ -f .env ]] || ./scripts/generate-dev-secrets.sh
for service in FLIGHTOPS AIRCRAFT AIRPORTS; do   # a .env made before each service had its own user of the broker
  grep -q "^${service}_RABBITMQ_PASSWORD=." .env || printf '\n%s_RABBITMQ_PASSWORD=%s\n' "$service" "$(openssl rand -hex 16)" >> .env
done
set -a; . ./.env; set +a
if [[ ! -f certs/flightops-saga-db.key || ! -f certs/ca.jks ]] || ! keytool -printcert -file certs/aircraft.crt 2>/dev/null | grep -q aircraft-maintenance-service; then
  echo "Making the certificates..."
  ./scripts/generate-dev-certs.sh
fi

. k8s/cluster.sh
echo "Cluster: $(k get nodes -o jsonpath='{range .items[*]}{.metadata.name} {.status.nodeInfo.kubeletVersion} {end}')"

# ---------- images ----------
if [[ "${SKIP_BUILD:-}" != yes ]]; then
  IMAGES=()
  if [[ "$FLIGHTOPS_IMAGE" == flightops:* ]]; then
    echo "Building $FLIGHTOPS_IMAGE..."
    docker build -q --build-arg VERSION="${FLIGHTOPS_IMAGE#*:}" -t "$FLIGHTOPS_IMAGE" . >/dev/null
    IMAGES+=("$FLIGHTOPS_IMAGE")
  fi
  if [[ -z "$STUB" ]]; then
    echo "Building the images of the other two services..."
    docker build -q -t aircraft-maintenance-service:latest "$AIRCRAFT" >/dev/null
    docker build -q -t airports-routes-service:latest "$AIRPORTS" >/dev/null
    IMAGES+=(aircraft-maintenance-service:latest airports-routes-service:latest)
  fi
  if (( ${#IMAGES[@]} )); then
    echo "Importing them into the cluster..."
    import_images "${IMAGES[@]}"
  fi
fi

# ---------- namespace, secrets, configuration ----------
apply() { k apply -f - >/dev/null; }
secret() { local name=$1; shift; k -n "$NS" create secret generic "$name" "$@" --dry-run=client -o yaml | apply; }
config() { local name=$1; shift; k -n "$NS" create configmap "$name" "$@" --dry-run=client -o yaml | apply; }

k create namespace "$NS" --dry-run=client -o yaml | apply
secret aisafe-ca --from-file=ca.crt=certs/ca.crt
k -n "$NS" create secret tls aisafe-edge-tls --cert=certs/flightops-lb-chain.crt --key=certs/flightops-lb.key \
  --dry-run=client -o yaml | apply
secret flightops-certs --from-file=certs/flightops.p12 --from-file=certs/truststore.p12 --from-file=certs/ca.crt
secret flightops-saga-db-certs --from-file=tls.crt=certs/flightops-saga-db.crt --from-file=tls.key=certs/flightops-saga-db.key
secret flightops-secrets \
  --from-literal=JWT_SECRET="$JWT_SECRET" \
  --from-literal=DB_PASSWORD="$DB_PASSWORD" \
  --from-literal=READ_DB_PASSWORD="$READ_DB_PASSWORD" \
  --from-literal=SSL_PASSWORD="$SSL_PASSWORD" \
  --from-literal=DATA_ENCRYPTION_KEY="$DATA_ENCRYPTION_KEY" \
  --from-literal=DEMO_USER_PASSWORD="$DEMO_USER_PASSWORD" \
  --from-literal=OAUTH2_CLIENT_SECRET="$FLIGHTOPS_OAUTH2_CLIENT_SECRET" \
  --from-literal=RABBITMQ_USER=flightops --from-literal=RABBITMQ_PASSWORD="$FLIGHTOPS_RABBITMQ_PASSWORD"
secret rabbitmq-certs --from-file=certs/ca.crt --from-file=certs/rabbitmq.crt --from-file=certs/rabbitmq.key
# the broker reads its users at every start: the administrator, and one user per service with its own rights
USERS=$(<k8s/rabbitmq-users.json)
USERS=${USERS//@ADMIN@/"$RABBITMQ_USER"}
USERS=${USERS//@ADMIN_PASSWORD@/"$RABBITMQ_PASSWORD"}
USERS=${USERS//@FLIGHTOPS_PASSWORD@/"$FLIGHTOPS_RABBITMQ_PASSWORD"}
USERS=${USERS//@AIRCRAFT_PASSWORD@/"$AIRCRAFT_RABBITMQ_PASSWORD"}
USERS=${USERS//@AIRPORTS_PASSWORD@/"$AIRPORTS_RABBITMQ_PASSWORD"}
secret rabbitmq-users --from-literal=users.json="$USERS"
config rabbitmq-config --from-file=rabbitmq/tls.conf \
  --from-literal=kubernetes.conf="$(printf 'listeners.tcp = none\nload_definitions = /etc/rabbitmq/users/users.json')"

PROFILES=tls,postgres,cqrs,amqp,k8s,json-logs
QUERY_PROFILES=tls,cqrs,amqp,k8s,json-logs
if [[ -n "$STUB" ]]; then MODE=stub; else MODE=oauth2; fi
FLIGHTOPS_CONFIG=(
  --from-literal=SPRING_PROFILES_ACTIVE="$PROFILES,$MODE"
  --from-literal=QUERY_PROFILES="$QUERY_PROFILES,$MODE,query"
  --from-literal=RABBITMQ_HOST=rabbitmq
  --from-literal=AIRCRAFT_SERVICE_URLS=https://aircraft-maintenance-service:8081
  --from-literal=AIRPORTS_ROUTES_SERVICE_URLS=https://airports-routes-service:8082)
if [[ -z "$STUB" && "${OBSERVABILITY:-yes}" == yes ]]; then
  FLIGHTOPS_CONFIG+=(--from-literal=MANAGEMENT_OTLP_TRACING_ENDPOINT=http://jaeger:4318/v1/traces)
fi
config flightops-config "${FLIGHTOPS_CONFIG[@]}"

if [[ -z "$STUB" ]]; then
  secret keycloak-secrets \
    --from-literal=KC_BOOTSTRAP_ADMIN_USERNAME=admin \
    --from-literal=KC_BOOTSTRAP_ADMIN_PASSWORD="$KC_BOOTSTRAP_ADMIN_PASSWORD" \
    --from-literal=OAUTH2_CLIENT_SECRET="$AIRCRAFT_OAUTH2_CLIENT_SECRET" \
    --from-literal=FLIGHTOPS_OAUTH2_CLIENT_SECRET="$FLIGHTOPS_OAUTH2_CLIENT_SECRET" \
    --from-literal=AIRPORTS_OAUTH2_CLIENT_SECRET="$AIRPORTS_OAUTH2_CLIENT_SECRET" \
    --from-literal=DEMO_USER_PASSWORD="$DEMO_USER_PASSWORD"
  secret keycloak-certs --from-file=certs/keycloak.crt --from-file=certs/keycloak.key
  config keycloak-realm-config --from-file=aisafe-realm.json="$AIRCRAFT/keycloak/aisafe-realm.json"
  # names and keys expected by the manifests of the other two repositories
  secret aircraft-tls-certs --from-file=certs/aircraft.p12 --from-file=certs/truststore.p12
  secret aircraft-maintenance-secrets \
    --from-literal=DB_USER=aircraft --from-literal=DB_PASSWORD="$DB_PASSWORD" \
    --from-literal=READ_DB_USER=aircraft --from-literal=READ_DB_PASSWORD="$READ_DB_PASSWORD" \
    --from-literal=JWT_SECRET="$JWT_SECRET" --from-literal=SSL_PASSWORD="$SSL_PASSWORD" \
    --from-literal=OAUTH2_CLIENT_SECRET="$AIRCRAFT_OAUTH2_CLIENT_SECRET" \
    --from-literal=RABBITMQ_USER=aircraft --from-literal=RABBITMQ_PASSWORD="$AIRCRAFT_RABBITMQ_PASSWORD"
  secret airports-tls-certs --from-file=certs/airports.p12 --from-file=certs/truststore.p12 \
    --from-file=certs/ca.jks
  secret airports-routes-secrets \
    --from-literal=DB_USER=airports --from-literal=DB_PASSWORD="$DB_PASSWORD" \
    --from-literal=JWT_SECRET="$JWT_SECRET" --from-literal=SSL_PASSWORD="$SSL_PASSWORD" \
    --from-literal=OAUTH2_CLIENT_SECRET="$AIRPORTS_OAUTH2_CLIENT_SECRET" \
    --from-literal=RABBITMQ_USER=airports --from-literal=RABBITMQ_PASSWORD="$AIRPORTS_RABBITMQ_PASSWORD"
  secret observability-secrets --from-literal=GRAFANA_ADMIN_PASSWORD="${GRAFANA_ADMIN_PASSWORD:?not in .env: add it}"
fi

# ---------- infrastructure ----------
echo "Starting the infrastructure..."
k apply -f k8s/rabbitmq.yaml -f k8s/saga-db.yaml >/dev/null
INFRA=(statefulset/rabbitmq statefulset/flightops-saga-db)
if [[ -z "$STUB" ]]; then
  k apply -f k8s/keycloak.yaml -f "$AIRCRAFT/k8s/postgres.yaml" -f "$AIRCRAFT/k8s/mongodb.yaml" \
    -f "$AIRPORTS/k8s/airports-db.yaml" >/dev/null
  INFRA+=(deployment/keycloak statefulset/aircraft-db statefulset/aircraft-read-db statefulset/airports-db)
  if [[ "${OBSERVABILITY:-yes}" == yes ]]; then
    for part in jaeger prometheus loki grafana; do k apply -f "$AIRPORTS/k8s/observability/$part.yaml" >/dev/null; done
  fi
fi
for workload in "${INFRA[@]}"; do k -n "$NS" rollout status "$workload" --timeout=5m; done

# ---------- services ----------
# A pod does not notice a new image with the same name, or a changed Secret or ConfigMap: restart what already ran.
RESTART=()
if [[ -n "$(k -n "$NS" get statefulset flightops --ignore-not-found -o 'jsonpath={.metadata.annotations.aisafe/stable-image}')" ]]; then
  echo "A canary is in progress: ./k8s/canary.sh promote or rollback first."; exit 1
fi
running() { k -n "$NS" get "$1" >/dev/null 2>&1; }
deploy() {   # workload manifest
  running "$1" && RESTART+=("$1")
  sed "s#image: flightops:dev#image: $FLIGHTOPS_IMAGE#" "$2" | k apply -f - >/dev/null
}
# The replicas of the other two services share one database, and each one fills it at startup if it is empty. Started
# together, both may find it empty and insert everything twice. So the first time, one replica starts alone.
FIRST=()
deploy_shared_db() {   # workload manifest
  if running "$1"; then deploy "$1" "$2"; return; fi
  sed -E 's/^( *)replicas: .*/\1replicas: 1/' "$2" | k apply -f - >/dev/null
  FIRST+=("$1")
}
SERVICES=(statefulset/flightops)
if [[ -z "$STUB" ]]; then
  # Keycloak answers only on HTTPS here, and the issuer of its tokens must be the same in the three services
  keycloak_https() { sed 's#http://keycloak:8080#https://keycloak:8443#' "$1"; }
  keycloak_https "$AIRCRAFT/k8s/configmap.yaml" | k apply -f - >/dev/null
  # Airports & Routes calls Keycloak with the default trust of its JVM, which must then be the AISafe CA
  keycloak_https "$AIRPORTS/k8s/configmap.yaml" | sed '/^data:/a\  JDK_JAVA_OPTIONS: "-Djavax.net.ssl.trustStore=/etc/airports/certs/ca.jks -Djavax.net.ssl.trustStoreType=JKS"' |
    k apply -f - >/dev/null
  deploy_shared_db deployment/aircraft-maintenance-service "$AIRCRAFT/k8s/deployment.yaml"
  deploy_shared_db deployment/airports-routes-service "$AIRPORTS/k8s/deployment.yaml"
  SERVICES+=(deployment/aircraft-maintenance-service deployment/airports-routes-service)
fi
deploy statefulset/flightops k8s/flightops.yaml
# k3s installs Traefik by itself, a little after it starts
for _ in $(seq 60); do k get crd ingressroutes.traefik.io >/dev/null 2>&1 && break; sleep 2; done
k apply -f k8s/hpa.yaml -f k8s/edge.yaml >/dev/null
[[ -n "$STUB" ]] || k apply -f k8s/edge-system.yaml >/dev/null
if (( QUERIES > 0 )); then
  running deployment/flightops-query && RESTART+=(deployment/flightops-query)
  sed -e "s/replicas: 2/replicas: $QUERIES/" -e "s/minReplicas: 2/minReplicas: $QUERIES/" \
    -e "s#image: flightops:dev#image: $FLIGHTOPS_IMAGE#" k8s/flightops-query.yaml | k apply -f - >/dev/null
  SERVICES+=(deployment/flightops-query)
else
  k delete -f k8s/flightops-query.yaml --ignore-not-found >/dev/null
fi
for workload in "${RESTART[@]}"; do k -n "$NS" rollout restart "$workload" >/dev/null; done

echo "Waiting for the services (first start: a few minutes)..."
for workload in "${SERVICES[@]}"; do k -n "$NS" rollout status "$workload" --timeout=10m; done
for workload in "${FIRST[@]}"; do k -n "$NS" scale "$workload" --replicas=2 >/dev/null; done
for workload in "${FIRST[@]}"; do k -n "$NS" rollout status "$workload" --timeout=10m; done

echo
k -n "$NS" get pods
echo
echo "READY: $EDGE_URL   (API documentation: $EDGE_URL/swagger-ui.html, dashboard: $EDGE_URL/dashboard)"
[[ -n "$STUB" ]] || echo "Users: admin.user, planner.user, engineer.user, auditor.user; password DEMO_USER_PASSWORD in .env"
