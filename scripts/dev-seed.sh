#!/usr/bin/env bash
# Create the throwaway dev server directories on the dev host:
#   $DEV_ROOT/full  server.jar + every plugin jar from live (jars only, never configs)
#   $DEV_ROOT/min   server.jar + MMCP alone (isolation check)
# Idempotent: re-running refreshes server.jar and the plugin jars, keeps worlds and configs.
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/dev-env.sh

ssh "$DEV_HOST" bash -s -- "$DEV_ROOT" "$LIVE_VOLUME" <<'REMOTE'
set -euo pipefail
ROOT="$1"; LIVE="$2"
ME="$(id -u):$(id -g)"
for v in full min; do
  mkdir -p "$ROOT/$v/plugins"
  sudo install -o "$(id -u)" -g "$(id -g)" -m 0644 "$LIVE/server.jar" "$ROOT/$v/server.jar"
  echo "eula=true" > "$ROOT/$v/eula.txt"
  if [ ! -f "$ROOT/$v/server.properties" ]; then
    cat > "$ROOT/$v/server.properties" <<PROPS
motd=MMCP dev ($v)
online-mode=true
server-port=25565
level-name=world
level-type=minecraft\:flat
generator-settings={"layers"\:[{"block"\:"minecraft\:bedrock","height"\:1},{"block"\:"minecraft\:dirt","height"\:2},{"block"\:"minecraft\:grass_block","height"\:1}],"biome"\:"minecraft\:plains"}
generate-structures=false
spawn-protection=0
pause-when-empty-seconds=-1
view-distance=6
simulation-distance=6
difficulty=peaceful
enable-command-block=false
PROPS
  fi
done

# Plugin jars only. A copied config could carry live DB credentials, the
# Velocity forwarding secret or the floodgate key, so configs never leave live.
sudo find "$LIVE/plugins" -maxdepth 1 -type f -name '*.jar' ! -name 'MMCP.jar' -print0 |
  while IFS= read -r -d '' j; do
    sudo install -o "$(id -u)" -g "$(id -g)" -m 0644 "$j" "$ROOT/full/plugins/$(basename "$j")"
  done
mkdir -p "$ROOT/full/plugins-disabled"
echo "full: $(ls "$ROOT/full/plugins" | grep -c '\.jar$') jars"
echo "min:  $(ls "$ROOT/min/plugins" | grep -c '\.jar$') jars"
REMOTE
