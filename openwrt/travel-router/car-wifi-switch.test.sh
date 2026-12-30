#!/usr/bin/env bash
# Tests for openwrt/travel-router/car-wifi-switch: which uplink turns the car
# Wi-Fi on or off, and after how many readings. OpenWrt's ifstatus, iwinfo,
# uci, logger and wifi are stubbed on PATH.
#
# Auto-discovered by CI via the *.test.sh pattern.
set -euo pipefail

SCRIPT="$(cd "$(dirname "$0")" && pwd)/car-wifi-switch"
TMP="$(mktemp -d)"
trap 'rm -rf "${TMP}"' EXIT
mkdir -p "${TMP}/bin" "${TMP}/uci"

cat > "${TMP}/bin/ifstatus" <<'STUB'
#!/bin/sh
case " ${STUB_UP:-} " in *" $1 "*) echo '{ "up": true }' ;; *) echo '{ "up": false }' ;; esac
STUB
cat > "${TMP}/bin/iwinfo" <<'STUB'
#!/bin/sh
[ -n "${STUB_SSID:-}" ] && echo "$1 ESSID: \"$STUB_SSID\""
exit 0
STUB
cat > "${TMP}/bin/uci" <<'STUB'
#!/bin/sh
[ "$1" = "-q" ] && shift
case "$1" in
  get) cat "$STUB_UCI/$2" 2>/dev/null || exit 1 ;;
  set) key="${2%%=*}"; printf '%s' "${2#*=}" > "$STUB_UCI/$key" ;;
  show) [ "$2" = travelmate ] && for f in "$STUB_UCI"/travelmate.*; do
          [ -f "$f" ] && echo "${f##*/}='$(cat "$f")'"; done ;;
  commit) echo "commit $2" >> "$STUB_LOG" ;;
esac
STUB
# STUB_NET: ok (the probe gets a 200), http (any HTTP error status, e.g. a 503
# during an API deploy: still internet), down (no connection at all).
cat > "${TMP}/bin/uclient-fetch" <<'STUB'
#!/bin/sh
for a in "$@"; do last="$a"; done
echo "$last" >> "$STUB_PROBES"
case "${STUB_NET:-ok}" in
  ok) exit 0 ;;
  http) echo "HTTP error 503" >&2; exit 8 ;;
  *) echo "Connection error: Network unreachable" >&2; exit 4 ;;
esac
STUB
cat > "${TMP}/bin/logger" <<'STUB'
#!/bin/sh
echo "$*" >> "$STUB_LOG"
STUB
cat > "${TMP}/bin/wifi" <<'STUB'
#!/bin/sh
echo reload >> "$STUB_LOG"
STUB
# A default route is always present, so a check that only looks at routes
# would see a phone in every case below.
cat > "${TMP}/bin/ip" <<'STUB'
#!/bin/sh
echo "default via 192.168.10.1 dev eth0"
STUB
chmod +x "${TMP}"/bin/*

export PATH="${TMP}/bin:${PATH}"
export STUB_UCI="${TMP}/uci" STUB_LOG="${TMP}/log"
export CAR_WIFI_SWITCH_STATE="${TMP}/state" CAR_WIFI_SWITCH_LOG="${TMP}/history"
export STUB_PROBES="${TMP}/probes" CAR_WIFI_SWITCH_REENABLED="${TMP}/reenabled"
printf '%s' 'https://api.example.test' > "${STUB_UCI}/wifihaven.@wifihaven[0].api_url"

PASS=0; FAIL=0
check() {
  if [ "$2" = "$3" ]; then
    printf "  PASS: %s\n" "$1"; PASS=$((PASS + 1))
  else
    printf "  FAIL: %s (want %s, got %s)\n" "$1" "$3" "$2"; FAIL=$((FAIL + 1))
  fi
}
# reset <car Wi-Fi disabled: 0|1> [state line]
reset() {
  for ap in default_radio0 default_radio1; do printf '%s' "$1" > "${STUB_UCI}/wireless.${ap}.disabled"; done
  rm -f "${CAR_WIFI_SWITCH_STATE}" "${STUB_LOG}" "${CAR_WIFI_SWITCH_REENABLED}"; touch "${STUB_LOG}"
  [ -z "${2:-}" ] || echo "$2" > "${CAR_WIFI_SWITCH_STATE}"
}
run() { sh "${SCRIPT}" Home; }
disabled() { cat "${STUB_UCI}/wireless.default_radio0.disabled"; }
reloads() { grep -c '^reload$' "${STUB_LOG}" || true; }

echo "car-wifi-switch"

reset 1 "none 1"
STUB_UP="iphonewan" run
check "iPhone USB turns the car Wi-Fi on after one reading" "$(disabled)" 0
check "  and reloads Wi-Fi once" "$(reloads)" 1

reset 1 "none 1"
STUB_UP="usbwan" run
check "Android USB turns it on" "$(disabled)" 0

reset 1 "none 1"
STUB_UP="trm_wwan" STUB_SSID="Phone Hotspot" run
check "a hotspot that isn't home turns it on" "$(disabled)" 0

reset 0 "phone 4"
STUB_UP="wan" run; STUB_UP="wan" run
check "a WAN cable alone is not a phone (off after 3 readings, not yet at 2)" "$(disabled)" 0
STUB_UP="wan" run
check "  and is off at the third" "$(disabled)" 1

reset 0 "phone 4"
STUB_UP="trm_wwan" STUB_SSID="Home" run
check "home Wi-Fi: still on after one reading" "$(disabled)" 0
STUB_UP="trm_wwan" STUB_SSID="Home" run
check "home Wi-Fi: off after two" "$(disabled)" 1

reset 0 "phone 4"
STUB_UP="iphonewan trm_wwan" STUB_SSID="Home" run; STUB_UP="iphonewan trm_wwan" STUB_SSID="Home" run
check "home Wi-Fi wins over a plugged-in phone" "$(disabled)" 1

reset 0
run
check "first run after boot with no uplink turns it off at once" "$(disabled)" 1

reset 1 "none 5"
STUB_UP="trm_wwan" run
check "a Wi-Fi uplink with no readable network name is not a phone" "$(disabled)" 1

reset 1 "none 1"
STUB_UP="trm_wwan" STUB_SSID="Phone Hotspot" STUB_NET=down run
check "a hotspot with no internet doesn't turn the car Wi-Fi on" "$(disabled)" 1

reset 1 "none 1"
STUB_UP="iphonewan" STUB_NET=down run
check "a USB phone with no internet doesn't either" "$(disabled)" 1

reset 0 "phone 4"
for _ in 1 2; do STUB_UP="trm_wwan" STUB_SSID="Phone Hotspot" STUB_NET=down run; done
check "losing internet on the hotspot: still on after two readings" "$(disabled)" 0
STUB_UP="trm_wwan" STUB_SSID="Phone Hotspot" STUB_NET=down run
check "  and off at the third" "$(disabled)" 1

# Travelmate turns an uplink off, and saves it, after three failed joins.
uplink() { printf '%s' "$2" > "${STUB_UCI}/travelmate.@uplink[$1].enabled"; }
enabled() { cat "${STUB_UCI}/travelmate.@uplink[$1].enabled"; }
reset 1 "none 1"; uplink 0 0; uplink 1 1
run
check "no uplink: an uplink Travelmate gave up on is turned back on" "$(enabled 0)" 1
check "  and the others are left on" "$(enabled 1)" 1
check "  and it's written to the history" "$(grep -c 're-enabled Travelmate uplink @uplink\[0\]' "${CAR_WIFI_SWITCH_LOG}")" 1
reset 1 "none 1"; uplink 0 0
STUB_UP="trm_wwan" STUB_SSID="Phone Hotspot" STUB_NET=down run
check "a phone link with no internet: turned back on too" "$(enabled 0)" 1
reset 1 "none 1"; uplink 0 0
STUB_UP="iphonewan" run
check "with a working phone it's left alone" "$(enabled 0)" 0
reset 1 "none 1"; uplink 0 0; rm -f "${CAR_WIFI_SWITCH_LOG}"
run; uplink 0 0; run
check "turned back on twice without internet: written to the history once" "$(grep -c 're-enabled' "${CAR_WIFI_SWITCH_LOG}")" 1
check "  but turned back on both times" "$(enabled 0)" 1
STUB_UP="iphonewan" run; uplink 0 0; run
check "  and written again after the router had internet in between" "$(grep -c 're-enabled' "${CAR_WIFI_SWITCH_LOG}")" 2
reset 1 "none 1"; uplink 0 0
STUB_UP="trm_wwan" STUB_SSID="Home" run
check "on the home Wi-Fi it's left alone" "$(enabled 0)" 0
reset 1 "none 1"; uplink 0 1; uplink 1 1
run
check "nothing to turn back on: no write to the saved config" "$(grep -c 'commit travelmate' "${STUB_LOG}" || true)" 0
rm -f "${STUB_UCI}"/travelmate.*

reset 1 "none 1"
STUB_UP="iphonewan" STUB_NET=http run
check "an HTTP error from the API still counts as internet" "$(disabled)" 0

rm -f "${STUB_PROBES}"; reset 1 "none 1"
STUB_UP="iphonewan" run
check "the probe goes to the agent's API health endpoint" "$(tail -1 "${STUB_PROBES}")" "https://api.example.test/api/health"

rm -f "${STUB_PROBES}"; reset 1 "none 5"
run
check "no phone uplink, no probe" "$( [ -f "${STUB_PROBES}" ] && echo probed || echo none)" none

rm -f "${CAR_WIFI_SWITCH_LOG}"; reset 1 "none 1"
STUB_UP="iphonewan" run
check "a switch is recorded in the history file" "$(grep -c 'car Wi-Fi on' "${CAR_WIFI_SWITCH_LOG}")" 1

rm -f "${CAR_WIFI_SWITCH_LOG}"; reset 1 "none 5"
STUB_UP="trm_wwan" STUB_SSID="Phone Hotspot" STUB_NET=down run
check "a phone link with no internet is recorded even with no switch" "$(grep -c 'no internet.*Phone Hotspot.*Connection error' "${CAR_WIFI_SWITCH_LOG}")" 1
STUB_UP="trm_wwan" STUB_SSID="Phone Hotspot" STUB_NET=down run
check "  but only once while it stays that way" "$(wc -l < "${CAR_WIFI_SWITCH_LOG}" | tr -d ' ')" 1

seq 1 150 > "${CAR_WIFI_SWITCH_LOG}"; reset 1 "none 5"
STUB_UP="iphonewan" run
check "the history keeps the last 100 lines" "$(wc -l < "${CAR_WIFI_SWITCH_LOG}" | tr -d ' ')" 100

reset 1 "none 5"
run
check "no change, no reload" "$(reloads)" 0

if sh "${SCRIPT}" >/dev/null 2>&1; then r=0; else r=1; fi
check "fails without a home network name" "$r" 1

printf "\n%d passed, %d failed\n" "${PASS}" "${FAIL}"
[ "${FAIL}" -eq 0 ]
