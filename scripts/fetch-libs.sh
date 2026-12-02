#!/usr/bin/env bash
# Copy Citizens (the agent body compiles against it; no usable Maven artifact) from the dev server's `full` instance
# into ./libs (git-ignored, never committed). Compile-only. The mmcp-modules repository has its own fetch-libs.sh.
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/dev-env.sh
mkdir -p libs
rsync -rtq --include='Citizens-*.jar' --exclude='*' "$DEV_HOST:$DEV_ROOT/full/plugins/" libs/
ls libs | sed 's/^/  /'
