# Cloudflare Tunnels on the operator's home server (#3024).
#
# Prod moves off Render onto the operator's server. Nothing on the home network
# accepts inbound connections: cloudflared on the server dials out to
# Cloudflare. There are two tunnels, each with its own connector:
#
#   wifihaven-home (API) — cloudflared runs IN the prod compose stack
#     (deploy/docker-compose.operator-prod.yml) and reaches the API over the
#     compose network:
#       api.wifihaven.net       → the prod API (once api_prod_origin = "tunnel")
#       api-home.wifihaven.net  → the same API, a test hostname for cutover
#                                 step 2/3 (soak the home stack before DNS moves)
#     It lives and dies with the stack, ships through the stack's own
#     update path, and needs no host port for the API.
#
#   home-ssh (SSH) — cloudflared runs on the HOST (systemd, `cloudflared
#     service install <token>`), not in Docker: it is the way in when the
#     stack or Docker is broken, so it must not depend on either:
#       ssh.wifihaven.net       → sshd on the server, behind a Cloudflare Access
#       ssh.brenn.app           → app that admits only var.ssh_access_emails
#                                 (both hostnames, one app)
#
# Both tunnels are *remotely managed*: the ingress rules below live in
# Cloudflare (config_src = "cloudflare"), so each connector only needs its
# token and never a local config.yml. Changing a route is a PR to this file.
# See deploy/operator-prod/README.md for the server side.
#
# Secrets: the tunnel secrets are generated here and the connector tokens are
# sensitive outputs, so they live in the Terraform state in R2. Read them with
#   terraform output -raw home_tunnel_token       # API, for the stack's .env
#   terraform output -raw home_ssh_tunnel_token   # SSH, for the host service
# (or from Zero Trust → Networks → Tunnels in the dash) and put them on the
# server only; never commit them.

resource "random_id" "home_tunnel_secret" {
  byte_length = 32
}

resource "cloudflare_zero_trust_tunnel_cloudflared" "home" {
  account_id = var.account_id
  name       = "wifihaven-home"
  secret     = random_id.home_tunnel_secret.b64_std
  config_src = "cloudflare"
}

locals {
  # The API as seen from cloudflared inside the compose stack: the api
  # service's container port (WIFIHAVEN_HTTP_PORT in docker-compose.prod.yml).
  api_origin = "http://api:8080"

  # Every hostname that reaches sshd. Single source for the ingress rules and
  # the Access app's destinations, so a hostname can never be routed to sshd
  # without Access in front of it.
  ssh_hostnames = ["ssh.wifihaven.net", "ssh.${data.cloudflare_zone.brenn.name}"]
}

# brenn.app, the operator's family domain, lives in the same Cloudflare
# account. Looked up by name so no second zone id is hand-copied; the CI
# token needs Zone Read + DNS Edit on this zone too (README.md).
data "cloudflare_zone" "brenn" {
  account_id = var.account_id
  name       = "brenn.app"
}

resource "cloudflare_zero_trust_tunnel_cloudflared_config" "home" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.home.id

  config {
    # Prod API. Routed in the tunnel from day one; it only receives traffic
    # once the api record below points at the tunnel (api_prod_origin).
    ingress_rule {
      hostname = "api.wifihaven.net"
      service  = local.api_origin
    }

    # Test hostname for the home stack before cutover (#3024 cutover step 2).
    ingress_rule {
      hostname = "api-home.wifihaven.net"
      service  = local.api_origin
    }

    # Required catch-all: anything else that reaches the tunnel gets a 404.
    ingress_rule {
      service = "http_status:404"
    }
  }
}

resource "random_id" "home_ssh_tunnel_secret" {
  byte_length = 32
}

resource "cloudflare_zero_trust_tunnel_cloudflared" "home_ssh" {
  account_id = var.account_id
  name       = "home-ssh"
  secret     = random_id.home_ssh_tunnel_secret.b64_std
  config_src = "cloudflare"
}

resource "cloudflare_zero_trust_tunnel_cloudflared_config" "home_ssh" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.home_ssh.id

  # The SSH ingress must never go live before Access covers it.
  depends_on = [cloudflare_zero_trust_access_application.ssh]

  config {
    # Remote SSH. Clients connect with
    #   ProxyCommand cloudflared access ssh --hostname %h
    # and must pass the Access app below first. sshd stays key-only.
    dynamic "ingress_rule" {
      for_each = local.ssh_hostnames
      content {
        hostname = ingress_rule.value
        service  = "ssh://localhost:22"
      }
    }

    # Required catch-all: anything else that reaches the tunnel gets a 404.
    ingress_rule {
      service = "http_status:404"
    }
  }
}

# ── DNS ─────────────────────────────────────────────────────────────────────
# Tunnel hostnames must be proxied (orange cloud): <tunnel-id>.cfargotunnel.com
# only answers via Cloudflare's edge. api.wifihaven.net itself is in main.tf
# (cloudflare_record.api_prod) and follows var.api_prod_origin.

resource "cloudflare_record" "api_home" {
  zone_id = var.zone_id
  name    = "api-home"
  type    = "CNAME"
  content = cloudflare_zero_trust_tunnel_cloudflared.home.cname
  proxied = true
  ttl     = 1
  comment = "Cloudflare Tunnel wifihaven-home — prod API test hostname (#3024)"
}

resource "cloudflare_record" "ssh" {
  zone_id = var.zone_id
  name    = "ssh"
  type    = "CNAME"
  content = cloudflare_zero_trust_tunnel_cloudflared.home_ssh.cname
  proxied = true
  ttl     = 1
  comment = "Cloudflare Tunnel home-ssh — SSH behind Access (#3024)"
}

resource "cloudflare_record" "ssh_brenn" {
  zone_id = data.cloudflare_zone.brenn.id
  name    = "ssh"
  type    = "CNAME"
  content = cloudflare_zero_trust_tunnel_cloudflared.home_ssh.cname
  proxied = true
  ttl     = 1
  comment = "Cloudflare Tunnel home-ssh — SSH behind Access (#3024)"

  # Publish the hostname only once Access covers it.
  depends_on = [cloudflare_zero_trust_access_application.ssh]
}

# ── Access: only the operator reaches SSH ───────────────────────────────────
# Without this app, anyone could open a TCP stream to sshd through the tunnel.
# With it, cloudflared on the client must first complete an Access login as one
# of var.ssh_access_emails.
#
# Login methods are NOT managed here. They are account-wide in Zero Trust and
# shared with the operator's other Access apps (kdef, lutron-control), and
# the Google login is created once, outside this repo. The app below sets no
# allowed_idps, so it offers every login method on the account (one-time PIN,
# Google once it exists). The policy decides who gets in, whichever method
# proves the address. Keep the one-time PIN enabled in the dash: it is the
# break-glass login for an allowed address that has no Google account.

resource "cloudflare_zero_trust_access_policy" "ssh_operator" {
  account_id = var.account_id
  name       = "wifihaven SSH — operator only (#3024)"
  decision   = "allow"

  include {
    email = var.ssh_access_emails
  }
}

resource "cloudflare_zero_trust_access_application" "ssh" {
  account_id       = var.account_id
  name             = "wifihaven SSH (#3024)"
  type             = "self_hosted"
  session_duration = "24h"
  policies         = [cloudflare_zero_trust_access_policy.ssh_operator.id]

  dynamic "destinations" {
    for_each = local.ssh_hostnames
    content {
      type = "public"
      uri  = destinations.value
    }
  }

  # cloudflared opens a browser for the login; there's no app-launcher tile to
  # show.
  app_launcher_visible = false
}

output "home_tunnel_id" {
  description = "ID of the wifihaven-home Cloudflare Tunnel (#3024)."
  value       = cloudflare_zero_trust_tunnel_cloudflared.home.id
}

output "home_tunnel_token" {
  description = "Connector token for the API tunnel: CLOUDFLARE_TUNNEL_TOKEN in the prod stack's .env (deploy/operator-prod/env.example). Secret; never commit (#3024)."
  value       = cloudflare_zero_trust_tunnel_cloudflared.home.tunnel_token
  sensitive   = true
}

output "home_ssh_tunnel_id" {
  description = "ID of the home-ssh Cloudflare Tunnel (#3024)."
  value       = cloudflare_zero_trust_tunnel_cloudflared.home_ssh.id
}

output "home_ssh_tunnel_token" {
  description = "Connector token for the SSH tunnel on the host: `sudo cloudflared service install <token>`. Secret; never commit (#3024)."
  value       = cloudflare_zero_trust_tunnel_cloudflared.home_ssh.tunnel_token
  sensitive   = true
}

