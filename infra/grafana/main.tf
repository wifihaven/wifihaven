# Grafana Cloud dashboard deploy for wifihaven (#1270, follow-up to #1209).
#
# Manages:
#   - One grafana_dashboard resource per JSON under
#     deploy/grafana/dashboards/, sourced directly from the in-repo file so
#     the committed JSON stays canonical (no copy, no drift).
#
# Single stack: this config is applied to one Grafana Cloud stack that serves
# every environment. Its own CD pipeline (master-grafana.yml, the
# `deploy-grafana` job) runs it on push to main whenever a dashboard or this
# Terraform changes, authenticated by the `grafana_url` / `grafana_auth`
# variables (fed from the GRAFANA_URL / GRAFANA_AUTH secrets). Dashboards are
# environment-agnostic — they select their data via the templated
# `${datasource}` variable at view time — so a per-environment dashboard copy
# is unnecessary.
#
# State: remote backend in Cloudflare R2 (the `backend "s3"` block below, with
# lockfile locking; on HCP Terraform until Dec 2026). The dashboards themselves
# are upsert-by-uid idempotent and would survive empty state, but the alerting
# work this unblocks (contact points, the singleton notification policy, rule groups — #1403/#1404/
# #1405) is *stateful*: a create against fresh-every-run empty state either 409s
# on a fixed identifier or accumulates duplicates, and the root notification
# policy has no upsert-by-uid. So Terraform must own its prior state. Migrating
# to the remote backend now (#1406) is the hard prerequisite for that chain;
# the dashboards keep reconciling unchanged. State holds resource IDs but no
# secrets (the Grafana token comes from the grafana_auth var / GRAFANA_AUTH
# secret, not the state). Mirrors the infra/cloudflare backend; see
# README.md "State backend".
#
# A pre-existing folder can still be targeted via the optional `folder_uid`
# variable (the operator creates it once per stack, like the stack itself);
# when unset the dashboards land in the stack's General folder.
#
# Does NOT manage:
#   - The Grafana Cloud stack / instance itself (created once via the Grafana
#     Cloud dashboard).
#   - The datasource: dashboards reference a templated `${datasource}`
#     variable resolved at view time, so the same JSON loads against the
#     Grafana Cloud Prometheus datasource (cloud path) and a self-hosted
#     provisioned Prometheus (#1207) without edits.
#   - The service-account token (operator creates it in Grafana Cloud; value
#     supplied via `grafana_auth` / the GRAFANA_AUTH secret, never committed).

terraform {
  required_version = ">= 1.10"

  # State lives in Cloudflare R2 (S3-compatible), bucket wifihaven-tfstate,
  # one key per stack. It moved off HCP Terraform in Dec 2026 after the HCP
  # security incident and outage. R2 supports If-None-Match conditional writes
  # (https://developers.cloudflare.com/r2/api/s3/conditional-operations/), so
  # use_lockfile gives the same state locking (Terraform >= 1.10). The
  # bucket and its scoped token are created by hand (README.md "State
  # backend"), never by this stack. Credentials come from AWS_ACCESS_KEY_ID /
  # AWS_SECRET_ACCESS_KEY, which master-grafana.yml fills from the
  # TF_STATE_R2_ACCESS_KEY_ID / TF_STATE_R2_SECRET_ACCESS_KEY secrets.
  backend "s3" {
    bucket       = "wifihaven-tfstate"
    key          = "grafana/terraform.tfstate"
    region       = "auto"
    use_lockfile = true
    endpoints = {
      s3 = "https://10e3d73601893b2f3f180b44bc889c75.r2.cloudflarestorage.com"
    }
    use_path_style              = true
    skip_credentials_validation = true
    skip_metadata_api_check     = true
    skip_region_validation      = true
    skip_requesting_account_id  = true
    skip_s3_checksum            = true
  }

  required_providers {
    grafana = {
      source  = "grafana/grafana"
      version = "~> 3.0"
    }
  }
}

provider "grafana" {
  url  = var.grafana_url
  auth = var.grafana_auth
  # Synthetic Monitoring API (the prod /api/health uptime check, #3024).
  sm_url          = var.sm_url
  sm_access_token = var.sm_access_token
}

# ── Dashboards ──────────────────────────────────────────────────────────────
# config_json points at the canonical in-repo JSON. Editing a dashboard in
# Grafana, exporting, and committing the JSON is the source-of-truth workflow
# (docs/design/metrics-observability.md §8); the next push re-applies it.
# overwrite = true makes the apply idempotent by uid and lets it replace a
# dashboard imported by hand with the repo copy.

locals {
  folder     = var.folder_uid != "" ? var.folder_uid : null
  dashboards = ["api-health", "api-self-metrics", "router-fleet", "rollup-health", "db-health", "data-quality-ingest", "enforcement", "router-ws-transport", "spa-ws", "beta-pipeline", "billing"]
  dashfiles  = { for name in local.dashboards : name => "${path.module}/../../deploy/grafana/dashboards/${name}.json" }
}

resource "grafana_dashboard" "wifihaven" {
  for_each    = local.dashfiles
  folder      = local.folder
  overwrite   = true
  config_json = file(each.value)
}
