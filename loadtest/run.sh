#!/usr/bin/env bash
# Starts N flight-ops instances in Docker (1 CPU each), runs the k6 load test against them, and tears them down.
#
#   ./loadtest/run.sh 2          2 instances
#   ./loadtest/run.sh 3          3 instances (the default setup)
#   VUS=100 DURATION=90s ./loadtest/run.sh 3
#   READ_SIDE=write-side ./loadtest/run.sh 3     the same requests without the read model (the Assignment 1 path)
#
# Needs: Docker, and ./scripts/generate-dev-certs.sh run once. Results: loadtest/results/<N>-instances[-write-side].txt
set -euo pipefail
cd "$(dirname "$0")/.."
[[ -f .env ]] || { echo "No .env: run ./scripts/generate-dev-secrets.sh first."; exit 1; }
DEMO_USER_PASSWORD="$(sed -n 's/^DEMO_USER_PASSWORD=//p' .env)"
export MSYS_NO_PATHCONV=1   # Git Bash on Windows: don't rewrite /scripts paths

N="${1:-3}"
VUS="${VUS:-50}"
DURATION="${DURATION:-60s}"
READ_SIDE="${READ_SIDE:-}"
PROJECT=flightops-loadtest

FILES=(-f docker-compose.yml -f loadtest/limits.yml)
SERVICES=(flightops-1 flightops-2 flightops-3)
TARGETS="https://flightops-1:8083,https://flightops-2:8083,https://flightops-3:8083"
if [[ "$N" == "2" ]]; then
  FILES+=(-f loadtest/two-instances.yml)
  SERVICES=(flightops-1 flightops-2)
  TARGETS="https://flightops-1:8083,https://flightops-2:8083"
elif [[ "$N" != "3" ]]; then
  echo "only 2 or 3 instances are supported"; exit 1
fi

compose() { docker compose -p "$PROJECT" "${FILES[@]}" "$@"; }
trap 'compose down -v >/dev/null 2>&1 || true' EXIT   # -v: also delete the test databases

echo "Starting $N instances..."
compose up --build -d "${SERVICES[@]}"
for svc in "${SERVICES[@]}"; do
  until compose exec -T "$svc" bash -c 'exec 3<>/dev/tcp/127.0.0.1/8083' 2>/dev/null; do sleep 2; done
done
sleep 10   # let the JVMs finish starting

k6() {
  docker run --rm --network "${PROJECT}_default" \
    -v "$(pwd -W 2>/dev/null || pwd)/loadtest:/scripts" \
    -e TARGETS="$TARGETS" -e VUS="$VUS" -e DURATION="$1" -e READ_SIDE="$READ_SIDE" \
    -e DEMO_USER_PASSWORD="$DEMO_USER_PASSWORD" \
    grafana/k6:latest run --quiet /scripts/flightops.js
}

# On 1 CPU the JVM's JIT compilation competes with requests for a long time; without a warm-up the
# measured run mostly measures JVM start-up, not the system.
echo "Warm-up (2 x 30s, not recorded)..."
k6 30s > /dev/null 2>&1 || true
k6 30s > /dev/null 2>&1 || true

mkdir -p loadtest/results
OUT="loadtest/results/${N}-instances${READ_SIDE:+-$READ_SIDE}.txt"
echo "Running k6: $VUS virtual users for $DURATION against $TARGETS"
k6 "$DURATION" | tee "$OUT"
echo "Saved to $OUT"
