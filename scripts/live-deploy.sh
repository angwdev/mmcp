#!/usr/bin/env bash
# Copy core/build/libs/MMCP.jar and the module plugins (mmcp-<id>.jar, built in the mmcp-modules clone beside this
# one, or MMCP_MODULES_DIR) into the live server's plugins/ (volume ownership kept). The previous MMCP.jar is kept as
# MMCP.jar.prev; module jars are replaced. Does NOT restart: restart from the Pterodactyl panel when ready. Never
# touches configs.
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/dev-env.sh
: "${LIVE_VOLUME:?set LIVE_VOLUME in scripts/dev-env.local.sh}"
JAR=core/build/libs/MMCP.jar
[ -f "$JAR" ] || { echo "build first: ./gradlew jar" >&2; exit 1; }
MODULES_DIR="${MMCP_MODULES_DIR:-}"
if [ -z "$MODULES_DIR" ]; then
  for d in ../mmcp-modules ../MMCP-modules; do [ -d "$d/modules" ] && MODULES_DIR="$d" && break; done
fi
shopt -s nullglob
modules=()
[ -n "$MODULES_DIR" ] && modules=("$MODULES_DIR"/modules/*/build/libs/mmcp-*.jar)
[ ${#modules[@]} -gt 0 ] || { echo "no module jars: build the mmcp-modules clone first (./gradlew jar there)" >&2; exit 1; }

STAGE="/tmp/mmcp-live.$$"
ssh "$DEV_HOST" "mkdir -p '$STAGE'"
rsync -q "$JAR" "${modules[@]}" "$DEV_HOST:$STAGE/"
(cd "$(dirname "$JAR")" && sha256sum MMCP.jar; for m in "${modules[@]}"; do (cd "$(dirname "$m")" && sha256sum "$(basename "$m")"); done) > /tmp/mmcp-live-sums.$$
rsync -q /tmp/mmcp-live-sums.$$ "$DEV_HOST:$STAGE/SHA256SUMS"; rm -f /tmp/mmcp-live-sums.$$
ssh "$DEV_HOST" bash -s -- "$STAGE" "$LIVE_VOLUME/plugins" <<'REMOTE'
set -euo pipefail
SRC="$1"; DEST="$2"
cd "$SRC" && sha256sum -c --quiet SHA256SUMS || { echo "checksum mismatch" >&2; exit 1; }
OWNER=$(sudo stat -c '%u:%g' "$DEST")
if sudo test -f "$DEST/MMCP.jar"; then sudo cp -p "$DEST/MMCP.jar" "$DEST/MMCP.jar.prev"; fi
sudo find "$DEST" -maxdepth 1 -name 'mmcp-*.jar' -delete
for f in "$SRC"/*.jar; do
  sudo install -o "${OWNER%%:*}" -g "${OWNER##*:}" -m 0644 "$f" "$DEST/$(basename "$f")"
done
rm -rf "$SRC"
sudo ls -la "$DEST/MMCP.jar"; sudo find "$DEST" -maxdepth 1 -name 'mmcp-*.jar' | wc -l | sed 's/$/ module jars/'
REMOTE
echo "Copied MMCP.jar and ${#modules[@]} module jars. Restart the server from the panel to load them."
