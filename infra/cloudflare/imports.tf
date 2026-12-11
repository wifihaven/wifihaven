# TODO(#3039): delete after the migration apply.
# One-shot state rebuild after leaving HCP Terraform (Dec 2026). The state now
# lives in R2 (main.tf backend) and started empty, so resources that already
# existed are adopted here instead of created. Import IDs that Cloudflare
# assigns (DNS records, email routing) are looked up at deploy time by
# state-migration/gen-imports.sh into imports.generated.tf. An import block for
# a resource already in state is a no-op, so these are safe to leave until the
# follow-up deletes them with state-migration/ (#delete-deployed-one-shots).


import {
  to = cloudflare_pages_project.prod
  id = "${var.account_id}/wifihaven"
}

import {
  to = cloudflare_pages_project.staging
  id = "${var.account_id}/wifihaven-staging"
}

import {
  to = cloudflare_pages_project.marketing
  id = "${var.account_id}/wifihaven-www"
}

import {
  to = cloudflare_pages_domain.apex
  id = "${var.account_id}/wifihaven-www/wifihaven.net"
}

import {
  to = cloudflare_pages_domain.www
  id = "${var.account_id}/wifihaven-www/www.wifihaven.net"
}

import {
  to = cloudflare_pages_domain.staging
  id = "${var.account_id}/wifihaven-staging/staging.wifihaven.net"
}

import {
  to = cloudflare_pages_domain.app
  id = "${var.account_id}/wifihaven/app.wifihaven.net"
}

import {
  to = cloudflare_pages_domain.app_staging
  id = "${var.account_id}/wifihaven-staging/app-staging.wifihaven.net"
}
