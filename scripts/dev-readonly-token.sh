#!/usr/bin/env bash
# Dev only: add a read-only bearer token to a dev instance's tokens.yml (hash only, like MMCP does)
# and keep the plaintext in dev/token-ro-<variant>. Takes effect at the next (re)start.
#   scripts/dev-readonly-token.sh [full|min]
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/dev-env.sh
VARIANT="${1:-full}"
mkdir -p dev
TOKEN="mmcp_$(head -c 32 /dev/urandom | base64 | tr '+/' '-_' | tr -d '=')"
HASH=$(printf '%s' "$TOKEN" | sha256sum | cut -d' ' -f1)
ID="ro$(head -c 3 /dev/urandom | od -An -tx1 | tr -d ' \n')"
ssh "$DEV_HOST" bash -s -- "$DEV_ROOT/$VARIANT/plugins/MMCP/tokens.yml" "$ID" "$HASH" <<'REMOTE'
set -euo pipefail
F="$1"; ID="$2"; HASH="$3"
[ -f "$F" ] || { echo "no $F (start the server once first)" >&2; exit 1; }
printf "  %s:\n    sha256: %s\n    scope: READ\n    created: '%s'\n" "$ID" "$HASH" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" >> "$F"
REMOTE
umask 077
printf '%s\n' "$TOKEN" > "dev/token-ro-$VARIANT"
echo "read-only token $ID added; plaintext in dev/token-ro-$VARIANT (restart the server to load it)"
