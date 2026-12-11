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

- **Home-server tunnels** (#3024, `tunnel.tf`): two remotely managed
  Cloudflare Tunnels. `wifihaven-home` carries `api` and `api-home` to
  `http://api:8080`; its connector runs in the prod compose stack. `home-ssh`
  carries `ssh.wifihaven.net` and `ssh.brenn.app` to `ssh://localhost:22`; its
  connector runs on the host, so SSH survives the stack being down. Also the
  proxied `api-home` / `ssh` CNAMEs (the `ssh` one in both zones), and one
  Cloudflare Access app covering both SSH hostnames that admits only
  `ssh_access_emails`. That list is not in git: CI reads it from the
  `SSH_ACCESS_EMAILS` repo secret (comma-separated emails) and the apply fails
  if it is missing. For a local plan, export
  `TF_VAR_ssh_access_emails='["you@example.com"]'`.
  Login methods (one-time PIN, Google) are account-wide and not managed
  here: they are shared with the operator's other Access apps and the Google
  login is created once outside this repo. The SSH app offers whatever the
  account has. Keep the one-time PIN enabled as the break-glass login. `api.wifihaven.net`
  follows `api_prod_origin`: `"render"` (today) or `"tunnel"` (the cutover flip).
  The tunnel secrets are generated here, so the state (in R2) holds secrets;
  `terraform output -raw home_tunnel_token` (API, for the stack's `.env`) and
  `home_ssh_tunnel_token` (SSH, for the host service) give the connector
  tokens, unless a tunnel's token was refreshed in the dash, which Terraform
  can't see. Server side: [`deploy/operator-prod/README.md`](../../deploy/operator-prod/README.md).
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

## State backend — remote (Cloudflare R2)

State lives in the R2 bucket **`wifihaven-tfstate`** under the key
`cloudflare/terraform.tfstate`, via the S3 backend in `main.tf` (`infra/grafana`
uses the same bucket, key `grafana/terraform.tfstate`). `use_lockfile = true`
gives state locking: R2 supports `If-None-Match` conditional writes, and
Terraform ≥ 1.10 uses them for a lock object next to the state. A fresh CI
checkout reads the canonical state instead of an empty local one, so it never
tries to recreate live resources (#1357).

Until Dec 2026 the state was on HCP Terraform. HCP had a security incident and
then stayed unreachable, and the state could not be downloaded, so it was
rebuilt in R2 by importing every live resource (`imports.tf` plus
`state-migration/gen-imports.sh`, see below).

- **Auth**: `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY` set to an R2 API token
  scoped to `wifihaven-tfstate` with Object Read & Write. In CI these come from
  the `TF_STATE_R2_ACCESS_KEY_ID` / `TF_STATE_R2_SECRET_ACCESS_KEY` repo
  secrets.
- **The bucket is not managed by Terraform.** A stack can't create the bucket
  its own state lives in, so it is made once by hand (below).
- Since #3024 the state holds a secret (the tunnel secret and connector
  token), so treat the bucket token like any other credential.

## Applies are CI-driven

A merge to `main` that touches `infra/cloudflare/**` triggers
[`.github/workflows/master-cloudflare.yml`](../../.github/workflows/master-cloudflare.yml),
which runs `terraform init && terraform apply -auto-approve` against the live
zone. **You no longer run `terraform apply` by hand** for routine changes —
edit the HCL, open a PR, and the apply happens on merge.

- The PR-time gate is the `cloudflare-terraform` job in `ci.yml` (fmt +
  `validate -backend=false`). It needs no creds and does not apply.
- The pipeline no-ops (skips with a notice) until a Cloudflare token is set.
  Once it is, the state-backend secrets and `SSH_ACCESS_EMAILS` are required
  and the job fails if any is missing — see below.

## Prerequisites

1. Zone `wifihaven.net` active on Cloudflare (NS flipped, "Active" in the dash).
2. Render services exist with CNAME targets in **Settings → Custom Domains**.
3. Cloudflare API token scopes:
   - `Account / Cloudflare Pages / Edit`
   - `Zone / DNS / Edit` (scoped to the wifihaven.net zone)
   - `Account / Cloudflare Tunnel / Edit` and
     `Account / Access: Apps and Policies / Edit` (#3024, `tunnel.tf`)
   - `Account / Workers R2 Storage / Edit` (#3024, `backups.tf`)
4. Terraform ≥ 1.10 installed (`brew install terraform`).

## Required secrets / token scope

The CI apply needs these repo secrets:

| Secret | Purpose | Notes |
|--------|---------|-------|
| `TF_STATE_R2_ACCESS_KEY_ID` / `TF_STATE_R2_SECRET_ACCESS_KEY` | State backend auth | R2 API token scoped to the `wifihaven-tfstate` bucket, Object Read & Write (shared with `infra/grafana`). |
| `SSH_ACCESS_EMAILS` | SSH Access allow-list (#3024) | Comma-separated emails. |
| `CLOUDFLARE_DNS_API_TOKEN` (preferred) or `CLOUDFLARE_API_TOKEN` | Cloudflare provider auth | Needs **both** `Account / Cloudflare Pages / Edit` **and** `Zone / DNS / Edit` on wifihaven.net, plus `Account / Cloudflare Tunnel / Edit` and `Account / Access: Apps and Policies / Edit` and `Account / Workers R2 Storage / Edit` (#3024). |

> ⚠️ **Token-scope caveat.** The existing `CLOUDFLARE_API_TOKEN` secret was
> created for the Pages `wrangler` deploys (`master-api-ui.yml`) and may carry
> only `Account / Cloudflare Pages / Edit`. The DNS records here additionally
> need `Zone / DNS / Edit`. **Verify the token's scopes** in the Cloudflare dash
> before the first apply. Either widen the existing token, or mint a new token
> with both scopes and store it as `CLOUDFLARE_DNS_API_TOKEN` (the workflow
> prefers it and falls back to `CLOUDFLARE_API_TOKEN`).

```sh
gh secret set TF_STATE_R2_ACCESS_KEY_ID --repo wifihaven/wifihaven
gh secret set TF_STATE_R2_SECRET_ACCESS_KEY --repo wifihaven/wifihaven
gh secret set CLOUDFLARE_DNS_API_TOKEN --repo wifihaven/wifihaven
```

## One-time state backend setup (operator-gated)

Do this once, before merging the PR that moved the backend to R2.

1. **Create the bucket.** Cloudflare dash → R2 → Create bucket, name
   `wifihaven-tfstate`, location Automatic. Leave public access off.
2. **Create its token.** R2 → Manage API tokens → Create API token, permission
   **Object Read & Write**, applied to `wifihaven-tfstate` only. Store the
   access key ID and secret as `TF_STATE_R2_ACCESS_KEY_ID` and
   `TF_STATE_R2_SECRET_ACCESS_KEY`.
3. **Merge.** The first apply finds an empty state and adopts the live
   resources through the import blocks: static IDs in `imports.tf`, and
   Cloudflare-assigned IDs (DNS records, email routing) that
   `state-migration/gen-imports.sh` looks up and writes to
   `imports.generated.tf` (gitignored) right before the apply. A lookup that
   matches zero or several records fails the job before anything is applied.
   Resources that never reached state (the #3024 tunnel, SSH and backup
   resources) are created.
4. **Check** that the run log shows only imports plus the expected creates,
   then delete `imports.tf`, `state-migration/` and the generator step in
   `master-cloudflare.yml` (#delete-deployed-one-shots).

For a local plan, export the same two keys as `AWS_ACCESS_KEY_ID` /
`AWS_SECRET_ACCESS_KEY`, plus `CLOUDFLARE_API_TOKEN` and
`TF_VAR_ssh_access_emails`, run `state-migration/gen-imports.sh
imports.generated.tf` with `CF_ACCOUNT_ID` / `CF_ZONE_ID` from
`terraform.tfvars`, then `terraform init && terraform plan`.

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
