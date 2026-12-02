#!/usr/bin/env bash
# Forward 127.0.0.1:${LOCAL_PORT:-8765} to the live server container's MCP port over SSH.
# Nothing is published on the host: the port is only reachable on the Docker bridge, and we hop
# through SSH to it. The container IP is resolved each time (it can change across restarts).
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/dev-env.sh
LIVE_CONTAINER="${LIVE_CONTAINER:-$(basename "$LIVE_VOLUME")}"
IP=$(ssh "$DEV_HOST" "docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' $LIVE_CONTAINER")
[ -n "$IP" ] || { echo "could not resolve the live container's IP" >&2; exit 1; }
echo "tunnel: http://127.0.0.1:${LOCAL_PORT:-8765}/mcp -> $IP:8765 (Ctrl-C to stop)"
exec ssh -N -o ExitOnForwardFailure=yes -L "127.0.0.1:${LOCAL_PORT:-8765}:$IP:8765" "$DEV_HOST"
