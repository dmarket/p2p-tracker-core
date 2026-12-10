#!/usr/bin/env bash
#
# attest-tarball.sh — signs a published npm tarball with `cosign attest-blob`, keyless, as the CircleCI job that
# published it. npm trusted publishing cannot record provenance for a CircleCI build, so this attestation stands in
# for it: a SLSA v1 provenance statement over the tarball's SHA-256, signed by Sigstore's Fulcio for the job's OIDC
# identity and logged in Rekor.
#
# Usage: attest-tarball.sh <package-name> <version> <out-dir>
#
# The tarball is fetched back from the registry (`npm pack <name>@<version>`, which checks it against the registry's
# integrity), so what is signed is the bytes every `npm install` gets, not a local build that may differ. Writes to
# <out-dir>: the tarball, `<tarball>.sigstore.json` (the bundle, which goes to the GitHub Release) and `verify.md`
# (the commands with this signer, for the Release notes). Verifies the bundle before it returns.
#
# A version just published is not served at once: npm itself says it "may take a few minutes to become available".
# So the script waits until npm serves it — the version's integrity in the registry's metadata, and its tarball
# fetched and matching that integrity — polling every ATTEST_NPM_POLL_SECONDS (15) for up to ATTEST_NPM_WAIT_SECONDS
# (600), and fails if it never does. Both are read for the test; a release leaves them unset.
#
# Needs `cosign` on PATH (install-cosign.sh) and `circleci run oidc get`.
set -euo pipefail

NAME="${1:?usage: attest-tarball.sh <package-name> <version> <out-dir>}"
VERSION="${2:?usage: attest-tarball.sh <package-name> <version> <out-dir>}"
OUT="${3:?usage: attest-tarball.sh <package-name> <version> <out-dir>}"
WAIT_SECONDS="${ATTEST_NPM_WAIT_SECONDS:-600}"
POLL_SECONDS="${ATTEST_NPM_POLL_SECONDS:-15}"
mkdir -p "$OUT"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# --- The tarball npm serves, once it serves it. ---
# --prefer-online: a metadata document cached before the publish must not hide the new version for its max-age.
# `npm pack` checks the bytes against the integrity it resolved; comparing with `npm view`'s makes the agreement
# between the metadata and the tarball this script signs explicit.
fetch_served() {
  local integrity packed
  integrity="$(npm view "$NAME@$VERSION" dist.integrity --prefer-online 2>"$WORK/npm.err")" || return 1
  if [ -z "$integrity" ]; then echo "no dist.integrity for $NAME@$VERSION" >"$WORK/npm.err"; return 1; fi
  # With --json, npm reports a failure as {"error": {...}} on stdout, not stderr: that is the reason to log.
  if ! packed="$(cd "$OUT" && npm pack "$NAME@$VERSION" --prefer-online --json 2>"$WORK/npm.err")"; then
    PACKED="$packed" node -e '
      try { const e = JSON.parse(process.env.PACKED).error; process.stdout.write(`${e.code}: ${e.summary}\n`); } catch {}' \
      | cat - "$WORK/npm.err" >"$WORK/npm.reason" && mv "$WORK/npm.reason" "$WORK/npm.err"
    return 1
  fi
  PACKED="$packed" INTEGRITY="$integrity" node -e '
    const [p] = JSON.parse(process.env.PACKED);
    if (p.integrity !== process.env.INTEGRITY) {
      process.stderr.write(`tarball integrity ${p.integrity} is not the served ${process.env.INTEGRITY}`);
      process.exit(1);
    }
    process.stdout.write(p.filename);' 2>"$WORK/npm.err"
}

attempt=0
START=$SECONDS
until TGZ="$(fetch_served)"; do
  attempt=$((attempt + 1))
  waited=$((SECONDS - START))
  reason="$(grep -m1 -v '^[[:space:]]*$' "$WORK/npm.err" 2>/dev/null || true)"
  if [ "$waited" -ge "$WAIT_SECONDS" ]; then
    echo "npm: $NAME@$VERSION attempt $attempt failed after ${waited}s: ${reason:-no output}" >&2
    echo "ERROR: $NAME@$VERSION is not served by npm." >&2
    exit 1
  fi
  echo "npm: $NAME@$VERSION not served yet (attempt $attempt, ${waited}s of ${WAIT_SECONDS}s): ${reason:-no output}"
  sleep "$POLL_SECONDS"
done
TGZ_PATH="$OUT/$TGZ"
SHA256="$(sha256sum "$TGZ_PATH" | cut -d' ' -f1)"
echo "Attesting $NAME@$VERSION: $TGZ, sha256 $SHA256"

# --- The signer. Fulcio takes the token only with the audience "sigstore". ---
TOKEN_FILE="$WORK/oidc-token"
(umask 077 && circleci run oidc get --claims '{"aud":"sigstore"}' >"$TOKEN_FILE")
CLAIMS="$(node -e 'const t=require("fs").readFileSync(process.argv[1],"utf8").trim().split(".")[1];process.stdout.write(Buffer.from(t,"base64url").toString("utf8"))' "$TOKEN_FILE")"
claim() { node -e 'const c=JSON.parse(process.argv[1]);const v=c[process.argv[2]];process.stdout.write(typeof v==="string"?v:"")' "$CLAIMS" "$1"; }
ISSUER="$(claim iss)"
PROJECT_ID="$(claim oidc.circleci.com/project-id)"
DEFINITION_ID="$(claim oidc.circleci.com/pipeline-definition-id)"
if [ -z "$ISSUER" ] || [ -z "$PROJECT_ID" ] || [ -z "$DEFINITION_ID" ]; then
  echo "ERROR: the job's OIDC token lacks iss, project-id or pipeline-definition-id; Fulcio names the signer by them." >&2
  exit 1
fi
IDENTITY="https://circleci.com/api/v2/projects/$PROJECT_ID/pipeline-definitions/$DEFINITION_ID"
echo "Signer: $IDENTITY, issuer $ISSUER"

# --- What is attested: a SLSA v1 provenance predicate naming the source commit and the CircleCI job. ---
PREDICATE="$WORK/predicate.json"
NAME="$NAME" VERSION="$VERSION" IDENTITY="$IDENTITY" node >"$PREDICATE" <<'JS'
const e = process.env;
const repo = `https://github.com/${e.CIRCLE_PROJECT_USERNAME}/${e.CIRCLE_PROJECT_REPONAME}`;
process.stdout.write(JSON.stringify({
  buildDefinition: {
    buildType: "https://circleci.com/p2p-tracker-core/npm-publish/v1",
    externalParameters: { repository: repo, ref: `refs/heads/${e.CIRCLE_BRANCH ?? ""}`, package: `${e.NAME}@${e.VERSION}` },
    resolvedDependencies: [{ uri: `git+${repo}@refs/heads/${e.CIRCLE_BRANCH ?? ""}`, digest: { gitCommit: e.CIRCLE_SHA1 } }],
  },
  runDetails: {
    builder: { id: e.IDENTITY },
    metadata: { invocationId: e.CIRCLE_BUILD_URL ?? "" },
  },
}));
JS

BUNDLE="$TGZ_PATH.sigstore.json"
cosign attest-blob --yes --identity-token "$TOKEN_FILE" --type slsaprovenance1 --predicate "$PREDICATE" \
  --bundle "$BUNDLE" "$TGZ_PATH"

# --- Checked as a user would check it, before it is published. ---
cosign verify-blob-attestation --bundle "$BUNDLE" --type slsaprovenance1 \
  --certificate-identity "$IDENTITY" --certificate-oidc-issuer "$ISSUER" "$TGZ_PATH" >/dev/null
echo "Verified $TGZ against $BUNDLE."

cat >"$OUT/verify.md" <<EOF
## Verify

\`$TGZ\` (sha256 \`$SHA256\`), the tarball npm serves for \`$NAME@$VERSION\`, is attested keyless with
[Sigstore](https://www.sigstore.dev/) (cosign 3 or later) by the CircleCI project that published it. Fetch it and the
bundle attached to this release, then verify:

\`\`\`bash
npm pack $NAME@$VERSION
cosign verify-blob-attestation $TGZ \\
  --bundle $TGZ.sigstore.json --type slsaprovenance1 \\
  --certificate-identity $IDENTITY \\
  --certificate-oidc-issuer $ISSUER
\`\`\`
EOF
echo "$TGZ" >"$OUT/tarball-name"
