#!/bin/sh
# Shell-level smoke tests for openwrt/files/etc/init.d/wifihaven
# Run from the openwrt/ directory:  sh test/init_spec.sh
set -e

PASS=0; FAIL=0
INIT="$(cd "$(dirname "$0")/.." && pwd)/files/etc/init.d/wifihaven"

check() {
  if [ "$2" = "ok" ]; then
    printf "  PASS: %s\n" "$1"; PASS=$((PASS + 1))
  else
    printf "  FAIL: %s — %s\n" "$1" "$2"; FAIL=$((FAIL + 1))
  fi
}

[ -f "$INIT" ] || { printf "MISSING: %s\n" "$INIT"; exit 1; }

# 1. Executable bit
[ -x "$INIT" ] \
  && check "init script is executable" ok \
  || check "init script is executable" "missing +x bit"

# 2. Must source /etc/rc.common (procd init contract)
grep -q '/etc/rc.common' "$INIT" \
  && check "sources /etc/rc.common" ok \
  || check "sources /etc/rc.common" "not found"

# 3. Must opt into procd
grep -q 'USE_PROCD=1' "$INIT" \
  && check "declares USE_PROCD=1" ok \
  || check "declares USE_PROCD=1" "not found"

# 4. Must define start_service()
grep -q 'start_service()' "$INIT" \
  && check "defines start_service()" ok \
  || check "defines start_service()" "not found"

# 5. start_service must set the command to wifihaven-agent
grep -q 'wifihaven-agent' "$INIT" \
  && check "command points to wifihaven-agent" ok \
  || check "command points to wifihaven-agent" "not found"

# 5b. dns-tail sidecar must also be started (#259 — hostname attribution)
grep -q 'wifihaven-dns-tail' "$INIT" \
  && check "starts wifihaven-dns-tail sidecar" ok \
  || check "starts wifihaven-dns-tail sidecar" "not found"

# 5c. #3014: blocked-flow events come from the nft drop maps the agent polls;
# the logread-tailing nflog-tail sidecar is gone and must stay gone.
grep -q 'nflog-tail' "$INIT" \
  && check "does not start the removed nflog-tail sidecar" "still referenced" \
  || check "does not start the removed nflog-tail sidecar" ok

# 5d. sni-tail sidecar must also be started (#573 — SNI hostname attribution)
grep -q 'wifihaven-sni-tail' "$INIT" \
  && check "starts wifihaven-sni-tail sidecar" ok \
  || check "starts wifihaven-sni-tail sidecar" "not found"

# 6. Must configure procd_set_param respawn (auto-restart on crash)
grep -q 'procd_set_param respawn' "$INIT" \
  && check "sets procd_set_param respawn" ok \
  || check "sets procd_set_param respawn" "not found"

# 6b. #1864: every instance must be niced BELOW dnsmasq (positive nice) so DNS
# resolution wins the CPU under contention. There are four instances (agent,
# dns-tail, sni-tail, and the #1848 ws sidecar; #3014 removed nflog-tail); each
# carries one `procd_set_param nice`. The sni + ws instances are UCI-gated but
# still appear unconditionally in the script text (the gate is runtime), so the
# static count is 4.
NICE_COUNT=$(grep -c 'procd_set_param nice' "$INIT")
[ "$NICE_COUNT" -eq 4 ] \
  && check "all four instances set procd_set_param nice (count=$NICE_COUNT)" ok \
  || check "all four instances set procd_set_param nice" "expected 4, got $NICE_COUNT"

# 6c. The nice value must be a POSITIVE integer (lower priority than dnsmasq's
# default nice 0). A zero/negative value would not de-prioritise the agent.
WH_NICE=$(sed -n 's/^WIFIHAVEN_NICE=\([0-9-]*\).*/\1/p' "$INIT")
{ [ -n "$WH_NICE" ] && [ "$WH_NICE" -gt 0 ]; } \
  && check "WIFIHAVEN_NICE is a positive integer ($WH_NICE)" ok \
  || check "WIFIHAVEN_NICE is a positive integer" "got '$WH_NICE'"

# 7. Must define service_triggers() for UCI-triggered reload
grep -q 'service_triggers()' "$INIT" \
  && check "defines service_triggers()" ok \
  || check "defines service_triggers()" "not found"

# 8. Reload trigger must reference the wifihaven UCI section
grep -q 'procd_add_reload_trigger.*wifihaven' "$INIT" \
  && check "reload trigger references wifihaven UCI section" ok \
  || check "reload trigger references wifihaven UCI section" "not found"

# 9. START/STOP ordering values must be present
grep -q 'START=' "$INIT" \
  && check "declares START= ordering" ok \
  || check "declares START= ordering" "not found"

grep -q 'STOP=' "$INIT" \
  && check "declares STOP= ordering" ok \
  || check "declares STOP= ordering" "not found"

# 10. stderr logging must be enabled (so procd captures agent errors)
grep -q 'procd_set_param stderr' "$INIT" \
  && check "enables stderr logging via procd" ok \
  || check "enables stderr logging via procd" "not found"

# 11. stdout logging must also be enabled (#228: agent stdout was previously
# discarded, leaving `logread -f | grep wifihaven` empty)
grep -q 'procd_set_param stdout' "$INIT" \
  && check "enables stdout logging via procd" ok \
  || check "enables stdout logging via procd" "not found"

printf "\nResults: %d passed, %d failed\n" "$PASS" "$FAIL"
[ "$FAIL" -eq 0 ]
