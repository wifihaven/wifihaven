#!/usr/bin/env bash
# Tests for scripts/prod-origin.sh (#3024): CD's prod job reads where prod is
# served from out of infra/cloudflare/terraform.tfvars (api_prod_origin), the
# same value that moves api.wifihaven.net's DNS, so the deploy job and the DNS
# record can never disagree. Run by ci.yml's shell-tests job.
set -euo pipefail
SCRIPT="$(cd "$(dirname "$0")" && pwd)/prod-origin.sh"
PASS=0; FAIL=0
pass() { echo "PASS: $*"; PASS=$((PASS+1)); }
fail() { echo "FAIL: $*"; FAIL=$((FAIL+1)); }
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT

run() { printf '%s\n' "$1" > "$T/tfvars"; bash "$SCRIPT" "$T/tfvars" 2>"$T/err"; }

[[ "$(run 'api_prod_origin = "render"')" == render ]] && pass "render" || fail "render"
[[ "$(run 'api_prod_origin   =   "tunnel"   # cutover')" == tunnel ]] && pass "tunnel, spacing + comment" || fail "tunnel"
[[ "$(run $'account_id = "x"\napi_prod_origin = "tunnel"\napi_origin_port = 8081')" == tunnel ]] \
  && pass "picks the key among others" || fail "picks the key among others"
[[ "$(run '# api_prod_origin = "tunnel"')" == "" ]] 2>/dev/null; rc=0; run '# api_prod_origin = "tunnel"' >/dev/null || rc=$?
[[ $rc -ne 0 ]] && pass "commented-out key fails loud" || fail "commented-out key accepted"
rc=0; run 'api_prod_origin = "fly"' >/dev/null || rc=$?
[[ $rc -ne 0 ]] && pass "unknown value fails loud" || fail "unknown value accepted"
rc=0; run 'account_id = "x"' >/dev/null || rc=$?
[[ $rc -ne 0 ]] && pass "missing key fails loud" || fail "missing key accepted"
rc=0; run $'api_prod_origin = "render"\napi_prod_origin = "tunnel"' >/dev/null || rc=$?
[[ $rc -ne 0 ]] && pass "duplicate key fails loud" || fail "duplicate key accepted"

# The real file must parse (guards against a tfvars edit that breaks CD).
real="$(cd "$(dirname "$0")/.." && pwd)/infra/cloudflare/terraform.tfvars"
out="$(bash "$SCRIPT" "$real")" && [[ "$out" == render || "$out" == tunnel ]] \
  && pass "real terraform.tfvars parses ($out)" || fail "real terraform.tfvars does not parse"

echo; echo "prod-origin: ${PASS} passed, ${FAIL} failed"
[[ $FAIL -eq 0 ]]
