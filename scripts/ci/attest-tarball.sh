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
# Needs `cosign` on PATH (install-cosign.sh) and `circleci run oidc get`.
set -euo pipefail

NAME="${1:?usage: attest-tarball.sh <package-name> <version> <out-dir>}"
VERSION="${2:?usage: attest-tarball.sh <package-name> <version> <out-dir>}"
OUT="${3:?usage: attest-tarball.sh <package-name> <version> <out-dir>}"
mkdir -p "$OUT"

# --- The tarball npm serves. ---
TGZ="$(cd "$OUT" && npm pack "$NAME@$VERSION" --json | node -e 'let s="";process.stdin.on("data",d=>s+=d).on("end",()=>process.stdout.write(JSON.parse(s)[0].filename))')"
TGZ_PATH="$OUT/$TGZ"
SHA256="$(sha256sum "$TGZ_PATH" | cut -d' ' -f1)"
echo "Attesting $NAME@$VERSION: $TGZ, sha256 $SHA256"

# --- The signer. Fulcio takes the token only with the audience "sigstore". ---
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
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
