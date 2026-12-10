# Cloudflare Terraform — wifihaven

Declarative config for everything Cloudflare-side (#613):

- Pages projects `wifihaven` (SPA prod), `wifihaven-staging` (SPA staging), and
  `wifihaven-www` (marketing site, #1842) — all Direct Upload.
- Pages custom domains: `app` + apex + `www` (apex/www front `wifihaven-www`),
  `app-staging` + `staging`. There is **no** zone-level redirect ruleset — apex
  and www both serve the marketing site, staging keeps serving the staging SPA,
  and there is no apex `/blocked` shim (dropped 2026-06, see `main.tf`).
- DNS-only CNAMEs: `api.wifihaven.net`, `api-staging.wifihaven.net` → Render.
- SPF TXT record + the `e2e-brand` / `e2e-mid` / `e2e-edge` test-fixture
  CNAME chain (#1351).
- Resend sending records on `send.wifihaven.net` (DKIM/MX/SPF, #578/#2196).
- **Personal forwarding alias** (#2204): forwards `sameer@wifihaven.net` straight
  to the operator's real external inbox `sameerbrenn@gmail.com` — a plain
  Cloudflare Email Routing forward. Managed
  as one `cloudflare_email_routing_address` (the external destination) + one
  `cloudflare_email_routing_rule` (`to` → forward). **Enabling Email Routing on
  the zone is an operator/dashboard step, not Terraform**: a scoped API token
  cannot perform the zone "enable" onboarding action (`Authentication error
  (10000)`, verified on #2243), and enabling in the dash also provisions the apex
  `route1/2/3.mx.cloudflare.net` MX, which are likewise not authored here. The CI
  token needs `Account → Email Routing Addresses → Edit` and `Zone → Email
  Routing Rules → Edit`. Operator step: click the one-time Cloudflare
  destination-verification link emailed to `sameerbrenn@gmail.com` (Terraform
  cannot complete it). support@ and press@ were routed to Plain and the press
  Email Worker until #2959 removed them; they no longer receive mail.

- **Home-server prod tunnel** (#3024, `tunnel.tf`): the remotely managed
  Cloudflare Tunnel `wifihaven-home`, its ingress (`api`, `api-home` →
  `http://localhost:<api_origin_port>`, `ssh.wifihaven.net` and `ssh.brenn.app` → `ssh://localhost:22`), the
  proxied `api-home` / `ssh` CNAMEs (the `ssh` one in both zones), and one
  Cloudflare Access app covering both SSH hostnames that admits only
  `ssh_access_emails`. That list is not in git: CI reads it from the
  `SSH_ACCESS_EMAILS` repo secret (comma-separated emails) and the apply fails
  if it is missing. For a local plan, export
  `TF_VAR_ssh_access_emails='["you@example.com"]'`.
  The login page offers the one-time PIN and Google. The Google OAuth client
  (Google Cloud console → APIs & Services → Credentials → OAuth client ID,
  type Web application, authorized redirect URI
  `https://<team-name>.cloudflareaccess.com/cdn-cgi/access/callback`) is
  passed from the `GOOGLE_OAUTH_CLIENT_ID` and `GOOGLE_OAUTH_CLIENT_SECRET`
  repo secrets; the apply fails if either is missing. `api.wifihaven.net`
  follows `api_prod_origin`: `"render"` (today) or `"tunnel"` (the cutover flip).
  The tunnel secret is generated here, so the HCP state now holds a secret;
  `terraform output -raw home_tunnel_token` gives the connector token for the
  server. Server side: [`deploy/operator-prod/README.md`](../../deploy/operator-prod/README.md).
  The CI token additionally needs `Account / Cloudflare Tunnel / Edit` and
  `Account / Access: Apps and Policies / Edit`, and Zero Trust must be set up
  on the account once (team name + the free plan) in the dash. Because
  `ssh.brenn.app` lives in the `brenn.app` zone (looked up by name), the
  token's zone resources must include `brenn.app` with `Zone / Zone / Read`
  and `Zone / DNS / Edit`, not just `wifihaven.net`.

- **Prod backup bucket** (#3024, `backups.tf`): R2 bucket
  `wifihaven-prod-backups` for the home server's nightly dumps
  (`deploy/operator-prod/backup.sh`). The upload token is created by hand in
  the dash, scoped to that bucket. The CI token needs
  `Account / Workers R2 Storage / Edit`.

**Not managed here**: the zones themselves (`wifihaven.net`, and `brenn.app`,
which only gets the `ssh` record here) (added once via the dash; NS flip at the
registrar is a one-shot manual step), and the GitHub repo secrets.

## State backend — remote (HCP Terraform)

State lives on **HCP Terraform** (Terraform Cloud, free tier) via the `cloud {}`
block in `main.tf`, not a local file. This is what makes the CI apply pipeline
viable: native state locking serializes applies, and a fresh CI checkout reads
the canonical state instead of an empty local one — so it never tries to
recreate the ~10 already-live resources (#1357 — closes the old `#613-followup`
local-state TODO).

- **Org / workspace**: from the `TF_CLOUD_ORGANIZATION` and `TF_WORKSPACE` env
  vars (the workflow sets them to `wifihaven` / `cloudflare`; local operators
  export the same). The `cloud {}` block is intentionally empty so it stays
  account- and creds-agnostic.
- **Auth**: the `TF_TOKEN_app_terraform_io` env var (an HCP user/team API
  token). In CI it is the `TF_API_TOKEN` repo secret.
- **Execution mode**: the workspace runs in **Local** mode — HCP only stores
  state + provides locking; `terraform apply` runs on the GitHub runner (like
  the infra/grafana pipeline), so the Cloudflare token stays a GitHub secret
  and never moves into HCP.

## Applies are CI-driven

A merge to `main` that touches `infra/cloudflare/**` triggers
[`.github/workflows/master-cloudflare.yml`](../../.github/workflows/master-cloudflare.yml),
which runs `terraform init && terraform apply -auto-approve` against the live
zone. **You no longer run `terraform apply` by hand** for routine changes —
edit the HCL, open a PR, and the apply happens on merge.

- The PR-time gate is the `cloudflare-terraform` job in `ci.yml` (fmt +
  `validate -backend=false`). It needs no creds and does not apply.
- The pipeline no-ops (skips with a notice) until `TF_API_TOKEN` and a
  DNS-scoped Cloudflare token are set — see below.

## Prerequisites

1. Zone `wifihaven.net` active on Cloudflare (NS flipped, "Active" in the dash).
2. Render services exist with CNAME targets in **Settings → Custom Domains**.
3. Cloudflare API token scopes:
   - `Account / Cloudflare Pages / Edit`
   - `Zone / DNS / Edit` (scoped to the wifihaven.net zone)
   - `Account / Cloudflare Tunnel / Edit` and
     `Account / Access: Apps and Policies / Edit` (#3024, `tunnel.tf`)
   - `Account / Workers R2 Storage / Edit` (#3024, `backups.tf`)
4. Terraform ≥ 1.6 installed (`brew install terraform`).

## Required secrets / token scope

The CI apply needs two repo secrets:

| Secret | Purpose | Notes |
|--------|---------|-------|
| `TF_API_TOKEN` | HCP Terraform state-backend auth | User/team token from app.terraform.io → Account settings → Tokens. |
| `CLOUDFLARE_DNS_API_TOKEN` (preferred) or `CLOUDFLARE_API_TOKEN` | Cloudflare provider auth | Needs **both** `Account / Cloudflare Pages / Edit` **and** `Zone / DNS / Edit` on wifihaven.net, plus `Account / Cloudflare Tunnel / Edit` and `Account / Access: Apps and Policies / Edit` and `Account / Workers R2 Storage / Edit` (#3024). |

> ⚠️ **Token-scope caveat.** The existing `CLOUDFLARE_API_TOKEN` secret was
> created for the Pages `wrangler` deploys (`master-api-ui.yml`) and may carry
> only `Account / Cloudflare Pages / Edit`. The DNS records here additionally
> need `Zone / DNS / Edit`. **Verify the token's scopes** in the Cloudflare dash
> before the first apply. Either widen the existing token, or mint a new token
> with both scopes and store it as `CLOUDFLARE_DNS_API_TOKEN` (the workflow
> prefers it and falls back to `CLOUDFLARE_API_TOKEN`).

```sh
gh secret set TF_API_TOKEN --repo wifihaven/wifihaven
gh secret set CLOUDFLARE_DNS_API_TOKEN --repo wifihaven/wifihaven
```

## One-time backend setup + state migration (operator-gated)

Do this **once**, locally, with your existing local state present. It moves the
already-live resources into HCP so CI does not try to recreate them. **Run this
before merging anything that would trigger the pipeline.**

1. **Create the HCP org + workspace.** On https://app.terraform.io create an org
   named `wifihaven` (or adjust `TF_CLOUD_ORGANIZATION` in the workflow + below)
   and a workspace named `cloudflare`. Set the workspace **Execution Mode =
   Local** (workspace → Settings → General).

2. **Authenticate + point at the workspace:**

   ```sh
   cd infra/cloudflare
   export TF_TOKEN_app_terraform_io=<HCP user/team token>   # or run: terraform login
   export TF_CLOUD_ORGANIZATION=wifihaven
   export TF_WORKSPACE=cloudflare
   export CLOUDFLARE_API_TOKEN=<token with Pages + Zone:DNS Edit>
   ```

3. **Migrate the existing local state into HCP:**

   ```sh
   terraform init -migrate-state
   # Terraform detects the backend change (local → cloud) and offers to copy the
   # existing terraform.tfstate into the new HCP workspace. Answer "yes".
   ```

4. **Verify nothing will be recreated.** A clean plan must report **No
   changes** — that proves all live resources are tracked:

   ```sh
   terraform plan
   # Expect: "No changes. Your infrastructure matches the configuration."
   ```

   `terraform state list` should show at least these resources (the original
   #1357 migration snapshot; the live set has since grown — the `app` /
   `app-staging` domains + `spa_app*` records (#1832), the `e2e_edge` AAAA
   (#1677), and the `marketing` project (#1842)):

   ```
   cloudflare_pages_project.prod
   cloudflare_pages_project.staging
   cloudflare_pages_domain.apex
   cloudflare_pages_domain.www
   cloudflare_pages_domain.staging
   cloudflare_record.spf
   cloudflare_record.spa_apex
   cloudflare_record.spa_www
   cloudflare_record.spa_staging
   cloudflare_record.api_prod
   cloudflare_record.api_staging
   cloudflare_record.e2e_brand
   cloudflare_record.e2e_mid
   cloudflare_record.e2e_edge
   ```

   **If the local state was lost** (plan wants to *create* resources that
   already exist), do NOT apply — `terraform import` each one, then re-run
   `terraform plan` until it is clean:

   ```sh
   terraform import cloudflare_pages_project.prod    wifihaven/wifihaven
   terraform import cloudflare_pages_project.staging wifihaven/wifihaven-staging
   terraform import cloudflare_pages_domain.apex     wifihaven/wifihaven/wifihaven.net
   terraform import cloudflare_pages_domain.www      wifihaven/wifihaven/www.wifihaven.net
   terraform import cloudflare_pages_domain.staging  wifihaven/wifihaven-staging/staging.wifihaven.net
   terraform import cloudflare_record.spf           <zone_id>/<record_id>
   terraform import cloudflare_record.spa_apex      <zone_id>/<record_id>
   terraform import cloudflare_record.spa_www       <zone_id>/<record_id>
   terraform import cloudflare_record.spa_staging   <zone_id>/<record_id>
   terraform import cloudflare_record.api_prod      <zone_id>/<record_id>
   terraform import cloudflare_record.api_staging   <zone_id>/<record_id>
   terraform import cloudflare_record.e2e_brand     <zone_id>/<record_id>
   terraform import cloudflare_record.e2e_mid       <zone_id>/<record_id>
   terraform import cloudflare_record.e2e_edge      <zone_id>/<record_id>
   ```

   (DNS record IDs: Cloudflare dash → DNS → each record, or the API
   `GET /zones/<zone_id>/dns_records`. Pages import IDs use `<account>/<project>`
   and `<account>/<project>/<domain>`. `zone_id` is in `terraform.tfvars`.)

5. **Set the CI secrets** (`TF_API_TOKEN`, `CLOUDFLARE_DNS_API_TOKEN`) as above.
   From here, merges to `main` apply automatically.

## Subsequent changes

Edit `main.tf` → open a PR (the `cloudflare-terraform` lint job runs) → merge.
`master-cloudflare.yml` applies on merge. To preview locally, with the env vars
from step 2 exported: `terraform plan`.

## Drift

`terraform plan` with no local edits should report "No changes". If it proposes
deletions you didn't intend (e.g. somebody added a record via the dash),
reconcile by adding the resource here, not by applying around it.

## Email Address Obfuscation stays ON (2026-08-16)

Cloudflare's Email Address Obfuscation is a zone default and is **deliberately not disabled**,
so it is not declared in `main.tf`. It was kept on to stop `press@wifihaven.net` being harvested
off the press page. #2959 removed that address and its link, so nothing on the site depends on it
today; leaving the zone default alone costs nothing.
