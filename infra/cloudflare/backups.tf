# Off-box storage for prod Postgres backups (#3024).
#
# Prod runs on the operator's home server, so Render's managed backups are gone.
# deploy/operator-prod/backup.sh dumps the DB nightly and uploads it here, under
# daily/, and prunes dumps older than its retention itself (provider 4.x has no
# R2 lifecycle resource).
#
# The S3-compatible upload credentials are NOT managed here: minting API tokens
# from CI would need the token-creating permission on the CI token. The operator
# creates one R2 API token in the dash (R2 → Manage API tokens → Object Read &
# Write, scoped to this bucket only) and puts its access key id / secret on the
# server (deploy/operator-prod/env.example). The CI token needs
# `Account / Workers R2 Storage / Edit` to create the bucket.
resource "cloudflare_r2_bucket" "prod_backups" {
  account_id = var.account_id
  name       = "wifihaven-prod-backups"
  location   = "WNAM"
}

output "prod_backups_bucket" {
  description = "R2 bucket for prod Postgres dumps (#3024)."
  value       = cloudflare_r2_bucket.prod_backups.name
}

output "r2_s3_endpoint" {
  description = "S3 endpoint for R2 on this account; WIFIHAVEN_BACKUP_R2_ENDPOINT on the server (#3024)."
  value       = "https://${var.account_id}.r2.cloudflarestorage.com"
}
