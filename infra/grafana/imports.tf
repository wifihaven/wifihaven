# TODO(#3039): delete after the migration apply.
# One-shot state rebuild after leaving HCP Terraform (Dec 2026). The state now
# lives in R2 (main.tf backend) and started empty, so resources that already
# existed are adopted here instead of created. An import block for a resource
# already in state is a no-op; delete this file in the follow-up once the
# migration apply has run (#delete-deployed-one-shots).
#
# Not imported, on purpose:
#   - grafana_synthetic_monitoring_check.prod_api_health was never applied
#     (every apply since #3033 failed at init), so it is created.

# The alerts folder has a Grafana-generated uid; find it by its title.
data "grafana_folder" "alerts_existing" {
  title = "WifiHaven Alerts"
}

import {
  to = grafana_folder.alerts
  id = data.grafana_folder.alerts_existing.uid
}

import {
  for_each = local.dashfiles
  to       = grafana_dashboard.wifihaven[each.key]
  id       = jsondecode(file(each.value)).uid
}

import {
  to = grafana_contact_point.critical
  id = "wifihaven-critical"
}

import {
  to = grafana_contact_point.warning
  id = "wifihaven-warning"
}

import {
  to = grafana_contact_point.staging
  id = "wifihaven-staging"
}

# The notification policy is a singleton; any id selects it.
import {
  to = grafana_notification_policy.wifihaven
  id = "policy"
}

import {
  to = grafana_rule_group.critical
  id = "${data.grafana_folder.alerts_existing.uid}:wifihaven-critical"
}

import {
  to = grafana_rule_group.warning
  id = "${data.grafana_folder.alerts_existing.uid}:wifihaven-warning"
}
