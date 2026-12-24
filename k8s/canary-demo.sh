#!/usr/bin/env bash
# Demonstrates the canary deployment (variant D0) on a running system (k8s/deploy.sh):
#   1. a good new version goes through the canary and is promoted;
#   2. a faulty one (healthy and ready, but half of its answers are 500) is detected and rolled back.
# Usage: ./k8s/canary-demo.sh [good | faulty]     (default: both). STEP_SECONDS sets the time of each measurement.
set -euo pipefail
cd "$(dirname "$0")/.."
. k8s/cluster.sh

current=$(k -n "$NS" get statefulset flightops -o 'jsonpath={.spec.template.spec.containers[0].image}')
stamp=$(date +%H%M%S)   # a new tag each time: the cluster does not notice a new image under an old tag

build() {   # tag, extra Dockerfile line
  printf 'FROM flightops:dev\nENV APP_VERSION=%s\n%s\n' "$1" "${2:-}" | docker build -q -t "flightops:$1" - >/dev/null
  import_images "flightops:$1"
}

good() {
  echo; echo "== A good version (now: $current)"
  build "good-$stamp"
  ./k8s/canary.sh run "flightops:good-$stamp"
}

faulty() {
  echo; echo "== A faulty version: the probes pass, half of the answers are 500"
  local before; before=$(k -n "$NS" get statefulset flightops -o 'jsonpath={.spec.template.spec.containers[0].image}')
  build "faulty-$stamp" "ENV SPRING_PROFILES_INCLUDE=fault-injection"
  if ./k8s/canary.sh run "flightops:faulty-$stamp"; then echo "NOT detected"; exit 1; fi
  local after; after=$(k -n "$NS" get pods -l app=flightops -o 'jsonpath={.items[*].spec.containers[0].image}' | tr ' ' '\n' | sort -u)
  [[ "$after" == "$before" ]] || { echo "after the rollback the pods run: $after"; exit 1; }
  echo "Detected and rolled back to $before."
}

case "${1:-both}" in
  good|faulty) "$1" ;;
  both) good; faulty ;;
  *) echo "usage: $0 [good | faulty]"; exit 1 ;;
esac
