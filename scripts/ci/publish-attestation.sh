#!/usr/bin/env bash
#
# publish-attestation.sh — attaches the bundle attest-tarball.sh wrote to the GitHub Release of tag v$VERSION, and
# appends its Verify section to the Release notes. Runs under release-writer.sh, which provides RELEASE_TOKEN.
#
# Usage: publish-attestation.sh <out-dir>   (the directory attest-tarball.sh wrote; VERSION from release.env)
#
# Idempotent, like the publish around it: an asset of the same name already there is left as it is, and notes that
# already hold a Verify section are not appended to again.
set -euo pipefail

OUT="${1:?usage: publish-attestation.sh <out-dir>}"
: "${VERSION:?}" "${RELEASE_TOKEN:?}"
REPO="${REPO_SLUG:-dmarket/p2p-tracker-core}"
TGZ="$(cat "$OUT/tarball-name")"
ASSET="$TGZ.sigstore.json"

api() { curl -sSf -H "Authorization: token ${RELEASE_TOKEN}" -H "Accept: application/vnd.github+json" "$@"; }

RELEASE="$(api "https://api.github.com/repos/$REPO/releases/tags/v$VERSION")"
field() { node -e 'const r=JSON.parse(process.argv[1]);const v=process.argv[2].split(".").reduce((o,k)=>o?.[k],r);process.stdout.write(v==null?"":String(v))' "$RELEASE" "$1"; }
RELEASE_ID="$(field id)"
[ -n "$RELEASE_ID" ] || { echo "ERROR: no GitHub Release for v$VERSION." >&2; exit 1; }

HAS_ASSET="$(node -e 'const r=JSON.parse(process.argv[1]);process.stdout.write(String((r.assets||[]).some(a=>a.name===process.argv[2])))' "$RELEASE" "$ASSET")"
if [ "$HAS_ASSET" = "true" ]; then
  echo "$ASSET is already attached to v$VERSION — leaving it."
else
  api -X POST -H "Content-Type: application/json" --data-binary @"$OUT/$ASSET" -o /dev/null \
    "https://uploads.github.com/repos/$REPO/releases/$RELEASE_ID/assets?name=$ASSET"
  echo "Attached $ASSET to v$VERSION."
fi

BODY="$(field body)"
if printf '%s' "$BODY" | grep -q '^## Verify$'; then
  echo "The notes of v$VERSION already hold a Verify section."
else
  BODY="$BODY" VERIFY="$(cat "$OUT/verify.md")" node -e \
    'process.stdout.write(JSON.stringify({body:(process.env.BODY?process.env.BODY.replace(/\s*$/,"")+"\n\n":"")+process.env.VERIFY}))' \
    >"$OUT/release-body.json"
  api -X PATCH --data @"$OUT/release-body.json" -o /dev/null "https://api.github.com/repos/$REPO/releases/$RELEASE_ID"
  echo "Added the Verify section to the notes of v$VERSION."
fi
