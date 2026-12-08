#!/usr/bin/env bash
# Behavioural tests for deploy/operator-prod/backup.sh (#3024), with `docker`
# replaced by a fake on PATH that logs every call. Run by ci.yml shell-tests.
set -euo pipefail
SRC="$(cd "$(dirname "$0")" && pwd)/backup.sh"
PASS=0; FAIL=0
pass() { echo "PASS: $*"; PASS=$((PASS+1)); }
fail() { echo "FAIL: $*"; FAIL=$((FAIL+1)); }

setup() { # $1 = flyway head the restored DB reports
  T="$(mktemp -d)"; mkdir -p "$T/bin" "$T/install"
  cp "$SRC" "$T/install/backup.sh"
  cat > "$T/install/.env" <<ENV
WIFIHAVEN_DB_USER=wifihaven
WIFIHAVEN_DB_NAME=wifihaven
JVM_HEAP_OPTS=-Xms512m -Xmx1400m
WIFIHAVEN_BACKUP_R2_ENDPOINT=https://acct.r2.cloudflarestorage.com
WIFIHAVEN_BACKUP_R2_BUCKET=wifihaven-prod-backups
WIFIHAVEN_BACKUP_R2_ACCESS_KEY_ID=key
WIFIHAVEN_BACKUP_R2_SECRET_ACCESS_KEY=secret
ENV
  cat > "$T/bin/docker" <<FAKE
#!/usr/bin/env bash
echo "\$*" >> "$T/calls"
case "\$*" in
  *" pg_dump "*) printf 'PGDMP-fake-archive' ;;
  *" pg_restore --list"*) cat >/dev/null ;;
  *" pg_restore "*) cat >/dev/null ;;
  *" lsf "*) grep -o 'wifihaven-[0-9TZ]*\.dump' "$T/calls" | head -1 ;;
  *"flyway_schema_history"*"-d wifihaven_restore_check"*|*"-d wifihaven_restore_check"*"flyway_schema_history"*) echo "${1:-42}" ;;
  *"flyway_schema_history"*) echo 42 ;;
  *"FROM households"*) echo 3 ;;
esac
FAKE
  chmod +x "$T/bin/docker"
}
run() { (cd "$T/install" && PATH="$T/bin:$PATH" bash ./backup.sh "$@") > "$T/out" 2>&1; }

# 1. Happy path with restore check.
setup 42
if run --restore-check \
   && grep -q ' pg_dump ' "$T/calls" \
   && grep -q 'copyto /data/wifihaven-.*\.dump r2:wifihaven-prod-backups/daily/' "$T/calls" \
   && [[ "$(grep -n 'copyto' "$T/calls" | cut -d: -f1)" -lt "$(grep -n ' delete ' "$T/calls" | cut -d: -f1)" ]] \
   && grep -q 'delete r2:wifihaven-prod-backups/daily/ --min-age 14d' "$T/calls" \
   && grep -q '^wifihaven_backup_last_success_timestamp_seconds [0-9]' "$T/install/backup-metrics/wifihaven_backup_last_success_timestamp_seconds.prom" \
   && [[ -f "$T/install/backup-metrics/wifihaven_backup_last_restore_check_success_timestamp_seconds.prom" ]] \
   && grep -q 'DROP DATABASE wifihaven_restore_check' "$T/calls" \
   && ! grep -q 'secret' "$T/calls"; then
  pass "dump, upload, prune after upload, metrics, restore check"
else
  fail "happy path: $(cat "$T/out")"
fi
rm -rf "$T"

# 2. Restore check with a mismatched Flyway head fails and records no restore success.
setup 41
set +e; run --restore-check; rc=$?; set -e
if [[ $rc -ne 0 ]] && grep -q 'restore check FAILED' "$T/out" \
   && [[ ! -f "$T/install/backup-metrics/wifihaven_backup_last_restore_check_success_timestamp_seconds.prom" ]]; then
  pass "restore mismatch fails loud"
else
  fail "restore mismatch rc=$rc: $(cat "$T/out")"
fi
rm -rf "$T"

# 3. Missing settings are all reported at once and nothing is dumped.
setup 42
sed -i '/R2_BUCKET\|R2_SECRET/d' "$T/install/.env"
set +e; run; rc=$?; set -e
if [[ $rc -ne 0 ]] && grep -q 'R2_BUCKET R2_SECRET' "$T/out" && [[ ! -f "$T/calls" ]]; then
  pass "missing settings reported together, no dump"
else
  fail "missing settings rc=$rc: $(cat "$T/out")"
fi
rm -rf "$T"

echo; echo "backup: ${PASS} passed, ${FAIL} failed"
[[ $FAIL -eq 0 ]]
