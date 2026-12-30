#!/usr/bin/env bash
# Tests for openwrt/travel-router/car-wifi-switch.init: what boot() leaves
# saved for the rest of the boot. uci is stubbed on PATH and records each set.
#
# Auto-discovered by CI via the *.test.sh pattern.
set -euo pipefail

INIT="$(cd "$(dirname "$0")" && pwd)/car-wifi-switch.init"
TMP="$(mktemp -d)"
trap 'rm -rf "${TMP}"' EXIT
mkdir -p "${TMP}/bin"

# `uci show travelmate` prints $STUB_SHOW; set and commit are logged.
cat > "${TMP}/bin/uci" <<'STUB'
#!/bin/sh
[ "$1" = "-q" ] && shift
case "$1" in
  show) [ "$2" = travelmate ] && cat "$STUB_SHOW" ;;
  set) echo "set $2" >> "$STUB_LOG" ;;
  commit) echo "commit $2" >> "$STUB_LOG" ;;
esac
exit 0
STUB
chmod +x "${TMP}/bin/uci"
export PATH="${TMP}/bin:${PATH}"
export STUB_SHOW="${TMP}/show" STUB_LOG="${TMP}/log"

pass=0 fail=0
check() {
  if grep -qxF "$2" "$STUB_LOG"; then pass=$((pass + 1)); else
    fail=$((fail + 1)); echo "FAIL: $1 (no '$2' in:)"; cat "$STUB_LOG"; fi
}
boot_with() {
  printf '%s\n' "$@" > "$STUB_SHOW"
  : > "$STUB_LOG"
  # rc.common supplies the shebang's framework; boot() only needs uci.
  ( . "$INIT"; boot )
}

boot_with "travelmate.global=travelmate" \
  "travelmate.@uplink[0]=uplink" "travelmate.@uplink[0].enabled='0'" \
  "travelmate.@uplink[1]=uplink" "travelmate.@uplink[1].enabled='1'"
check "the car Wi-Fi starts off (2.4 GHz)" "set wireless.default_radio0.disabled=1"
check "the car Wi-Fi starts off (5 GHz)" "set wireless.default_radio1.disabled=1"
check "an uplink Travelmate gave up on is back on" "set travelmate.@uplink[0].enabled=1"
check "every uplink is on" "set travelmate.@uplink[1].enabled=1"
check "the uplinks are saved before Travelmate starts" "commit travelmate"

boot_with "travelmate.global=travelmate"
check "no uplinks: the car Wi-Fi still starts off" "set wireless.default_radio0.disabled=1"

echo "${pass} passed, ${fail} failed"
[ "${fail}" = 0 ]
