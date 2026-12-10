#!/usr/bin/env bash
#
# attest-tarball.test.sh — attest-tarball.sh against stub `npm`, `circleci` and `cosign`: it waits while npm does not
# serve the version yet and attests once it does, fails with the ERROR line when npm never serves it within the
# budget, and never signs a tarball whose integrity is not the one npm serves. The budget is shortened through
# ATTEST_NPM_WAIT_SECONDS / ATTEST_NPM_POLL_SECONDS.
#
# Usage: bash scripts/ci/attest-tarball.test.sh
set -euo pipefail

SCRIPT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/attest-tarball.sh"
ROOT="$(mktemp -d)"
trap 'rm -rf "$ROOT"' EXIT
FAILED=0

fail() { echo "FAIL: $1" >&2; FAILED=1; }

# Stubs. npm serves the version (view and pack) only after STUB_UNSERVED calls of `npm view` (-1: never) and packs a
# tarball whose integrity is STUB_PACKED_INTEGRITY; each call is logged with its arguments.
BIN="$ROOT/bin"
mkdir -p "$BIN"
cat >"$BIN/npm" <<'SH'
#!/usr/bin/env bash
echo "npm $*" >>"$STUB_DIR/calls"
case "$1" in
  view)
    n=$(($(cat "$STUB_DIR/views" 2>/dev/null || echo 0) + 1)); echo "$n" >"$STUB_DIR/views"
    if [ "$STUB_UNSERVED" = -1 ] || [ "$n" -le "$STUB_UNSERVED" ]; then
      echo "npm error code E404" >&2; echo "npm error 404 No match found for version $2" >&2; exit 1
    fi
    echo "sha512-served" ;;
  pack)
    n=$(cat "$STUB_DIR/views" 2>/dev/null || echo 0)
    if [ "$STUB_UNSERVED" = -1 ] || [ "$n" -le "$STUB_UNSERVED" ]; then
      echo "npm error code ETARGET" >&2; echo "npm error notarget No matching version found for $2." >&2; exit 1
    fi
    # Metadata served, tarball not yet, for the first STUB_TARBALL_LAG packs: what npm 11 prints with --json
    # (the error on stdout) while the CDN still has the tarball's 404.
    p=$(($(cat "$STUB_DIR/packs" 2>/dev/null || echo 0) + 1)); echo "$p" >"$STUB_DIR/packs"
    if [ "$p" -le "${STUB_TARBALL_LAG:-0}" ]; then
      echo '{"error":{"code":"E404","summary":"Not Found - GET https://registry.example/stub-pkg-1.0.0.tgz - Not found"}}'
      exit 1
    fi
    echo "tarball bytes" >stub-pkg-1.0.0.tgz
    echo "[{\"filename\":\"stub-pkg-1.0.0.tgz\",\"integrity\":\"$STUB_PACKED_INTEGRITY\"}]" ;;
  *) echo "unexpected npm $*" >&2; exit 2 ;;
esac
SH
cat >"$BIN/circleci" <<'SH'
#!/usr/bin/env bash
b64() { node -e 'process.stdout.write(Buffer.from(process.argv[1]).toString("base64url"))' "$1"; }
echo "$(b64 '{"alg":"RS256"}').$(b64 '{"iss":"https://oidc.circleci.com/org/o","oidc.circleci.com/project-id":"p","oidc.circleci.com/pipeline-definition-id":"d"}').sig"
SH
cat >"$BIN/cosign" <<'SH'
#!/usr/bin/env bash
echo "cosign $1" >>"$STUB_DIR/calls"
while [ $# -gt 0 ]; do if [ "$1" = --bundle ]; then echo '{}' >"$2"; fi; shift; done
SH
chmod +x "$BIN"/*

# run <case> <unserved> <packed-integrity> <wait-s>: runs the script, leaves its output in $ROOT/<case>/log.
run() {
  local dir="$ROOT/$1"
  mkdir -p "$dir"
  set +e
  STUB_DIR="$dir" STUB_UNSERVED="$2" STUB_PACKED_INTEGRITY="$3" ATTEST_NPM_WAIT_SECONDS="$4" ATTEST_NPM_POLL_SECONDS=1 \
    PATH="$BIN:$PATH" bash "$SCRIPT" stub-pkg 1.0.0 "$dir/out" >"$dir/log" 2>&1
  echo $? >"$dir/status"
  set -e
}

# 1. Not served for two polls, then served: it waits, logs each attempt, attests, and fetched with --prefer-online.
run late 2 sha512-served 30
d="$ROOT/late"
[ "$(cat "$d/status")" = 0 ] || fail "late: exit $(cat "$d/status")"
[ "$(grep -c 'not served yet' "$d/log")" = 2 ] || fail "late: expected 2 'not served yet' lines"
grep -q 'not served yet (attempt 1, .*): npm error code E404' "$d/log" || fail "late: the attempt line does not carry npm's reason"
grep -q '^Verified stub-pkg-1.0.0.tgz' "$d/log" || fail "late: not attested"
[ -f "$d/out/verify.md" ] || fail "late: no verify.md"
! grep '^npm ' "$d/calls" | grep -qv -- '--prefer-online' || fail "late: an npm call without --prefer-online"
echo "--- late"; cat "$d/log"

# 1b. The version served at once but its tarball not for two polls: it waits for the tarball too and logs npm's reason.
STUB_TARBALL_LAG=2 run tarball-lag 0 sha512-served 30
d="$ROOT/tarball-lag"
[ "$(cat "$d/status")" = 0 ] || fail "tarball-lag: exit $(cat "$d/status")"
[ "$(grep -c 'not served yet.*E404: Not Found - GET .*stub-pkg-1.0.0.tgz' "$d/log")" = 2 ] || fail "tarball-lag: expected 2 tarball 404 lines"
grep -q '^Verified stub-pkg-1.0.0.tgz' "$d/log" || fail "tarball-lag: not attested"
echo "--- tarball-lag"; cat "$d/log"

# 2. Never served within the budget: the ERROR line, exit 1, nothing signed.
run never -1 sha512-served 3
d="$ROOT/never"
[ "$(cat "$d/status")" = 1 ] || fail "never: exit $(cat "$d/status")"
grep -qx 'ERROR: stub-pkg@1.0.0 is not served by npm.' "$d/log" || fail "never: no ERROR line"
! grep -q '^cosign' "$d/calls" || fail "never: cosign ran"
echo "--- never"; cat "$d/log"

# 3. A tarball whose integrity is not the served one is never signed, however long npm serves it.
run mismatch 0 sha512-other 3
d="$ROOT/mismatch"
[ "$(cat "$d/status")" = 1 ] || fail "mismatch: exit $(cat "$d/status")"
grep -q 'tarball integrity sha512-other is not the served sha512-served' "$d/log" || fail "mismatch: no integrity reason"
grep -qx 'ERROR: stub-pkg@1.0.0 is not served by npm.' "$d/log" || fail "mismatch: no ERROR line"
! grep -q '^cosign' "$d/calls" || fail "mismatch: cosign ran"
echo "--- mismatch"; cat "$d/log"

if [ "$FAILED" = 0 ]; then echo "attest-tarball.test.sh: ok"; else echo "attest-tarball.test.sh: FAILED" >&2; exit 1; fi
