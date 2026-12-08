# Cloudflare Tunnel for the prod API on the operator's home server (#3024).
#
# Prod moves off Render onto the operator's server. Nothing on the home network
# accepts inbound connections: cloudflared on the server dials out to
# Cloudflare and carries
#
#   api.wifihaven.net       → the prod API (once api_prod_origin = "tunnel")
#   api-home.wifihaven.net  → the same API, a test hostname for cutover step 2/3
#                             (stand up + soak the home stack before DNS moves)
#   ssh.wifihaven.net       → sshd on the server, behind a Cloudflare Access app
#                             that admits only var.ssh_access_emails
#
# The tunnel is *remotely managed*: the ingress rules below live in Cloudflare
# (config_src = "cloudflare"), so the server only needs the tunnel token and
# never a local config.yml. Changing a route is a PR to this file.
#
# cloudflared runs on the HOST (systemd, `cloudflared service install <token>`),
# not in the prod compose stack: the SSH route is the way in when the stack or
# Docker is broken, so it must not depend on either. Hence `localhost` origins.
# See deploy/operator-prod/README.md for the server side.
#
# Secrets: the tunnel secret is generated here and the connector token is a
# sensitive output, so both live in the HCP Terraform state (which until now
# held no secrets — see main.tf). Read the token with
#   terraform output -raw home_tunnel_token
# and put it on the server only; never commit it.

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
  api_origin = "http://localhost:${var.api_origin_port}"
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

    # Remote SSH. Clients connect with
    #   ProxyCommand cloudflared access ssh --hostname %h
    # and must pass the Access app below first. sshd stays key-only.
    ingress_rule {
      hostname = "ssh.wifihaven.net"
      service  = "ssh://localhost:22"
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
  content = cloudflare_zero_trust_tunnel_cloudflared.home.cname
  proxied = true
  ttl     = 1
  comment = "Cloudflare Tunnel wifihaven-home — SSH behind Access (#3024)"
}

# ── Client IP for the API's rate limits ─────────────────────────────────────
# clientIp() in api/src/routes/Routes.scala keys every per-IP rate limit (login,
# password reset, beta and access requests, /blocked) on X-Real-IP first. That
# is safe behind the documented nginx, which overwrites it, but Cloudflare and
# cloudflared pass a caller-supplied X-Real-IP straight through, so behind the
# tunnel anyone could pick a fresh "IP" per request and never hit a limit.
# Overwrite it at the edge with the real visitor IP for the tunnel's API
# hostnames. (No effect on api.wifihaven.net while it is DNS-only to Render:
# unproxied traffic never runs zone rules.)
#
# This is the zone's single entrypoint ruleset for the
# http_request_late_transform phase. If one was ever created in the dash, import
# it first (`terraform import cloudflare_ruleset.api_client_ip zone/<zone_id>/<ruleset_id>`)
# rather than letting the apply fail on a duplicate. The CI token needs
# `Zone / Transform Rules / Edit`.
resource "cloudflare_ruleset" "api_client_ip" {
  zone_id     = var.zone_id
  name        = "Request header transforms"
  description = "Set X-Real-IP from the visitor IP for the tunnelled API (#3024)"
  kind        = "zone"
  phase       = "http_request_late_transform"

  rules {
    description = "API via tunnel: X-Real-IP = visitor IP (#3024)"
    expression  = "(http.host in {\"api.wifihaven.net\" \"api-home.wifihaven.net\"})"
    action      = "rewrite"
    enabled     = true

    action_parameters {
      headers {
        name       = "X-Real-IP"
        operation  = "set"
        expression = "ip.src"
      }
    }
  }
}

# ── Access: only the operator reaches SSH ───────────────────────────────────
# Without this app, anyone could open a TCP stream to sshd through the tunnel.
# With it, cloudflared on the client must first complete an Access login as one
# of var.ssh_access_emails (one-time PIN to that inbox unless another identity
# provider is configured in Zero Trust).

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
  domain           = "ssh.wifihaven.net"
  type             = "self_hosted"
  session_duration = "24h"
  policies         = [cloudflare_zero_trust_access_policy.ssh_operator.id]

  # cloudflared opens a browser for the login; there's no app-launcher tile to
  # show.
  app_launcher_visible = false
}

output "home_tunnel_id" {
  description = "ID of the wifihaven-home Cloudflare Tunnel (#3024)."
  value       = cloudflare_zero_trust_tunnel_cloudflared.home.id
}

output "home_tunnel_token" {
  description = "Connector token for cloudflared on the operator's server: `cloudflared service install <token>`. Secret; never commit (#3024)."
  value       = cloudflare_zero_trust_tunnel_cloudflared.home.tunnel_token
  sensitive   = true
}
