#!/usr/bin/env bash
# Tests for gen-imports.sh with a fake curl on PATH. Run: bash gen-imports.test.sh
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
fails=0
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

mkdir -p "$work/bin"
cat >"$work/bin/curl" <<'FAKE'
#!/usr/bin/env bash
url=${!#}
case "$url" in
  */dns_records*) cat "$FIXTURE_DIR/records.json" ;;
  */email/routing/addresses*) cat "$FIXTURE_DIR/addresses.json" ;;
  */email/routing/rules*) cat "$FIXTURE_DIR/rules.json" ;;
  *) exit 22 ;;
esac
FAKE
chmod +x "$work/bin/curl"

write_fixtures() {
  local extra=${1:-}
  python3 - "$work" "$extra" <<'PY'
import json, sys
d, extra = sys.argv[1], sys.argv[2]
z = "wifihaven.net"
recs = [
  ("wifihaven.net", "TXT", '"v=spf1 include:_spf.mx.cloudflare.net ~all"'),
  ("wifihaven.net", "TXT", '"google-site-verification=abc"'),
  ("resend._domainkey." + z, "TXT", '"p=xyz"'),
  ("send." + z, "MX", "feedback-smtp.us-east-1.amazonses.com"),
  ("send." + z, "TXT", '"v=spf1 include:amazonses.com ~all"'),
  ("wifihaven.net", "CNAME", "wifihaven-www.pages.dev"),
  ("wifihaven.net", "MX", "route1.mx.cloudflare.net"),
  ("www." + z, "CNAME", "wifihaven-www.pages.dev"),
  ("staging." + z, "CNAME", "x"), ("app." + z, "CNAME", "x"),
  ("app-staging." + z, "CNAME", "x"), ("api." + z, "CNAME", "x"),
  ("api-staging." + z, "CNAME", "x"), ("e2e-brand." + z, "CNAME", "x"),
  ("e2e-mid." + z, "CNAME", "x"), ("e2e-edge." + z, "A", "192.0.2.10"),
  ("e2e-edge." + z, "AAAA", "2001:db8::10"),
]
if extra == "dup":
  recs.append(("www." + z, "CNAME", "other"))
out = [{"id": "r%d" % i, "name": n, "type": t, "content": c} for i, (n, t, c) in enumerate(recs)]
json.dump({"result": out}, open(d + "/records.json", "w"))
json.dump({"result": [{"id": "a1", "tag": "a1", "email": "sameerbrenn@gmail.com"},
                      {"id": "a2", "tag": "a2", "email": "other@example.com"}]}, open(d + "/addresses.json", "w"))
json.dump({"result": [{"id": "ru1", "tag": "ru1", "matchers": [{"type": "literal", "field": "to", "value": "sameer@wifihaven.net"}]},
                      {"id": "ru2", "tag": "ru2", "matchers": [{"type": "all"}]}]}, open(d + "/rules.json", "w"))
PY
}

run() {
  PATH="$work/bin:$PATH" FIXTURE_DIR="$work" CLOUDFLARE_API_TOKEN=t CF_ACCOUNT_ID=acct CF_ZONE_ID=zone \
    bash "$here/gen-imports.sh" "$work/out.tf"
}

check() { if eval "$2"; then echo "ok   - $1"; else echo "FAIL - $1"; fails=$((fails + 1)); fi; }

# 1. Happy path: every import block, with the right IDs.
write_fixtures
rm -f "$work/out.tf"
run >/dev/null 2>&1
check "writes 17 import blocks" '[ "$(grep -c "^import" "$work/out.tf" 2>/dev/null)" = 17 ]'
check "apex SPF picked by content, not the other apex TXT" 'grep -A2 "cloudflare_record.spf$" "$work/out.tf" | grep -q "\"zone/r0\""'
check "AAAA distinct from A" 'grep -A2 "cloudflare_record.e2e_edge_aaaa$" "$work/out.tf" | grep -q "\"zone/r16\""'
check "email address id is account/tag" 'grep -A2 "email_routing_address.operator_personal$" "$work/out.tf" | grep -q "\"acct/a1\""'
check "email rule id is zone/tag" 'grep -A2 "email_routing_rule.operator_personal_forward$" "$work/out.tf" | grep -q "\"zone/ru1\""'

# 2. Ambiguous match fails loud and writes nothing.
write_fixtures dup
rm -f "$work/out.tf"
run >/dev/null 2>"$work/err"; rc=$?
check "duplicate match exits non-zero" '[ "$rc" != 0 ]'
check "duplicate match names the resource" 'grep -q "cloudflare_record.spa_www" "$work/err"'
check "no partial output file on failure" '[ ! -e "$work/out.tf" ]'

# 3. Missing env is reported all at once.
PATH="$work/bin:$PATH" bash "$here/gen-imports.sh" "$work/out.tf" >/dev/null 2>"$work/err"; rc=$?
check "missing env exits 2" '[ "$rc" = 2 ]'
check "missing env lists all keys" 'grep -q "CLOUDFLARE_API_TOKEN CF_ACCOUNT_ID CF_ZONE_ID" "$work/err"'

[ "$fails" = 0 ] && echo "all passed" || { echo "$fails failed"; exit 1; }
