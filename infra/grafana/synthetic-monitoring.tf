# External uptime check on prod /api/health (#3024).
#
# Once prod runs on the operator's home server, Alloy on that same box ships
# prod's metrics. If the box, its uplink or the tunnel goes down, Alloy goes
# down with it, so the metrics-based C5 ("API down / metrics silent") can't tell
# a dead API from a dead scraper. This check runs from Grafana Cloud's own
# public probes, outside the box, and feeds the C8 rule in
# alerting-rules-critical.tf.
#
# Synthetic Monitoring needs its own API access (provider sm_url /
# sm_access_token, from the GRAFANA_SM_URL / GRAFANA_SM_ACCESS_TOKEN secrets in
# master-grafana.yml). Execution budget: 3 probes every 2 minutes is ~65k
# executions a month.

data "grafana_synthetic_monitoring_probes" "public" {}

resource "grafana_synthetic_monitoring_check" "prod_api_health" {
  job       = "wifihaven-prod-api-health"
  target    = "https://api.wifihaven.net/api/health"
  enabled   = true
  frequency = 120000 # ms
  timeout   = 10000  # ms
  probes    = [for n in var.sm_probe_names : data.grafana_synthetic_monitoring_probes.public.probes[n]]

  labels = {
    env = "prod"
  }

  settings {
    http {
      method             = "GET"
      valid_status_codes = [200]
      fail_if_not_ssl    = true
      # Healthy only when the API also reaches Postgres (the same signal CD's
      # old health poll used).
      fail_if_body_not_matches_regexp = ["\"db\"\\s*:\\s*\"ok\""]
    }
  }

  lifecycle {
    precondition {
      condition     = alltrue([for n in var.sm_probe_names : contains(keys(data.grafana_synthetic_monitoring_probes.public.probes), n)])
      error_message = "sm_probe_names must be public probe names from this stack: ${join(", ", sort(keys(data.grafana_synthetic_monitoring_probes.public.probes)))}"
    }
  }
}
