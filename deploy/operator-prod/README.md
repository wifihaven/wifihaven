# Hosted prod API on the operator's home server (#3024)

Prod (`api.wifihaven.net`) moves off Render onto the operator's server
(`api.lan`). It is a self-hosted install of the usual `deploy/` stack, plus:

| Piece | Where | What it does |
|---|---|---|
| `docker-compose.operator-prod.yml` | `deploy/` | Overlay: own compose project (`wifihaven-prod`), full prod env via `env_file`, Postgres memory/WAL tuning for a box shared with Plex. |
| `env.example` | this dir | The prod `.env`, mirroring `wifihaven-api-prod` in `render.yaml`. |
| `wifihaven-update.timer` + drop-in | `deploy/systemd/` | Pulls `:latest` every 5 min on this box (`WIFIHAVEN_UPDATE_INTERVAL`); customer installs stay daily. |
| Tunnel, DNS, SSH Access app | `infra/cloudflare/tunnel.tf` | `api` / `api-home` / `ssh` hostnames into the box with no inbound ports. Applied by CI on merge. |

cloudflared runs on the **host** under systemd, not in the compose stack, so the
SSH route still works when Docker or the stack is down.

Staging stays on Render (CD's gates run there). `:latest` is only promoted after
staging passes (`retag-latest` in `master-api-ui.yml`), so this box only ever
pulls a gated *image*. The compose files and `update.sh` are different:
`update.sh` fetches them from `main` on every run, with no staging gate, so
they are classed as prod deploy config and the operator merges changes to
them (`scripts/pr-merge-gate.sh`).

Behind the tunnel the API's per-IP rate limits key on `X-Real-IP`, which a
Cloudflare transform rule (`cloudflare_ruleset.api_client_ip`) sets to the
real visitor IP. Check it applied (`curl -H 'X-Real-IP: 1.2.3.4'` must not
change the rate-limit key) before pointing real routers at `api-home`.

## One-time server setup

All on the server unless noted. Paths assume `/opt/wifihaven-prod`, kept apart
from the dev stack (compose project `wifihaven`).

1. **Files.**

   ```sh
   RAW=https://raw.githubusercontent.com/wifihaven/wifihaven/main
   sudo mkdir -p /opt/wifihaven-prod && sudo chown "$USER" /opt/wifihaven-prod
   cd /opt/wifihaven-prod
   curl -fsSLO $RAW/deploy/docker-compose.prod.yml
   curl -fsSLO $RAW/deploy/docker-compose.operator-prod.yml
   for s in start stop restart logs status update; do
     curl -fsSL $RAW/deploy/scripts/$s.sh -o $s.sh && chmod +x $s.sh
   done
   curl -fsSL $RAW/deploy/operator-prod/env.example -o .env && chmod 600 .env
   echo 'COMPOSE_FILE_ARGS=(-f docker-compose.prod.yml -f docker-compose.operator-prod.yml)' > compose.env
   ```

   `compose.env` makes every helper script and `update.sh` use both files, and
   `update.sh` refreshes both from `main` on each run.

2. **Fill in `.env`.** Copy the secrets marked in it from the Render dashboard
   (`wifihaven-api-prod` → Environment). Keep `WIFIHAVEN_JWT_SECRET` identical,
   or every session and router token is invalidated.

3. **Restore the DB before the API first boots** (Flyway runs on API start).

   ```sh
   docker compose -f docker-compose.prod.yml -f docker-compose.operator-prod.yml --env-file .env up -d postgres
   # External URL: Render → wifihaven-pg-prod → Connect → External.
   docker run --rm postgres:16-alpine pg_dump -Fc "$RENDER_PG_EXTERNAL_URL" > prod.dump
   docker compose -f docker-compose.prod.yml -f docker-compose.operator-prod.yml --env-file .env \
     exec -T postgres pg_restore -U wifihaven -d wifihaven --no-owner --no-acl < prod.dump
   ./start.sh
   curl -fsS http://127.0.0.1:8081/api/health
   ```

4. **Auto-update every 5 minutes.**

   ```sh
   sudo curl -fsSL $RAW/deploy/systemd/wifihaven-update.service -o /etc/systemd/system/wifihaven-update.service
   sudo curl -fsSL $RAW/deploy/systemd/wifihaven-update.timer   -o /etc/systemd/system/wifihaven-update.timer
   sudo sed -i 's|^WorkingDirectory=/opt/wifihaven$|WorkingDirectory=/opt/wifihaven-prod|' /etc/systemd/system/wifihaven-update.service
   sudo mkdir -p /etc/systemd/system/wifihaven-update.timer.d
   printf '[Timer]\nOnUnitActiveSec=\nOnUnitActiveSec=5min\n' | sudo tee /etc/systemd/system/wifihaven-update.timer.d/interval.conf
   sudo systemctl daemon-reload && sudo systemctl enable --now wifihaven-update.timer
   ```

   If the dev stack on this box also has a `wifihaven-update` unit, retire it
   first; there is one unit name per host.

5. **cloudflared on the host.** Install from Cloudflare's package repo
   (https://pkg.cloudflare.com) so `apt upgrade` keeps it current. Then, on a
   machine with HCP Terraform access (see `infra/cloudflare/README.md`):

   ```sh
   cd infra/cloudflare && terraform output -raw home_tunnel_token
   ```

   and on the server:

   ```sh
   sudo cloudflared service install <token>
   ```

   The token is a secret. It lives only in the HCP state and on the server.

6. **SSH through Access.** Keep sshd key-only (`PasswordAuthentication no`).
   On the client:

   ```
   Host ssh.wifihaven.net
     ProxyCommand cloudflared access ssh --hostname %h
   ```

   `ssh <user>@ssh.wifihaven.net` opens an Access login first; only the emails
   in `ssh_access_emails` get through.

## Soak, then cut over

1. Point a test router at `https://api-home.wifihaven.net` and run it for a
   few days alongside normal Plex use. Check ws push/apply, `/api/version`,
   metrics and logs in Grafana, and compare `/api/router/*` latency with
   Render. If it's clearly worse, try a second SSD for Postgres or a cap on
   Plex transcoding before going further (#3024 Sizing).
2. In the window: stop the Render API, take a final `pg_dump`, restore it here
   (stop the API first, drop and recreate the DB, restore, start).
3. Set `api_prod_origin = "tunnel"` in `infra/cloudflare/terraform.tfvars` and
   merge. CI's apply repoints `api.wifihaven.net` at the tunnel (proxied).
4. Keep the Render DB for a week as a fallback. Rollback is setting
   `api_prod_origin = "render"` and restarting the Render service; writes made
   since cutover stay in the home DB unless you dump them back.

## Not covered here yet

Tracked on #3024: nightly off-box `pg_dump` + a tested restore; Alloy on the
box (drop the `wifihaven-alloy` worker); CD's prod job polling `/api/version`
for the served sha instead of firing the Render deploy hook; an external
Grafana uptime alert on `/api/health`; removing the prod service, DB and Alloy
worker from `render.yaml` after the fallback week.
