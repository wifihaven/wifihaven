account_id = "10e3d73601893b2f3f180b44bc889c75"
zone_id    = "877ec046a21d56fddb4bb2ae2739452d"

api_prod_cname_target    = "wifihaven-api-prod.onrender.com"
api_staging_cname_target = "wifihaven-api-staging.onrender.com"

# #3024: prod API on the operator's home server via Cloudflare Tunnel.
# Stays "render" until the cutover window; see deploy/operator-prod/README.md.
api_prod_origin = "render"
api_origin_port = 8081
# ssh_access_emails is deliberately NOT here: it is personal data in a public
# repo. CI passes it from the SSH_ACCESS_EMAILS secret as
# TF_VAR_ssh_access_emails (master-cloudflare.yml); see README.md.
