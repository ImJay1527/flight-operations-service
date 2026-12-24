# Used by deploy.sh and canary.sh (source it): which kubectl talks to the cluster and how an image gets into it.
#   k3s on this machine (Linux, WSL)      the cluster installed with: curl -sfL https://get.k3s.io | sh -
#   k3d (k3s inside Docker, any system)   k3d cluster create aisafe -p "443:443@loadbalancer"
NS=aisafe
export MSYS_NO_PATHCONV=1   # Git Bash on Windows: don't rewrite /paths in arguments

if command -v k3s >/dev/null 2>&1; then
  K3S=(k3s); [[ $EUID -eq 0 ]] || K3S=(sudo k3s)
  k() { "${K3S[@]}" kubectl "$@"; }
  import_images() { docker save "$@" | "${K3S[@]}" ctr images import - >/dev/null; }
elif command -v k3d >/dev/null 2>&1; then
  k() { kubectl "$@"; }
  import_images() { k3d image import -c "${K3D_CLUSTER:-aisafe}" "$@" >/dev/null; }
else
  echo "Neither k3s nor k3d was found: see docs/running.md, Kubernetes."; exit 1
fi
k version >/dev/null 2>&1 || { echo "The cluster does not answer (k3s: sudo systemctl start k3s; k3d: k3d cluster start aisafe)."; exit 1; }

EDGE_URL="${EDGE_URL:-https://localhost}"
CURL=(curl -sS --max-time 10 --cacert certs/ca.crt)
[[ "$(uname -s)" == MINGW* ]] && CURL+=(--ssl-no-revoke)   # Windows: a development CA has no revocation list

# An access token of a user who may schedule flights: from Keycloak, or from the local sign-in in stub mode
access_token() {
  if k -n "$NS" get deployment keycloak >/dev/null 2>&1; then
    "${CURL[@]}" "$EDGE_URL/realms/aisafe/protocol/openid-connect/token" -d grant_type=password \
      -d client_id=aisafe-public-cli -d "username=${1:-planner.user}" --data-urlencode "password=$DEMO_USER_PASSWORD" \
      | sed -n 's/.*"access_token":"\([^"]*\)".*/\1/p'
  else
    "${CURL[@]}" "$EDGE_URL/api/auth/login" -H 'Content-Type: application/json' \
      -d "{\"username\":\"atcc\",\"password\":\"$DEMO_USER_PASSWORD\"}" | sed -n 's/.*"token":"\([^"]*\)".*/\1/p'
  fi
}
