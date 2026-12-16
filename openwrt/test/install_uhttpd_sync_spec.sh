#!/bin/sh
# #3053 — install.sh must upgrade uhttpd together with the modules it loads.
#
# On a fresh OpenWrt 25.12.6 image (GL-MT3000) the image shipped uhttpd
# 2026.08.24 and the agent package's `uhttpd-mod-lua` dependency pulled the
# current feed build, 2026.11.05, without upgrading uhttpd itself (the module's
# dependency on uhttpd is not versioned). The older binary could not load the
# newer module and the block-page instance crash-looped. Upgrading uhttpd,
# uhttpd-mod-ubus and uhttpd-mod-lua in one transaction cleared it.
#
# This spec extracts sync_uhttpd_packages() from install.sh and runs it with
# stubbed apk / opkg / init script, then checks where install.sh calls it.
#
# Run from the openwrt/ directory:  sh test/install_uhttpd_sync_spec.sh
set -e

PASS=0; FAIL=0
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
INSTALL="$ROOT/install.sh"

check() {
  if [ "$2" = "ok" ]; then
    printf "  PASS: %s\n" "$1"; PASS=$((PASS + 1))
  else
    printf "  FAIL: %s — %s\n" "$1" "$2"; FAIL=$((FAIL + 1))
  fi
}

[ -f "$INSTALL" ] || { printf "MISSING: %s\n" "$INSTALL"; exit 1; }

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

SIM_SH=$(command -v dash 2>/dev/null || command -v ash 2>/dev/null || command -v sh)

# run_sync PKG_MGR INSTALLED_PKGS — runs sync_uhttpd_packages with the named
# packages reported as installed. Prints the call log.
run_sync() {
  LOG="$TMP/log.$$.$1"
  : > "$LOG"
  "$SIM_SH" -c "
    set -eu
    PKG_MGR='$1'
    SIM_INSTALLED=' $2 '
    SIM_LOG='$LOG'
    UHTTPD_INIT='uhttpd_init'
    info() { :; }
    err()  { printf 'error: %s\n' \"\$*\" >> \"\$SIM_LOG\"; exit 1; }
    uhttpd_init() { printf 'init %s\n' \"\$*\" >> \"\$SIM_LOG\"; }
    apk() {
      case \"\$1 \${2:-}\" in
        'info -e') case \"\$SIM_INSTALLED\" in *\" \$3 \"*) return 0 ;; *) return 1 ;; esac ;;
      esac
      printf 'apk %s\n' \"\$*\" >> \"\$SIM_LOG\"
    }
    opkg() {
      case \"\$1\" in
        list-installed) for p in \$SIM_INSTALLED; do printf '%s - 1.0\n' \"\$p\"; done; return 0 ;;
      esac
      printf 'opkg %s\n' \"\$*\" >> \"\$SIM_LOG\"
    }
    $(sed -n '/^sync_uhttpd_packages()/,/^}/p' "$INSTALL")
    command -v sync_uhttpd_packages >/dev/null 2>&1 \
      || { printf 'EXTRACTION-FAILED\n' >> \"\$SIM_LOG\"; exit 99; }
    sync_uhttpd_packages
  " >/dev/null 2>&1 || true
  cat "$LOG"
}

grep -q '^sync_uhttpd_packages()' "$INSTALL" \
  && check "#3053 install.sh defines sync_uhttpd_packages()" ok \
  || check "#3053 install.sh defines sync_uhttpd_packages()" "missing from install.sh"

# --- apk, LuCI image (uhttpd-mod-ubus present): all three in ONE transaction --
out=$(run_sync apk "uhttpd uhttpd-mod-ubus")
printf '%s\n' "$out" | grep -qx 'apk add -u uhttpd uhttpd-mod-lua uhttpd-mod-ubus' \
  && check "#3053 apk: upgrades uhttpd, uhttpd-mod-lua and uhttpd-mod-ubus in one apk add -u" ok \
  || check "#3053 apk: upgrades uhttpd, uhttpd-mod-lua and uhttpd-mod-ubus in one apk add -u" \
           "expected 'apk add -u uhttpd uhttpd-mod-lua uhttpd-mod-ubus'; got: $out"
printf '%s\n' "$out" | grep -qx 'init restart' \
  && check "#3053 apk: restarts uhttpd so the upgraded binary is the one running" ok \
  || check "#3053 apk: restarts uhttpd so the upgraded binary is the one running" \
           "no uhttpd restart; got: $out"

# --- apk, no LuCI (uhttpd-mod-ubus absent): don't install packages it never had --
out=$(run_sync apk "uhttpd")
printf '%s\n' "$out" | grep -qx 'apk add -u uhttpd uhttpd-mod-lua' \
  && check "#3053 apk: does not add uhttpd-mod-ubus when the image doesn't have it" ok \
  || check "#3053 apk: does not add uhttpd-mod-ubus when the image doesn't have it" \
           "expected 'apk add -u uhttpd uhttpd-mod-lua'; got: $out"

# --- opkg: same set, one install transaction ------------------------------
out=$(run_sync opkg "uhttpd uhttpd-mod-ubus")
printf '%s\n' "$out" | grep -qx 'opkg install uhttpd uhttpd-mod-lua uhttpd-mod-ubus' \
  && check "#3053 opkg: installs/upgrades uhttpd, uhttpd-mod-lua and uhttpd-mod-ubus together" ok \
  || check "#3053 opkg: installs/upgrades uhttpd, uhttpd-mod-lua and uhttpd-mod-ubus together" \
           "expected 'opkg install uhttpd uhttpd-mod-lua uhttpd-mod-ubus'; got: $out"

# --- it must run BEFORE the agent package is installed ---------------------
# Installing the agent first is what pulls the mismatched module.
sync_line=$(grep -n '^sync_uhttpd_packages$' "$INSTALL" | head -n1 | cut -d: -f1)
agent_line=$(grep -n 'apk add --allow-untrusted "\$pkg_path"' "$INSTALL" | head -n1 | cut -d: -f1)
if [ -n "$sync_line" ] && [ -n "$agent_line" ] && [ "$sync_line" -lt "$agent_line" ]; then
  check "#3053 uhttpd packages are synced before the agent package is installed" ok
else
  check "#3053 uhttpd packages are synced before the agent package is installed" \
        "sync call missing or after the agent install (sync=${sync_line:-none}, agent=${agent_line:-none})"
fi

printf "\n%d passed, %d failed\n" "$PASS" "$FAIL"
[ "$FAIL" -eq 0 ]
