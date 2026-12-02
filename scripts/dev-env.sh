# Shared settings for the dev-server scripts. Sourced, not executed.
# Host-specific values live in scripts/dev-env.local.sh (git-ignored; start from scripts/dev-env.example.sh).
_here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [ -f "$_here/dev-env.local.sh" ]; then
  # shellcheck source=/dev/null
  source "$_here/dev-env.local.sh"
fi
: "${DEV_HOST:?set DEV_HOST in scripts/dev-env.local.sh (see scripts/dev-env.example.sh)}"
DEV_TS_IP="${DEV_TS_IP:-127.0.0.1}"
DEV_ROOT="${DEV_ROOT:-/home/ubuntu/mmcp-dev}"
DEV_CONTAINER="${DEV_CONTAINER:-mmcp-dev}"
DEV_GAME_PORT="${DEV_GAME_PORT:-25570}"
DEV_MCP_PORT="${DEV_MCP_PORT:-8765}"
DEV_IMAGE="${DEV_IMAGE:-ghcr.io/pterodactyl/yolks:java_25}"
DEV_HEAP="${DEV_HEAP:-3G}"
LIVE_VOLUME="${LIVE_VOLUME:-}"
