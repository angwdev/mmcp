#!/usr/bin/env bash
# Build MMCP, push the jar to the dev server, (re)start it and report load problems.
#   scripts/dev-deploy.sh [full|min] [--no-build] [--no-addons] [--without <PluginJarPrefix>]...
# Also builds and copies MMCP's module plugins (mmcp-<id>.jar) from the mmcp-modules clone beside this one
# (MMCP_MODULES_DIR to point elsewhere); a module whose plugin is missing stays idle. full also copies the example
# addon jars (examples/*/build/libs/mmcp-addon-*.jar); min and --no-addons leave them out.
# --without moves matching jars to plugins-disabled/ for this run ("full minus one");
# jars from earlier --without runs are moved back first.
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/dev-env.sh

VARIANT=full
BUILD=1
ADDONS=1
WITHOUT=()
while [ $# -gt 0 ]; do
  case "$1" in
    full|min) VARIANT="$1" ;;
    --no-build) BUILD=0 ;;
    --no-addons) ADDONS=0 ;;
    --without) WITHOUT+=("$2"); shift ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done

MODULES_DIR="${MMCP_MODULES_DIR:-}"
if [ -z "$MODULES_DIR" ]; then
  for d in ../mmcp-modules ../MMCP-modules; do [ -d "$d/modules" ] && MODULES_DIR="$d" && break; done
fi
if [ "$BUILD" = 1 ]; then
  ./gradlew -q jar ${MMCP_GRADLE_ARGS:-}
  [ -n "$MODULES_DIR" ] && (cd "$MODULES_DIR" && ./gradlew -q jar)
fi
JAR=core/build/libs/MMCP.jar
[ -f "$JAR" ] || { echo "missing $JAR" >&2; exit 1; }

DIR="$DEV_ROOT/$VARIANT"
rsync -q "$JAR" "$DEV_HOST:$DIR/plugins/MMCP.jar"
# Module and addon jars: replace whatever the server has with the ones built here.
ssh "$DEV_HOST" "find '$DIR/plugins' -maxdepth 1 -name 'mmcp-*.jar' -delete"
shopt -s nullglob
if [ -n "$MODULES_DIR" ]; then
  modules=("$MODULES_DIR"/modules/*/build/libs/mmcp-*.jar)
  if [ ${#modules[@]} -gt 0 ]; then
    rsync -q "${modules[@]}" "$DEV_HOST:$DIR/plugins/"
    echo "modules: ${#modules[@]} jars from $MODULES_DIR"
  fi
else
  echo "no mmcp-modules clone found beside this one: MMCP runs without its module plugins" >&2
fi
if [ "$VARIANT" = full ] && [ "$ADDONS" = 1 ]; then
  addons=(examples/*/build/libs/mmcp-addon-*.jar)
  if [ ${#addons[@]} -gt 0 ]; then
    rsync -q "${addons[@]}" "$DEV_HOST:$DIR/plugins/"
    echo "addons: ${addons[*]##*/}"
  fi
fi

ssh "$DEV_HOST" bash -s -- "$DIR" "$DEV_CONTAINER" "$DEV_IMAGE" "$DEV_TS_IP" "$DEV_GAME_PORT" "$DEV_MCP_PORT" "$DEV_HEAP" "${WITHOUT[@]+"${WITHOUT[@]}"}" <<'REMOTE'
set -euo pipefail
DIR="$1"; NAME="$2"; IMAGE="$3"; IP="$4"; GAME="$5"; MCP="$6"; HEAP="$7"; shift 7
if [ -d "$DIR/plugins-disabled" ]; then
  find "$DIR/plugins-disabled" -maxdepth 1 -name '*.jar' -exec mv -t "$DIR/plugins/" {} +
  for p in "$@"; do
    find "$DIR/plugins" -maxdepth 1 -name "${p}*.jar" -exec mv -t "$DIR/plugins-disabled/" {} +
  done
fi
docker rm -f "$NAME" >/dev/null 2>&1 || true
docker run -d --name "$NAME" \
  --user "$(id -u):$(id -g)" \
  -e HOME=/home/container \
  -v "$DIR:/home/container" -w /home/container \
  -p "$IP:$GAME:25565" -p "$IP:$MCP:8765" \
  --entrypoint java "$IMAGE" \
  -Xms1G "-Xmx$HEAP" -Dterminal.jline=false -Dterminal.ansi=true \
  -jar server.jar --nogui >/dev/null
echo "started $NAME on $IP:$GAME (mcp $IP:$MCP), waiting for Done..."
# Poll the log instead of following it: `docker logs -f | grep -q -m1` only ends when docker writes again after the
# match, so a server that prints nothing after "Done (" kept it waiting until the timeout. grep reads the whole log
# (no -q), so docker never gets a broken pipe that pipefail would turn into "no match".
deadline=$((SECONDS + 300))
until docker logs "$NAME" 2>&1 | grep 'Done (' >/dev/null; do
  if [ "$(docker inspect -f '{{.State.Running}}' "$NAME" 2>/dev/null)" != "true" ]; then
    echo "the container exited before Done" >&2; docker logs --tail 80 "$NAME"; exit 1
  fi
  if [ "$SECONDS" -ge "$deadline" ]; then
    echo "timed out after 300 s waiting for Done" >&2; docker logs --tail 80 "$NAME"; exit 1
  fi
  sleep 2
done
docker logs "$NAME" 2>&1 | grep -E 'Done \(' | tail -1
echo "--- MMCP lines"
docker logs "$NAME" 2>&1 | grep -E '\[MMCP' | tail -60 || true
echo "--- errors / exceptions"
docker logs "$NAME" 2>&1 | grep -nE 'ERROR|SEVERE|Exception|Could not load|Error occurred' | head -40 || true
REMOTE
