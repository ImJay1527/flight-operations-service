#!/usr/bin/env bash
# Canary deployment of Flight Operations, with automatic rollback (Assignment 3, WP5, variant D0; ADR 0021).
#
#   ./k8s/canary.sh run <image>       the whole thing: 10% of the clients' requests, then 50%, then everybody. After
#                                     each step the new version is compared with the limits below; if it fails, rollback.
#   ./k8s/canary.sh start <image>     only the first step: the last pod gets the new version, and 10% of the requests
#   ./k8s/canary.sh check             is the new version within the limits? (measures for STEP_SECONDS)
#   ./k8s/canary.sh promote           every pod gets the new version
#   ./k8s/canary.sh rollback          everybody back to the old version at once, then the pod too
#   ./k8s/canary.sh status            what is running
#
# How: the StatefulSet's "partition" keeps every pod but the last on the old version, and Traefik's weights (edge.yaml)
# divide the clients' requests. The pods keep their names, their disks and their aircraft.
#
# Limits: MAX_ERROR_RATE (answers 5xx, default 0.05), MAX_P95_MS (default 500), MIN_REQUESTS (default 20).
# TRAFFIC=yes (default) also makes requests while measuring, so that there is something to measure.
set -euo pipefail
cd "$(dirname "$0")/.."
[[ -f .env ]] || { echo "No .env: run ./k8s/deploy.sh first."; exit 1; }
set -a; . ./.env; set +a
. k8s/cluster.sh

STEP_SECONDS="${STEP_SECONDS:-60}"
WARMUP_REQUESTS="${WARMUP_REQUESTS:-100}"
QUERIES=(/api/cluster/health /api/aircraft-utilization)   # what warm_up and traffic ask for
export MAX_ERROR_RATE="${MAX_ERROR_RATE:-0.05}" MAX_P95_MS="${MAX_P95_MS:-500}" MIN_REQUESTS="${MIN_REQUESTS:-20}"
PYTHON=$(for p in python3 python; do "$p" -c "" >/dev/null 2>&1 && { echo "$p"; break; }; done)
[[ -n "$PYTHON" ]] || { echo "needs Python"; exit 1; }

kn() { k -n "$NS" "$@"; }
sts() { kn get statefulset flightops -o "jsonpath={$1}"; }
annotation() { sts ".metadata.annotations.aisafe/$1"; }
replicas() { sts .spec.replicas; }
canary_pod() { echo "flightops-$(( $(replicas) - 1 ))"; }
in_progress() { [[ -n "$(annotation stable-image)" ]]; }
say() { echo "$(date +%H:%M:%S)  $*"; }

weights() {   # percentage for the new version
  kn patch traefikservice flightops --type=json -p "[
    {\"op\":\"replace\",\"path\":\"/spec/weighted/services/0/weight\",\"value\":$((100 - $1))},
    {\"op\":\"replace\",\"path\":\"/spec/weighted/services/1/weight\",\"value\":$1}]" >/dev/null
  say "requests of the clients: $((100 - $1))% old version, $1% new version"
}

select_pods() {   # service, revision (empty: every pod)
  local revision=null; [[ -z "$2" ]] || revision="\"$2\""
  kn patch service "$1" -p "{\"spec\":{\"selector\":{\"app\":\"flightops\",\"controller-revision-hash\":$revision}}}" >/dev/null
}

partition() { kn patch statefulset flightops -p "{\"spec\":{\"updateStrategy\":{\"rollingUpdate\":{\"partition\":$1}}}}" >/dev/null; }

release() {   # nothing in progress any more: both Services select every pod, the auto-scaler works again
  select_pods flightops-stable ""; select_pods flightops-canary ""
  kn patch hpa flightops -p "{\"spec\":{\"minReplicas\":$(annotation hpa-min),\"maxReplicas\":$(annotation hpa-max)}}" >/dev/null
  kn annotate statefulset flightops aisafe/stable-image- aisafe/hpa-min- aisafe/hpa-max- >/dev/null
}

start() {
  local image=$1 n
  in_progress && { echo "A canary is in progress: promote or rollback first."; exit 1; }
  kn rollout status statefulset/flightops --timeout=2m >/dev/null
  n=$(replicas)
  (( n >= 2 )) || { echo "Needs at least 2 pods."; exit 1; }
  # the auto-scaler must not add pods (they would get the new version) or remove the canary
  kn annotate --overwrite statefulset flightops "aisafe/stable-image=$(sts '.spec.template.spec.containers[0].image')" \
    "aisafe/hpa-min=$(kn get hpa flightops -o jsonpath='{.spec.minReplicas}')" \
    "aisafe/hpa-max=$(kn get hpa flightops -o jsonpath='{.spec.maxReplicas}')" >/dev/null
  kn patch hpa flightops -p "{\"spec\":{\"minReplicas\":$n,\"maxReplicas\":$n}}" >/dev/null
  select_pods flightops-stable "$(sts .status.currentRevision)"     # before the update: the clients only see the old version
  partition $((n - 1)) || return 1
  kn set image statefulset/flightops "flightops=$image" >/dev/null || return 1
  say "$(canary_pod) gets $image; the other $((n - 1)) pod(s) keep $(annotation stable-image)"
  if ! kn rollout status statefulset/flightops --timeout="${READY_TIMEOUT:-4m}"; then
    say "the new version is not ready"
    return 1
  fi
  if [[ "$(sts .status.updateRevision)" == "$(sts .status.currentRevision)" ]]; then
    say "$image is what already runs: give the new version another tag"
    return 1
  fi
  select_pods flightops-canary "$(sts .status.updateRevision)" || return 1
  warm_up "$(canary_pod)"
  weights 10
}

# The first requests of a new JVM are slow (classes, connections, compilation). They are made here, inside the pod, so
# that no client waits for them and they are not compared with the limits. Answers don't matter: check decides.
warm_up() {
  local token; token=$(access_token)
  [[ -n "$token" ]] || { say "no access token: no warm-up"; return; }
  say "warming up $1 ($WARMUP_REQUESTS requests of each query, not measured)"
  printf 'header = "Authorization: Bearer %s"\n' "$token" | kn exec -i "$1" -c flightops -- sh -c '
    umask 077; cat > /tmp/warm-up
    for i in $(seq "$0"); do for path in "$@"; do
      curl -sk --max-time 10 -K /tmp/warm-up -o /dev/null "https://localhost:8083$path"
    done; done; rm -f /tmp/warm-up' "$WARMUP_REQUESTS" "${QUERIES[@]}" || say "the warm-up did not finish"
}

scrape() { k get --raw "/api/v1/namespaces/$NS/pods/https:$1:8083/proxy/actuator/prometheus"; }

traffic() {   # queries as a client, about 10 per second
  local token end=$((SECONDS + STEP_SECONDS))
  token=$(access_token)
  [[ -n "$token" ]] || { say "no access token: no requests made"; return; }
  while (( SECONDS < end )); do
    for path in "${QUERIES[@]}"; do
      "${CURL[@]}" -o /dev/null -H "Authorization: Bearer $token" -w '%header{x-version} %{http_code}\n' "$EDGE_URL$path" 2>/dev/null &
    done
    sleep 0.2
  done | sort | uniq -c | sed 's/^/            requests, version, status: /'
  wait
}

check() {
  local pod before after
  in_progress || { echo "No canary in progress."; exit 1; }
  pod=$(canary_pod); before=$(mktemp); after=$(mktemp)
  scrape "$pod" > "$before"
  say "measuring $pod for $STEP_SECONDS s"
  if [[ "${TRAFFIC:-yes}" == yes ]]; then traffic; else sleep "$STEP_SECONDS"; fi
  scrape "$pod" > "$after"
  local result=0
  "$PYTHON" k8s/canary_check.py "$before" "$after" || result=$?
  rm -f "$before" "$after"
  return $result
}

promote() {
  in_progress || { echo "No canary in progress."; exit 1; }
  # one pod at a time, each ready before the next; both Services select every pod so that none is left without requests
  select_pods flightops-stable ""; select_pods flightops-canary ""
  partition 0
  kn rollout status statefulset/flightops --timeout=10m
  weights 0
  release
  say "promoted: every pod runs $(sts '.spec.template.spec.containers[0].image')"
}

rollback() {
  in_progress || { echo "No canary in progress."; exit 1; }
  local pod image; pod=$(canary_pod); image=$(annotation stable-image)
  weights 0     # first the clients: from here on nobody uses the new version
  kn set image statefulset/flightops "flightops=$image" >/dev/null
  # a pod that never got ready is not replaced by the controller on its own
  kn wait --for=condition=Ready "pod/$pod" --timeout=1s >/dev/null 2>&1 || kn delete pod "$pod" --wait=false >/dev/null
  partition 0
  kn rollout status statefulset/flightops --timeout=10m
  release
  say "rolled back: every pod runs $image"
}

run() {
  if ! start "$1"; then rollback; exit 1; fi
  if ! check; then say "FAILED with 10% of the requests"; rollback; exit 1; fi
  weights 50
  if ! check; then say "FAILED with 50% of the requests"; rollback; exit 1; fi
  promote
}

status() {
  kn get pods -l app=flightops -o custom-columns='POD:.metadata.name,IMAGE:.spec.containers[?(@.name=="flightops")].image,READY:.status.conditions[?(@.type=="Ready")].status'
  echo "requests of the clients to the new version: $(kn get traefikservice flightops -o jsonpath='{.spec.weighted.services[1].weight}')%"
  if in_progress; then echo "canary in progress; stable image: $(annotation stable-image)"; else echo "no canary in progress"; fi
}

case "${1:-}" in
  run|start) [[ -n "${2:-}" ]] || { echo "usage: $0 $1 <image>"; exit 1; }; "$1" "$2" ;;
  check|promote|rollback|status) "$1" ;;
  *) sed -n '2,12p' "$0"; exit 1 ;;
esac
