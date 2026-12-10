#!/usr/bin/env bash
# Installs cosign into <dir>/cosign: the release binary for linux/amd64 (the CI machine), checked against the SHA256
# pinned here rather than one fetched next to it. Usage: install-cosign.sh <dir>
#
# A version bump changes both lines; the new sum is in that release's cosign_checksums.txt.
set -euo pipefail
COSIGN_VERSION="v3.1.4"
COSIGN_SHA256="424e2c97d0b45fd7a6b608a87f090f35633f4c23ece5f092d48bba11aaf4bbfa"
DIR="$1"

mkdir -p "$DIR"
curl -sSfL --retry 3 --retry-all-errors -o "$DIR/cosign" \
  "https://github.com/sigstore/cosign/releases/download/$COSIGN_VERSION/cosign-linux-amd64"
if ! echo "$COSIGN_SHA256  $DIR/cosign" | sha256sum -c --quiet -; then
  rm -f "$DIR/cosign"
  echo "ERROR: cosign $COSIGN_VERSION does not match its pinned SHA256." >&2
  exit 1
fi
chmod +x "$DIR/cosign"
"$DIR/cosign" version 2>/dev/null | grep -F GitVersion
