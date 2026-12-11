# Cloudflare resources for wifihaven (#613).
#
# Manages:
#   - Three Cloudflare Pages projects (Direct Upload — CI pushes via wrangler):
#     wifihaven (SPA), wifihaven-staging (SPA), wifihaven-www (marketing).
#   - Five Pages custom domains (apex, www, staging, app, app-staging). apex/www
#     front the marketing project; app/app-staging front the SPA (#1842).
#   - CNAMEs for api / api-staging. api-staging is DNS-only to Render; api
#     follows var.api_prod_origin (Render, or the home tunnel — #3024).
#   - The wifihaven-home Cloudflare Tunnel, its ingress, the api-home / ssh
#     hostnames and the SSH Access app (tunnel.tf, #3024).
#
# Does NOT manage:
#   - The wifihaven.net zone itself (added once via the Cloudflare dash; NS
#     flip at the registrar is a one-shot manual step).
#   - The Cloudflare API token (operator creates in the dash; secret stored
#     in GitHub repo + 1Password).
#   - Web Analytics on the SPA Pages projects (wifihaven / wifihaven-staging).
#     It is ON — observed on app-staging, where Pages injected the beacon
#     (#2468); prod is assumed to match but was not checked. Dashboard state
#     only: the cloudflare ~> 4.40 provider pinned below does expose
#     web_analytics_tag / web_analytics_token, but only on
#     cloudflare_pages_project's `build_config` — the Pages *build* process,
#     which these Direct Upload projects (no `source` block; CI pushes built
#     assets via wrangler) never run — and cloudflare_web_analytics_site is
#     zone/host-scoped RUM (auto_install + zone_tag/host), a different
#     mechanism from the Pages project toggle. Neither was tested with an
#     apply. It is load-bearing on the SPA's CSP: with it on, Pages injects
#     https://static.cloudflareinsights.com/beacon.min.js, which
#     web/public/_headers must allowlist in script-src or
#     the beacon is blocked and collects nothing (#2468 — it had been blocked
#     since #2082). If Web Analytics is ever turned off, drop that host from
#     the script-src allowlist and its pin in web/src/security-headers.test.ts.
#
# State: remote backend in Cloudflare R2 (the `backend "s3"` block below, with
# lockfile locking; on HCP Terraform until Dec 2026). The API token comes from
# CLOUDFLARE_API_TOKEN env, not a tfvars file. Since #3024 the state also holds
# one secret: the home tunnel's generated secret and connector token
# (tunnel.tf) — treat access to the state bucket accordingly.
# Applies are CI-driven on merge to main via
# .github/workflows/master-cloudflare.yml; see README.md "State backend".

terraform {
  required_version = ">= 1.10"

  # State lives in Cloudflare R2 (S3-compatible), bucket wifihaven-tfstate,
  # one key per stack. It moved off HCP Terraform in Dec 2026 after the HCP
  # security incident and outage. R2 supports If-None-Match conditional writes
  # (https://developers.cloudflare.com/r2/api/s3/conditional-operations/), so
  # use_lockfile gives the same state locking (Terraform >= 1.10). The
  # bucket and its scoped token are created by hand (README.md "State
  # backend"), never by this stack. Credentials come from AWS_ACCESS_KEY_ID /
  # AWS_SECRET_ACCESS_KEY, which master-cloudflare.yml fills from the
  # TF_STATE_R2_ACCESS_KEY_ID / TF_STATE_R2_SECRET_ACCESS_KEY secrets.
  backend "s3" {
    bucket       = "wifihaven-tfstate"
    key          = "cloudflare/terraform.tfstate"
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
    cloudflare = {
      source  = "cloudflare/cloudflare"
      version = "~> 4.40"
    }
    # Generates the home tunnel's secret (tunnel.tf, #3024).
    random = {
      source  = "hashicorp/random"
      version = "~> 3.6"
    }
  }
}

provider "cloudflare" {
  # Reads CLOUDFLARE_API_TOKEN from the environment.
}

# ── Pages projects ──────────────────────────────────────────────────────────

resource "cloudflare_pages_project" "prod" {
  account_id        = var.account_id
  name              = "wifihaven"
  production_branch = "main"
  # No `source` block → Direct Upload project. CI pushes via wrangler.
}

resource "cloudflare_pages_project" "staging" {
  account_id        = var.account_id
  name              = "wifihaven-staging"
  production_branch = "main"
}

# Marketing site project (#1842 / epic #1832). Fronts the apex + www, distinct
# from the SPA (which now lives on the `wifihaven` project at app.wifihaven.net).
# Direct Upload — CI pushes the static web-marketing/site/ via wrangler from
# .github/workflows/master-marketing.yml. On first rollout this apply must land
# before that deploy job runs (the project must exist for wrangler to target).
resource "cloudflare_pages_project" "marketing" {
  account_id        = var.account_id
  name              = "wifihaven-www"
  production_branch = "main"
}

# ── Pages custom domains ────────────────────────────────────────────────────
# When the apex zone is on the same Cloudflare account, the provider wires
# the underlying DNS records automatically. Cert issuance is DNS-01 — no
# ACME path-interception class of bug (#609).

# Apex + www now front the MARKETING project (#1842). The SPA moved to its own
# host (app.wifihaven.net, below); apex and www both serve the static landing
# page. Repointing project_name replaces the domain attachment — a brief gap on
# the apex's Pages backing, which is acceptable for the marketing landing page.
resource "cloudflare_pages_domain" "apex" {
  account_id   = var.account_id
  project_name = cloudflare_pages_project.marketing.name # "wifihaven-www"
  domain       = "wifihaven.net"
}

resource "cloudflare_pages_domain" "www" {
  account_id   = var.account_id
  project_name = cloudflare_pages_project.marketing.name # "wifihaven-www"
  domain       = "www.wifihaven.net"
}

resource "cloudflare_pages_domain" "staging" {
  account_id   = var.account_id
  project_name = cloudflare_pages_project.staging.name
  domain       = "staging.wifihaven.net"
}

# App host on the existing prod/staging Pages projects (#1832, sub-issue #1839).
# ADDITIVE: the SPA also answers on app.* alongside the existing apex/www so
# nothing breaks while we verify. Cut-over of the canonical host, CORS/JWT, and
# the staging→app redirect are later sub-issues (#1840/#1841); not done here.
resource "cloudflare_pages_domain" "app" {
  account_id   = var.account_id
  project_name = cloudflare_pages_project.prod.name # "wifihaven"
  domain       = "app.wifihaven.net"
}

resource "cloudflare_pages_domain" "app_staging" {
  account_id   = var.account_id
  project_name = cloudflare_pages_project.staging.name # "wifihaven-staging"
  domain       = "app-staging.wifihaven.net"
}

# ── DNS: API CNAMEs ─────────────────────────────────────────────────────────
# The Render targets are DNS-only (grey cloud): Render terminates TLS. The home
# tunnel target (#3024) is necessarily proxied. Behind it, clientIp() in
# Routes.scala (the per-IP rate-limit key) finds no X-Real-IP, because Cloudflare
# strips that header before the origin, and falls back to the rightmost
# X-Forwarded-For hop, which Cloudflare's proxy sets to the visitor IP
# (developers.cloudflare.com/fundamentals/reference/http-headers/). Whether
# cloudflared appends a hop of its own is unverified.
# Confirm on api-home during the soak (deploy/operator-prod/README.md).

resource "cloudflare_record" "spf" {
  zone_id = var.zone_id
  name    = "wifihaven.net"
  type    = "TXT"
  content = "\"v=spf1 include:_spf.mx.cloudflare.net ~all\""
  proxied = false
  ttl     = 1
  # Apex SPF authorizes Cloudflare Email Routing to forward mail on our behalf
  # (#2198). Email Routing's forwarding return-path is under wifihaven.net, so
  # the forwarding destination evaluates THIS apex SPF; a strict `-all`
  # would make forwarded mail fail SPF, which is why Cloudflare flags `-all` as
  # conflicting and its docs say to MERGE existing SPF into
  # `include:_spf.mx.cloudflare.net ~all`. Resend still sends via
  # send.wifihaven.net (its own SPF on that subdomain, cloudflare_record.send_spf
  # below), unaffected by this apex value. Exactly ONE apex `v=spf1` TXT — do not
  # add a second (permerror). Superseded the earlier apex `-all` (#613/#2202),
  # which predated inbound Email Routing.
  comment = "SPF: authorize Cloudflare Email Routing forwarding; Resend via send. (#2198)"
}

# ── Resend sending DNS records (send.wifihaven.net) ─────────────────────────
# Codify the Resend "sending" records for the #578 email transport (activation
# #2196) so DKIM/SPF/DMARC pass. Region us-east-1; Resend domain
# 129d9ba0-f9a2-495a-9650-47f8ff8e0c50. Plain create — the records did not
# exist before this change; Resend verifies the domain once these apply.

# DKIM: domain-unique 1024-bit public key from the Resend dashboard. Public
# key material — safe to commit.
resource "cloudflare_record" "resend_dkim" {
  zone_id = var.zone_id
  name    = "resend._domainkey"
  type    = "TXT"
  content = "\"p=MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQCqrTo2ry2vqofKJLFJicNAjmpwmNJvlbDwtHZ8CGDXf1dfe3qEo0spNVSuWRyYWtWEccmEYuXHR8HVhdabPca0YXLsu4lS4tTbMx9k1Q8ArtaT8jbWI8PD7I4b3ZdHgkoULCCGbr3jw1qVz76TovFaxkIvRwQwlyVqX+DZQpuHEwIDAQAB\""
  proxied = false
  ttl     = 1
  comment = "Resend DKIM for wifihaven.net (#578, #2202)"
}

# Bounce / return-path MX for the send. subdomain (Resend/us-east-1).
resource "cloudflare_record" "send_mx" {
  zone_id  = var.zone_id
  name     = "send"
  type     = "MX"
  priority = 10
  content  = "feedback-smtp.us-east-1.amazonses.com"
  proxied  = false
  ttl      = 1
  comment  = "Resend bounce/return-path MX (#578, #2202)"
}

# SPF for the send. subdomain — the envelope sender Resend uses.
resource "cloudflare_record" "send_spf" {
  zone_id = var.zone_id
  name    = "send"
  type    = "TXT"
  content = "\"v=spf1 include:amazonses.com ~all\""
  proxied = false
  ttl     = 1
  comment = "Resend SPF for send.wifihaven.net (#578, #2202)"
}

# ── Email Routing: sameer@wifihaven.net → sameerbrenn@gmail.com (#2204) ──
# A personal alias the operator can hand out selectively (partners, escalations,
# "email me directly"). A plain forward straight to a real, monitored external
# inbox. The apex SPF (cloudflare_record.spf, `include:_spf.mx.cloudflare.net ~all`) already
# authorizes Cloudflare to forward on our behalf, so this alias is covered without
# any SPF change. (support@ and press@ were routed to Plain and the press Email
# Worker until #2959 removed them; those addresses no longer receive mail.)
#
# ENABLING EMAIL ROUTING ON THE ZONE IS AN OPERATOR/DASHBOARD STEP — NOT managed
# by Terraform here. A *scoped* Cloudflare API token cannot perform the zone
# "enable Email Routing" onboarding action even with `Zone → Email Routing Rules
# → Edit`: the CI token creates addresses and rules fine, but the enable call
# returns `Authentication error (10000)` (verified on PR #2243's apply). This is
# the same class of Cloudflare-managed action as the MX records below, so we
# treat it identically: the operator enables Email Routing once in the dash
# (Email → Email Routing → Enable), which also provisions the apex
# route1/2/3.mx.cloudflare.net MX with Cloudflare-assigned (zone-specific)
# priorities. We do NOT author those MX as cloudflare_record resources (guessed
# priorities would be wrong; they live outside Terraform state, so no drift).
# There is deliberately no `cloudflare_email_routing_settings` resource — it only
# ever failed to apply. The rule below just requires routing to already be on.

# Destination address: the operator's real external inbox. Not a secret.
#
# One-time MANUAL verification required: Cloudflare emails a confirmation link to
# sameerbrenn@gmail.com before it will forward to it. The operator must
# click that link from that inbox. Terraform CANNOT complete this step — the
# `verified` attribute stays null until confirmed, and forwarding does not work
# until then.
resource "cloudflare_email_routing_address" "operator_personal" {
  account_id = var.account_id
  email      = "sameerbrenn@gmail.com"
}

# Forward sameer@wifihaven.net → the operator's personal inbox above.
resource "cloudflare_email_routing_rule" "operator_personal_forward" {
  zone_id = var.zone_id
  name    = "sameer@wifihaven.net -> sameerbrenn@gmail.com (#2204)"
  enabled = true

  matcher {
    type  = "literal"
    field = "to"
    value = "sameer@wifihaven.net"
  }

  action {
    type  = "forward"
    value = [cloudflare_email_routing_address.operator_personal.email]
  }

  # Routing must already be enabled on the zone (the operator/dashboard step
  # documented above) for this rule to apply.
}

# Apex + www CNAME to the MARKETING project's .pages.dev (#1842). Stays proxied
# (orange cloud) so the zone-level redirect ruleset below can fire at the edge.
resource "cloudflare_record" "spa_apex" {
  zone_id = var.zone_id
  name    = "wifihaven.net"
  type    = "CNAME"
  content = "wifihaven-www.pages.dev"
  proxied = true
  ttl     = 1
  comment = "Cloudflare Pages wifihaven-www — marketing (#1842)"
}

resource "cloudflare_record" "spa_www" {
  zone_id = var.zone_id
  name    = "www"
  type    = "CNAME"
  content = "wifihaven-www.pages.dev"
  proxied = true
  ttl     = 1
  comment = "Cloudflare Pages wifihaven-www — marketing (#1842)"
}

resource "cloudflare_record" "spa_staging" {
  zone_id = var.zone_id
  name    = "staging"
  type    = "CNAME"
  content = "wifihaven-staging.pages.dev"
  proxied = true
  ttl     = 1
  comment = "Cloudflare Pages wifihaven-staging (#613)"
}

resource "cloudflare_record" "spa_app" {
  zone_id = var.zone_id
  name    = "app"
  type    = "CNAME"
  content = "wifihaven.pages.dev"
  proxied = true
  ttl     = 1
  comment = "Cloudflare Pages wifihaven — app host (#1832)"
}

resource "cloudflare_record" "spa_app_staging" {
  zone_id = var.zone_id
  name    = "app-staging"
  type    = "CNAME"
  content = "wifihaven-staging.pages.dev"
  proxied = true
  ttl     = 1
  comment = "Cloudflare Pages wifihaven-staging — app host (#1832)"
}

# NOTE: there is no zone-level redirect ruleset. The marketing split (#1842)
# briefly shipped a `cloudflare_ruleset.redirects` with www→app / staging→
# app-staging redirects, but it was dropped (2026-06): creating a dynamic-
# redirect ruleset needs a Cloudflare token scope (Zone → Dynamic Redirect →
# Edit) that the deploy token doesn't carry, and the redirects are low-value —
# apex and www both simply front the marketing site, and staging keeps serving
# the staging SPA. (The apex `/blocked` router-compat shim was likewise dropped:
# existing routers were re-pointed to app.wifihaven.net; see openwrt/install.sh.)

# api.wifihaven.net follows var.api_prod_origin (#3024). "render" keeps the
# original DNS-only CNAME to Render (#613). "tunnel" points it at the
# wifihaven-home Cloudflare Tunnel (tunnel.tf), which must be proxied: the
# cfargotunnel.com target only answers through Cloudflare's edge. Flipping it
# is the DNS step of the #3024 cutover — an in-place update of this record.
resource "cloudflare_record" "api_prod" {
  zone_id = var.zone_id
  name    = "api"
  type    = "CNAME"
  content = var.api_prod_origin == "tunnel" ? cloudflare_zero_trust_tunnel_cloudflared.home.cname : var.api_prod_cname_target
  proxied = var.api_prod_origin == "tunnel"
  ttl     = 1 # auto
  comment = var.api_prod_origin == "tunnel" ? "Cloudflare Tunnel wifihaven-home — prod API (#3024)" : "Render wifihaven-api-prod (#613)"
}

resource "cloudflare_record" "api_staging" {
  zone_id = var.zone_id
  name    = "api-staging"
  type    = "CNAME"
  content = var.api_staging_cname_target
  proxied = false
  ttl     = 1
  comment = "Render wifihaven-api-staging (#613)"
}

# ── e2e CNAME chain — controllable test fixture for #1351 ──────────────────
#
# A three-hop chain used by scripts/e2e/scenarios_fake/test_cname_direct_requery.py
# to prove the dns-tail ea_/eb_ populator handles directly-queried CNAME targets
# (#1346/#1349) end-to-end on a real router VM.
#
# Records are DNS-only (proxied=false) so the chain resolves as authored and
# the leaf A record is never hidden behind Cloudflare's edge. The leaf IP
# defaults to 192.0.2.10 (var.e2e_edge_ip) — RFC 5737 TEST-NET-1, reserved-for-
# documentation and GUARANTEED never globally routed or reassigned (#1360). The
# previous value 93.184.216.34 (legacy IANA example.com) was decommissioned
# ~2025 and its HTTP/80 went dead, silently red-gating router releases. The
# leaf is intentionally unroutable: the block-path e2e tests (G1 eb_, G4 bl_)
# DNAT port 80 at prerouting before the dest is routed, so reachability is
# irrelevant to them; the allow-path tests (G2/G3) xfail when the leaf is
# unreachable rather than depending on a live third-party origin (see
# scripts/e2e/scenarios_fake/test_cname_direct_requery.py).
#
# These records are applied by the CI pipeline (master-cloudflare.yml) on merge
# to main — no manual `terraform apply` is needed going forward (#1357/#1358).
# The ci.yml cloudflare-terraform job still validates fmt + validate on every PR
# but does NOT apply.

resource "cloudflare_record" "e2e_brand" {
  zone_id = var.zone_id
  name    = "e2e-brand"
  type    = "CNAME"
  content = "e2e-mid.wifihaven.net"
  proxied = false
  ttl     = 300
  comment = "e2e test fixture: branded host for direct-requery CNAME test (#1351)"
}

resource "cloudflare_record" "e2e_mid" {
  zone_id = var.zone_id
  name    = "e2e-mid"
  type    = "CNAME"
  content = "e2e-edge.wifihaven.net"
  proxied = false
  ttl     = 300
  comment = "e2e test fixture: mid-hop for direct-requery CNAME test (#1351)"
}

resource "cloudflare_record" "e2e_edge" {
  zone_id = var.zone_id
  name    = "e2e-edge"
  type    = "A"
  content = var.e2e_edge_ip
  proxied = false
  ttl     = 300
  comment = "e2e test fixture: leaf A record for direct-requery CNAME test (#1351)"
}

# AAAA sibling for the v6 hostname-attribution Gate 2 scenario (#1677,
# CD-tier follow-up to PR #1673 / #1668). Pairing the AAAA with the
# existing A above produces the realistic dual-stack shape of a production
# host: one name returning both families. The address default is RFC 3849
# documentation space (2001:db8::/32) — GUARANTEED never globally routed,
# same safety guarantee as the v4 leaf's RFC 5737 TEST-NET-1. The
# attribution scenario needs only the LAN-side conntrack NEW event on the
# v6 SYN; the WAN-side drop is irrelevant (qemu SLIRP is v4-only).
resource "cloudflare_record" "e2e_edge_aaaa" {
  zone_id = var.zone_id
  name    = "e2e-edge"
  type    = "AAAA"
  content = var.e2e_edge_ip6
  proxied = false
  ttl     = 300
  comment = "e2e test fixture: leaf AAAA record for v6 attribution Gate 2 scenario (#1677)"
}
