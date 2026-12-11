# Grafana Terraform — wifihaven

Declarative deploy of the in-repo Grafana dashboards to Grafana Cloud
(#1270, follow-up to #1209). The repo is the source of truth, `terraform
apply` reconciles a Grafana Cloud stack to match.

Manages:

- One `grafana_dashboard` per JSON under
  [`deploy/grafana/dashboards/`](../../deploy/grafana/dashboards/) —
  `api-health` and `rollup-health`. Each is sourced via
  `config_json = file(".../deploy/grafana/dashboards/<name>.json")`, so the
  committed JSON is canonical and there is no second copy to drift.

  These two cover **only the metrics actually emitted today** (#1242/#1243):
  the `zio.metrics.jvm.DefaultJvmMetrics` JVM/process series, the
  `wifihaven_db_pool_*` HikariCP gauges, and the `wifihaven_rollup_*` series.
  The remaining design-doc §5 dashboards are deferred until their metrics
  are instrumented — each ships in its own follow-up PR alongside the
  emitting code, so no dashboard is deployed against a series that does not
  exist:
  - router-fleet → [#1279](https://github.com/wifihaven/wifihaven/issues/1279)
    (blocked on [#1206](https://github.com/wifihaven/wifihaven/issues/1206) /
    [#1205](https://github.com/wifihaven/wifihaven/issues/1205))
  - dnsmasq-enforcement → [#1280](https://github.com/wifihaven/wifihaven/issues/1280)
    (blocked on [#1206](https://github.com/wifihaven/wifihaven/issues/1206) /
    [#705](https://github.com/wifihaven/wifihaven/issues/705))
  - data-quality-ingest → [#1281](https://github.com/wifihaven/wifihaven/issues/1281)
    (blocked on [#864](https://github.com/wifihaven/wifihaven/issues/864) /
    [#1204](https://github.com/wifihaven/wifihaven/issues/1204))
  - api-health HTTP request-rate/latency panels → folded back in with
    [#1204](https://github.com/wifihaven/wifihaven/issues/1204) (tracked in [#1281](https://github.com/wifihaven/wifihaven/issues/1281))

## In the CD pipeline

This config is applied to **one Grafana Cloud stack that serves every
environment**. It has its own deployment pipeline,
[`master-grafana.yml`](../../.github/workflows/master-grafana.yml) (the
`deploy-grafana` job), with a tight `paths:` scope — it fires **only** when a
dashboard JSON or its Terraform changes (`deploy/grafana/**`,
`infra/grafana/**`). It is deliberately *not* part of the API/SPA pipeline:
a dashboard change is independent of the API release cadence, so it neither
re-runs on every API/web push nor sits behind the `approve-production` gate.
A push to `main` that touches those paths applies straight through (the
change already passed PR review + the `grafana-terraform` lint job).

There is no staging/prod split because the dashboards are
environment-agnostic: each selects its data via the templated
`${datasource}` variable at view time, so the same JSON renders against
whichever Prometheus the viewer points it at. The target stack is selected
purely by the `grafana_url` / `grafana_auth` variables.

### State backend — remote (Cloudflare R2)

State lives in the R2 bucket `wifihaven-tfstate` under the key
`grafana/terraform.tfstate`, via the S3 backend in `main.tf`, with
`use_lockfile = true` for locking (Terraform ≥ 1.10). It is the same bucket and
the same `TF_STATE_R2_*` token as `infra/cloudflare`; see
[its README](../cloudflare/README.md#state-backend--remote-cloudflare-r2) for
the bucket setup. Remote state is required (#1406): the **alerting** resources
(contact points, the singleton notification policy, rule groups) are stateful,
so a create against empty state either 409s or duplicates. The state holds
resource IDs but no secrets.

Until Dec 2026 the state was on HCP Terraform. HCP had a security incident and
then stayed unreachable, so the state was rebuilt in R2: `imports.tf` adopts
every live resource on the first apply (the folder via a lookup by title, the
dashboards by uid, contact points by name, rule groups by `folderUID:name`).
Delete `imports.tf` once that apply has run (#delete-deployed-one-shots).

We still deliberately do **not** manage a `grafana_folder` resource here — to
organize the dashboards, pre-create a folder once per stack and pass its uid
via the optional `folder_uid` variable; when unset the dashboards land in the
stack's General folder.

> **Drift caveat**: a local `terraform init -backend=false` or a missing R2
> credential leaves you on **local**, empty state, and a plan then proposes
> recreating live resources. After `terraform init`, confirm you are on the
> remote backend with `terraform state pull` before any `apply`.

**Not managed here**: the Grafana Cloud stack itself (created once in the
dashboard), the Prometheus datasource (dashboards use a
templated `${datasource}` variable resolved at view time, so the same JSON
loads in both Grafana Cloud and a self-hosted provisioned Grafana, #1207),
and the GitHub Actions secrets.

## Alerting

The alerting half of the design (`docs/design/alerting.md`) is managed here
too:

- **Contact points + notification policy** ([`alerting.tf`](alerting.tf), #1403)
  — three email contact points and the singleton severity/env routing tree.
- **A managed alerts folder** ([`alerting-rules.tf`](alerting-rules.tf)) that
  the rule groups live in. Unlike the dashboards, a Grafana managed alert rule
  group needs a concrete, non-empty folder, so this one is managed in-repo
  (idempotent now that the remote backend owns its state).
- **Warning rule group** ([`alerting-rules-warning.tf`](alerting-rules-warning.tf),
  #1405, #2553, #2646) — W1–W5, W9, W10, W14–W19 (§7.2). W5 ships **disabled** (`is_paused`)
  because its series is router-pushed and not yet trustworthy in prod (§8,
  #1382). W6–W8 and W11–W13 (the support/press responder alerts) were removed
  in #2954 with the responders; their numbers are not reused.
- **Critical rule group** ([`alerting-rules-critical.tf`](alerting-rules-critical.tf),
  #1404) — C1–C7 (§7.1).

Unlike the dashboards, the alert rules reference a **concrete** Prometheus
datasource UID (managed rules cannot use a templated `${datasource}`). It
comes from the `prometheus_datasource_uid` variable, default `grafanacloud-prom`
(the built-in Grafana Cloud hosted Prometheus); override
`TF_VAR_prometheus_datasource_uid` only for a self-hosted stack. Not a secret.

### Verifying a critical rule actually pages (`docs/design/alerting.md` §10)

The #1368 acceptance bar is a confirmed **page**, not just a graphable series.
The safest critical rule to force end-to-end is **C4** — it self-heals the
moment you stop, and it's the exact #1365 shape:

```sh
# Drive status="malformed" up on STAGING so the success ratio drops below 0.95.
# Repeat for ~15m (the rule's `for`) so it transitions Pending → Firing.
while true; do
  curl -s -o /dev/null -X POST https://staging.wifihaven.net/api/router/metrics \
    -H 'Authorization: Bearer <router-token>' \
    -H 'Content-Type: application/json' --data '{"deliberately":"malformed"}'
  sleep 5
done
```

Then confirm, in order: the rule goes **Pending → Firing** after its `for`; the
notification policy routes it (`wifihaven-critical`, or `wifihaven-staging` for
the twin); the **email actually arrives** (a threshold crossing with no email is
a routing bug, not a pass); stop the loop and confirm it returns to **Normal**
with a resolved notification. C1/C2/C3 must be validated on a **prod-shaped
scratch DB**, never by manufacturing a prod saturation event; C5/C6/C7 on
staging by stopping the service / hitting a 500 route / stopping the agent. Use
the per-rule **Preview** and per-contact-point **Test** button during setup, but
the bar is a real forced firing reaching the inbox.

## Prerequisites

1. A Grafana Cloud stack exists (free tier is fine; see design §6.2) — one
   stack serves every environment. Ours is
   [`wifihaven.grafana.net`](https://wifihaven.grafana.net).
2. A **Grafana service-account token** for the stack with dashboard write
   scope: Grafana Cloud → Administration → Service accounts → add token.
3. Terraform ≥ 1.10 installed (`brew install terraform`).
4. The `wifihaven-tfstate` R2 bucket and its token exist (see
   [`infra/cloudflare/README.md`](../cloudflare/README.md#one-time-state-backend-setup-operator-gated)).

## CI / auto-deploy (the normal path)

Deploys run from the `master-grafana.yml` pipeline on push to `main` (see
[In the CD pipeline](#in-the-cd-pipeline) above). Its `paths:` filter is
scoped to `deploy/grafana/**` and `infra/grafana/**`, so a dashboard or
Terraform change triggers the pipeline — and nothing else does.
Authentication comes from seven GitHub Actions secrets set out-of-band (never
committed):

```sh
gh secret set GRAFANA_URL            -R wifihaven/wifihaven --body 'https://wifihaven.grafana.net'
gh secret set GRAFANA_AUTH           -R wifihaven/wifihaven --body '<service-account token>'
gh secret set TF_STATE_R2_ACCESS_KEY_ID     -R wifihaven/wifihaven --body '<R2 token access key id>'
gh secret set TF_STATE_R2_SECRET_ACCESS_KEY -R wifihaven/wifihaven --body '<R2 token secret>'
gh secret set GRAFANA_OPERATOR_EMAIL -R wifihaven/wifihaven --body '<operator email>'
gh secret set GRAFANA_SM_URL         -R wifihaven/wifihaven --body '<Synthetic Monitoring API URL>'
gh secret set GRAFANA_SM_ACCESS_TOKEN -R wifihaven/wifihaven --body '<Synthetic Monitoring access token>'
```

| Secret | Purpose |
|--------|---------|
| `GRAFANA_URL` | Base URL of the Grafana Cloud stack. |
| `GRAFANA_AUTH` | Grafana service-account token with dashboard (and alert) write scope. |
| `TF_STATE_R2_ACCESS_KEY_ID` / `TF_STATE_R2_SECRET_ACCESS_KEY` | State backend auth: the R2 token scoped to `wifihaven-tfstate` (shared with `infra/cloudflare`). Once the Grafana secrets are set, missing ones **fail** the deploy. |
| `GRAFANA_OPERATOR_EMAIL` | Address every alert contact point delivers to (#1403). Fed as `TF_VAR_operator_email`; never committed. |
| `GRAFANA_SM_URL` / `GRAFANA_SM_ACCESS_TOKEN` | Synthetic Monitoring API for the external prod `/api/health` check behind alert C8 (#3024, `synthetic-monitoring.tf`). From Grafana Cloud → Testing & synthetics → Synthetics → Config. Once `GRAFANA_URL`, `GRAFANA_AUTH` and `GRAFANA_OPERATOR_EMAIL` are set, missing SM secrets **fail** the deploy rather than skip it. |

Until `GRAFANA_URL`, `GRAFANA_AUTH` and `GRAFANA_OPERATOR_EMAIL` are set, the deploy job is a no-op gate. The PR acceptance bar
is `terraform fmt`/`validate`-clean config plus `actionlint`-clean workflows,
not a live deploy.

`terraform fmt -check` + `terraform validate` for this directory also run in
CI as the `grafana-terraform` lint job (mirrors the `render-blueprint`
precedent).

## Manual apply (one environment)

```sh
cd infra/grafana

# R2 remote state: the wifihaven-tfstate bucket token.
export AWS_ACCESS_KEY_ID=<R2 token access key id>
export AWS_SECRET_ACCESS_KEY=<R2 token secret>

export TF_VAR_grafana_url=https://wifihaven.grafana.net
export TF_VAR_grafana_auth=<service-account token>
export TF_VAR_operator_email=<operator email>   # alert contact-point destination (#1403)
# optional: export TF_VAR_folder_uid=<pre-created folder uid>

terraform init
terraform state pull | head   # confirm remote backend before planning
terraform plan
terraform apply
```

The dashboard secrets can also go in `terraform.tfvars` (gitignored — both
values are secrets); the R2 credentials stay env vars. With migrated state, `apply` is a no-op on an
unchanged repo.

## Subsequent changes

Edit a dashboard in Grafana → export JSON → overwrite the file under
`deploy/grafana/dashboards/` → commit. The push to `main` re-applies via the
CD pipeline. `overwrite = true` on each resource lets the apply replace a
hand-imported dashboard with the repo copy.
