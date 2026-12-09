#!/usr/bin/env bash
# Nightly off-box backup of the hosted prod Postgres (#3024).
#
#   ./backup.sh                  dump, verify, upload to R2, prune old dumps
#   ./backup.sh --restore-check  also restore the fresh dump into a scratch DB
#                                and compare it with prod (Sundays by default)
#
# Runs from the operator-prod install dir (next to .env and the compose files),
# normally via wifihaven-backup.timer. Reads its settings from .env:
#   WIFIHAVEN_DB_USER, WIFIHAVEN_DB_NAME            (the stack's own)
#   WIFIHAVEN_BACKUP_R2_ENDPOINT, _BUCKET,
#   WIFIHAVEN_BACKUP_R2_ACCESS_KEY_ID, _SECRET_ACCESS_KEY   (required)
#   WIFIHAVEN_BACKUP_RETENTION_DAYS                 (default 14)
#
# On success it writes Prometheus textfile metrics to ./backup-metrics/, which
# Alloy ships to Grafana Cloud; alerts W21 (backup) and W22 (restore check)
# fire when the last success is too old, so silent failures get noticed.
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"

RESTORE_CHECK=0
case "${1:-}" in
  --restore-check) RESTORE_CHECK=1 ;;
  "") [ "$(date +%u)" = 7 ] && RESTORE_CHECK=1 ;;
  *) echo "usage: $0 [--restore-check]" >&2; exit 2 ;;
esac

COMPOSE=(docker compose -f docker-compose.prod.yml -f docker-compose.operator-prod.yml --env-file .env)
RCLONE_IMAGE=rclone/rclone:1.68.2
METRICS_DIR=./backup-metrics

# .env can't be `source`d (unquoted values with spaces), so read keys directly.
envval() { grep -E "^$1=" .env | tail -1 | cut -d= -f2- || true; }
DB_USER="$(envval WIFIHAVEN_DB_USER)"
DB_NAME="$(envval WIFIHAVEN_DB_NAME)"
R2_ENDPOINT="$(envval WIFIHAVEN_BACKUP_R2_ENDPOINT)"
R2_BUCKET="$(envval WIFIHAVEN_BACKUP_R2_BUCKET)"
R2_KEY="$(envval WIFIHAVEN_BACKUP_R2_ACCESS_KEY_ID)"
R2_SECRET="$(envval WIFIHAVEN_BACKUP_R2_SECRET_ACCESS_KEY)"
RETENTION_DAYS="$(envval WIFIHAVEN_BACKUP_RETENTION_DAYS)"
RETENTION_DAYS="${RETENTION_DAYS:-14}"
# Report every missing required key at once, then fail.
missing=()
for v in DB_USER DB_NAME R2_ENDPOINT R2_BUCKET R2_KEY R2_SECRET; do
  [ -n "${!v}" ] || missing+=("$v")
done
if [ "${#missing[@]}" -gt 0 ]; then
  echo "backup: missing in .env (see deploy/operator-prod/env.example): ${missing[*]}" >&2
  exit 1
fi
[[ "$RETENTION_DAYS" =~ ^[1-9][0-9]*$ ]] || { echo "backup: WIFIHAVEN_BACKUP_RETENTION_DAYS must be a positive integer" >&2; exit 1; }

work="$(mktemp -d /var/tmp/wifihaven-backup.XXXXXX)"
trap 'rm -rf "$work"' EXIT
stamp="$(date -u +%Y%m%dT%H%M%SZ)"
name="wifihaven-${stamp}.dump"
dump="${work}/${name}"

psql_prod() { "${COMPOSE[@]}" exec -T postgres psql -U "$DB_USER" -d "$1" -tAX -v ON_ERROR_STOP=1 -c "$2"; }

echo "backup: dumping ${DB_NAME}"
"${COMPOSE[@]}" exec -T postgres pg_dump -U "$DB_USER" -d "$DB_NAME" -Fc -Z 6 > "$dump"
[ -s "$dump" ] || { echo "backup: empty dump" >&2; exit 1; }
# The archive's table of contents must parse, or the dump is unusable.
"${COMPOSE[@]}" exec -T postgres pg_restore --list < "$dump" > /dev/null
size="$(stat -c %s "$dump")"
echo "backup: ${name} is ${size} bytes"

# rclone settings go in a 0600 env file, not `-e KEY=value`, so the R2 secret
# never appears in `ps` on the host.
rclone_env="${work}/rclone.env"
( umask 077; printf '%s\n' \
    RCLONE_CONFIG_R2_TYPE=s3 \
    RCLONE_CONFIG_R2_PROVIDER=Cloudflare \
    "RCLONE_CONFIG_R2_ENDPOINT=${R2_ENDPOINT}" \
    "RCLONE_CONFIG_R2_ACCESS_KEY_ID=${R2_KEY}" \
    "RCLONE_CONFIG_R2_SECRET_ACCESS_KEY=${R2_SECRET}" \
    RCLONE_S3_NO_CHECK_BUCKET=true > "$rclone_env" )
rclone() {
  docker run --rm -v "${work}:/data:ro" --env-file "$rclone_env" "$RCLONE_IMAGE" "$@"
}

echo "backup: uploading to r2:${R2_BUCKET}/daily/${name}"
rclone copyto "/data/${name}" "r2:${R2_BUCKET}/daily/${name}"
rclone lsf "r2:${R2_BUCKET}/daily/" | grep -qx "$name" \
  || { echo "backup: upload not listed in the bucket" >&2; exit 1; }
# Prune only after this run's upload is confirmed, so a run of failures can
# never leave the bucket empty.
rclone delete "r2:${R2_BUCKET}/daily/" --min-age "${RETENTION_DAYS}d"

write_metric() { # name value help
  mkdir -p "$METRICS_DIR"
  local f="${METRICS_DIR}/$1.prom"
  printf '# HELP %s %s\n# TYPE %s gauge\n%s %s\n' "$1" "$3" "$1" "$1" "$2" > "$f.tmp"
  mv "$f.tmp" "$f"
}
write_metric wifihaven_backup_last_success_timestamp_seconds "$(date +%s)" \
  "Unix time of the last prod Postgres dump uploaded to R2 (#3024)."
write_metric wifihaven_backup_last_size_bytes "$size" \
  "Size of the last uploaded prod Postgres dump (#3024)."

if [ "$RESTORE_CHECK" -eq 1 ]; then
  check_db=wifihaven_restore_check
  echo "backup: restore check into ${check_db}"
  psql_prod postgres "DROP DATABASE IF EXISTS ${check_db}" > /dev/null
  psql_prod postgres "CREATE DATABASE ${check_db}" > /dev/null
  "${COMPOSE[@]}" exec -T postgres pg_restore -U "$DB_USER" -d "$check_db" \
    --no-owner --no-acl --exit-on-error < "$dump"
  # Same Flyway head as prod, and the core tables are populated.
  q_head="SELECT max(installed_rank) FROM flyway_schema_history WHERE success"
  q_hh="SELECT count(*) FROM households"
  prod_head="$(psql_prod "$DB_NAME" "$q_head")"
  rest_head="$(psql_prod "$check_db" "$q_head")"
  rest_hh="$(psql_prod "$check_db" "$q_hh")"
  psql_prod postgres "DROP DATABASE ${check_db}" > /dev/null
  if [ "$prod_head" != "$rest_head" ] || [ "${rest_hh:-0}" -lt 1 ]; then
    echo "backup: restore check FAILED (flyway head prod=${prod_head} restored=${rest_head}, households=${rest_hh})" >&2
    exit 1
  fi
  echo "backup: restore check ok (flyway head ${rest_head}, ${rest_hh} households)"
  write_metric wifihaven_backup_last_restore_check_success_timestamp_seconds "$(date +%s)" \
    "Unix time of the last successful restore of a prod dump into a scratch DB (#3024)."
fi
echo "backup: done"
