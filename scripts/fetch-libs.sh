#!/usr/bin/env bash
# Copy the Citizens jar the agent body compiles against (no usable Maven artifact, not redistributable) into
# ./libs (git-ignored, never committed). Compile-only. The mmcp-modules repository has its own fetch-libs.sh.
#   scripts/fetch-libs.sh <plugins-folder>       a server's plugins folder, or host:path for rsync over SSH
#   scripts/fetch-libs.sh path/to/Citizens.jar   a single jar
# With scripts/dev-env.local.sh present, the default is that dev server's `full` instance.
set -euo pipefail
cd "$(dirname "$0")/.."
SRC="${1:-}"
if [ -z "$SRC" ] && [ -f scripts/dev-env.local.sh ]; then
  # shellcheck disable=SC1091
  source scripts/dev-env.sh
  SRC="$DEV_HOST:$DEV_ROOT/full/plugins"
fi
[ -n "$SRC" ] || { echo "usage: scripts/fetch-libs.sh <server plugins folder | host:path | Citizens jar>" >&2; exit 2; }
mkdir -p libs
if [ -f "$SRC" ]; then
  cp "$SRC" libs/
else
  rsync -rtq --include='Citizens-*.jar' --exclude='*' "$SRC/" libs/
fi
ls libs | grep -q '^Citizens-.*\.jar$' || { echo "no Citizens-*.jar found in $SRC" >&2; exit 1; }
ls libs | sed 's/^/  /'
