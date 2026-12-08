#!/usr/bin/env bash
# Pins the boot-time provisioning of the VM e2e LAN bridge pool.
#
# The pool (wh-lan0..wh-lan6) is created by scripts/vm/lan-bridge-pool-bootstrap.sh,
# but `ip link add … type bridge` devices do NOT survive a reboot. After a
# reboot the pool collapses to whatever is persistent (often just wh-lan0), and
# because the sole surviving bridge is also the reaper-protected headroom slot,
# Gate 3b wedges on "LAN bridge pool exhausted" until an operator reprovisions
# by hand — exactly #3030 (2026-12-08). The fix is a systemd unit that re-runs
# the bootstrap at boot, ordered before the KVM runner instances.
#
# This gate asserts that unit exists, is wired correctly, and does NOT
# re-implement the bridge-creation logic (single source of truth stays in the
# bootstrap script).
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
UNIT="${HERE}/wh-lan-bridge-pool.service"
RUNNER_UNIT="${HERE}/kvm-runner@.service"
BOOTSTRAP="${HERE}/../vm/lan-bridge-pool-bootstrap.sh"
RUNBOOK="${HERE}/../../docs/ops/kvm-runner.md"

fail=0
pass() { printf 'ok   - %s\n' "$1"; }
die()  { printf 'FAIL - %s\n' "$1" >&2; fail=1; }

# 1. The unit ships.
if [[ -f "${UNIT}" ]]; then
  pass "wh-lan-bridge-pool.service exists"
else
  die "wh-lan-bridge-pool.service is missing (${UNIT})"
  # Nothing else can be checked; surface the single root cause.
  exit 1
fi

# 2. It is a oneshot that stays active (so After= ordering is meaningful).
grep -qE '^[[:space:]]*Type=oneshot[[:space:]]*$' "${UNIT}" \
  && pass "Type=oneshot" || die "unit must be Type=oneshot"
grep -qE '^[[:space:]]*RemainAfterExit=yes[[:space:]]*$' "${UNIT}" \
  && pass "RemainAfterExit=yes" || die "unit must set RemainAfterExit=yes"

# 3. It delegates to the bootstrap script — single source of truth. The unit
#    must invoke lan-bridge-pool-bootstrap.sh and must NOT re-implement the
#    bridge creation itself (no inline `ip link add`).
grep -qE '^[[:space:]]*ExecStart=.*/scripts/vm/lan-bridge-pool-bootstrap\.sh[[:space:]]*$' "${UNIT}" \
  && pass "ExecStart runs lan-bridge-pool-bootstrap.sh (SSOT)" \
  || die "ExecStart must invoke scripts/vm/lan-bridge-pool-bootstrap.sh"
# Ignore comment lines (systemd comments start with '#' or ';') — the guard is
# about actual directives, not the prose explaining why the unit exists.
if grep -vE '^[[:space:]]*[#;]' "${UNIT}" | grep -qE 'ip[[:space:]]+link[[:space:]]+add'; then
  die "unit must not re-implement bridge creation (found 'ip link add'); delegate to the bootstrap script"
else
  pass "no duplicated 'ip link add' logic in the unit"
fi

# 4. The script it points at actually exists and is executable.
if [[ -x "${BOOTSTRAP}" ]]; then
  pass "lan-bridge-pool-bootstrap.sh exists and is executable"
else
  die "lan-bridge-pool-bootstrap.sh missing or not executable (${BOOTSTRAP})"
fi

# 5. It is installable at boot.
grep -qE '^[[:space:]]*WantedBy=multi-user\.target[[:space:]]*$' "${UNIT}" \
  && pass "WantedBy=multi-user.target (enabled at boot)" \
  || die "unit must be WantedBy=multi-user.target"

# 6. The runners start AFTER the pool is provisioned, and HARD-require it, so a
#    freshly-booted host never runs a job against a collapsed pool. Requires=
#    (not soft Wants=) so a failed/absent pool unit fails the runner loudly
#    rather than silently degrading to the #3030 symptom (no-dark-by-default).
if [[ -f "${RUNNER_UNIT}" ]]; then
  grep -qE '^[[:space:]]*After=.*\bwh-lan-bridge-pool\.service\b' "${RUNNER_UNIT}" \
    && pass "kvm-runner@.service After= wh-lan-bridge-pool.service" \
    || die "kvm-runner@.service must order After= wh-lan-bridge-pool.service"
  grep -qE '^[[:space:]]*Requires=.*\bwh-lan-bridge-pool\.service\b' "${RUNNER_UNIT}" \
    && pass "kvm-runner@.service Requires= wh-lan-bridge-pool.service (fail-loud)" \
    || die "kvm-runner@.service must Requires= wh-lan-bridge-pool.service (hard dep; no-dark-by-default)"
else
  die "kvm-runner@.service missing (${RUNNER_UNIT})"
fi

# 7. The runbook documents installing it (so the reboot-persistence step isn't
#    silently dropped on the next host bootstrap).
if [[ -f "${RUNBOOK}" ]]; then
  grep -q 'wh-lan-bridge-pool\.service' "${RUNBOOK}" \
    && pass "docs/ops/kvm-runner.md references wh-lan-bridge-pool.service" \
    || die "docs/ops/kvm-runner.md must document installing wh-lan-bridge-pool.service"
else
  die "docs/ops/kvm-runner.md missing (${RUNBOOK})"
fi

exit "${fail}"
