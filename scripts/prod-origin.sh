#!/usr/bin/env bash
# Print where prod (api.wifihaven.net) is served from: "render" or "tunnel"
# (the operator's home server behind Cloudflare Tunnel, #3024).
#
# The single source is api_prod_origin in infra/cloudflare/terraform.tfvars,
# the value that also points api.wifihaven.net's DNS record (main.tf). CD's
# prod job reads it here so the deploy step can never disagree with DNS: the
# one cutover flip moves both. Fails loud on a missing, duplicated or unknown
# value rather than guessing.
#
# Usage: scripts/prod-origin.sh [path/to/terraform.tfvars]
set -euo pipefail
tfvars="${1:-$(cd "$(dirname "$0")/.." && pwd)/infra/cloudflare/terraform.tfvars}"

matches="$(grep -E '^[[:space:]]*api_prod_origin[[:space:]]*=' "$tfvars" || true)"
count="$(printf '%s' "$matches" | grep -c . || true)"
if [ "$count" -ne 1 ]; then
  echo "prod-origin: expected exactly one api_prod_origin in $tfvars, found ${count}" >&2
  exit 1
fi
value="$(printf '%s\n' "$matches" | sed -E 's/^[^=]*=[[:space:]]*"([^"]*)".*$/\1/')"
case "$value" in
  render|tunnel) echo "$value" ;;
  *) echo "prod-origin: api_prod_origin must be \"render\" or \"tunnel\", got '${value}'" >&2; exit 1 ;;
esac
