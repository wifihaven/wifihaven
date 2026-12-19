# Hosted prod API on the operator's home server (#3024)

Prod (`api.wifihaven.net`) moves off Render onto the operator's server
(`api.lan`). It is a self-hosted install of the usual `deploy/` stack, plus:

| Piece | Where | What it does |
|---|---|---|
| `docker-compose.operator-prod.yml` | `deploy/` | Overlay: own compose project (`wifihaven-prod`), full prod env via `env_file`, Postgres memory/WAL tuning for a box shared with Plex. |
| `env.example` | this dir | The prod `.env`, mirroring `wifihaven-api-prod` in `render.yaml`. |
| `wifihaven-update.timer` + drop-in | `deploy/systemd/` | Pulls `:latest` every 5 min on this box (`WIFIHAVEN_UPDATE_INTERVAL`); customer installs stay daily. |
| Tunnels, DNS, SSH Access app | `infra/cloudflare/tunnel.tf` | `api` / `api-home` (tunnel `wifihaven-home`) and `ssh` (tunnel `home-ssh`) into the box with no inbound ports. Applied by CI on merge. |
| cloudflared (API) | `docker-compose.operator-prod.yml` | Connector for `wifihaven-home`, inside the stack, reaching `http://api:8080`. |
| cloudflared (SSH) | host systemd | Connector for `home-ssh`. |
| Alloy | `docker-compose.operator-prod.yml` | Ships the API's metrics (and the backup metrics) to Grafana Cloud with `env=$WIFIHAVEN_METRICS_ENV_LABEL`. |
| `backup.sh` + `wifihaven-backup.timer` | this dir | Nightly `pg_dump` to the R2 bucket in `infra/cloudflare/backups.tf`; restore check on Sundays. Alerts W21 (backup) and W22 (restore check) if either goes stale. `update.sh` does not refresh these, so re-download them after a change on `main`. |
| External uptime check | `infra/grafana/synthetic-monitoring.tf` | Grafana probes hit `api.wifihaven.net/api/health` from outside the box; alert C9 pages. |
| CD prod job | `master-api-ui.yml` `deploy-prod` | Follows `api_prod_origin`, then waits for `/api/version` to serve the merged sha. |

The API tunnel's connector runs **in the compose stack**, so it ships and
restarts with the API. The SSH tunnel's connector runs on the **host** under
systemd, so the SSH route still works when Docker or the stack is down.

Staging stays on Render (CD's gates run there). `:latest` is only promoted after
staging passes (`retag-latest` in `master-api-ui.yml`), so this box only ever
pulls a gated *image*. The compose files and `update.sh` are different:
`update.sh` fetches them from `main` on every run, with no staging gate, so
they are in the prod deploy config class of the
[merge rule](../../docs/pr-review-checklist.md#monitor-to-merged).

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
   or every session and router token is invalidated. Set
   `CLOUDFLARE_TUNNEL_TOKEN` now too (step 5 says where it comes from): every
   compose command that uses the operator overlay, including step 3, refuses
   to run without it.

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
   systemctl list-timers wifihaven-update.timer
   ```

   If `list-timers` shows no next run (seen on this box in Dec 2026, after
   replacing a dev-stack unit of the same name), start the service once with
   `sudo systemctl start wifihaven-update.service`; the timer then counts its
   5 minutes from that run.

   If the dev stack on this box also has a `wifihaven-update` unit, retire it
   first; there is one unit name per host.

5. **Two tunnel connectors.** Get both tokens from Zero Trust → Networks →
   Tunnels (or `terraform output -raw <name>` in `infra/cloudflare` with the R2
   state credentials). Both are secrets: they live only in the Terraform state
   (R2) and on the server.

   - **API tunnel `wifihaven-home`, in Docker.** Put its token
     (`home_tunnel_token`) in `.env` as `CLOUDFLARE_TUNNEL_TOKEN` (step 2). The
     `cloudflared` service in the operator overlay runs it and reaches the API
     at `http://api:8080` on the compose network; `./start.sh` refuses to
     start the stack without it.
   - **SSH tunnel `home-ssh`, on the host.** Install cloudflared from
     Cloudflare's package repo (https://pkg.cloudflare.com) so `apt upgrade`
     keeps it current, then run it as a systemd service with its token
     (`home_ssh_tunnel_token`):

     ```sh
     sudo cloudflared service install <home-ssh token>
     ```

     It stays outside Docker on purpose: it is the way in when the stack or
     Docker is broken.

   If a host cloudflared service was installed earlier with the
   `wifihaven-home` token, run `sudo cloudflared service uninstall` first:
   otherwise it becomes a second API connector that can't resolve `api:8080`,
   and it blocks installing the `home-ssh` service.

   **Bring-up step for `wifihaven-home`:** after it first runs here, re-rotate
   its token through Terraform ([#3042](https://github.com/wifihaven/wifihaven/issues/3042),
   also a cutover gate below). Until then the dash token is the live one.

   **The dash token is authoritative.** "Refresh token" in Zero Trust rotates a
   tunnel's secret on Cloudflare's side; Terraform can't read the secret back,
   so `terraform output` then still prints the old, dead token and plans show
   no drift. After a dash rotation, take the token from the dash. To rotate
   through Terraform instead, run Master Cloudflare CD by hand with
   `replace_targets` = `random_id.home_tunnel_secret` (or
   `random_id.home_ssh_tunnel_secret`): that recreates the tunnel with a new
   secret and the DNS records follow it.

6. **SSH through Access.** Keep sshd key-only (`PasswordAuthentication no`).
   On the client:

   ```
   Host ssh.wifihaven.net ssh.brenn.app
     ProxyCommand cloudflared access ssh --hostname %h
   ```

   `ssh <user>@ssh.wifihaven.net` (or `ssh.brenn.app`, the same server and
   Access app) opens an Access login first; only the emails
   in `ssh_access_emails` get through.

   On the LAN, connect to the server directly as `plex.lan` (the same box as
   `api.lan`). To make plain `ssh plex.lan`
   fall back to the tunnel when you are away, put this **above** any other
   `Host plex.lan` block:

   ```
   # Off the LAN, plex.lan doesn't answer on 22: go through the home-ssh tunnel.
   Match host plex.lan !exec "nc -z -w 1 plex.lan 22 2>/dev/null"
     HostName ssh.wifihaven.net
     HostKeyAlias plex.lan
     ProxyCommand cloudflared access ssh --hostname %h
   ```

   `%h` is the rewritten `HostName`, and `HostKeyAlias` keeps one
   `known_hosts` entry for both paths. On macOS add `-G 1` to the `nc` call so
   an unreachable address fails in a second instead of waiting for the TCP
   timeout.

7. **Metrics.** Fill the `GRAFANA_CLOUD_PROM_*` keys in `.env` (same values as
   the Render `wifihaven-alloy` worker) and leave
   `WIFIHAVEN_METRICS_ENV_LABEL=home`. `./start.sh` then runs Alloy too; compose
   refuses to start if a required key is empty.

8. **Backups.** Create an R2 API token in the Cloudflare dash (R2 → Manage API
   tokens → Object Read & Write, scoped to `wifihaven-prod-backups` only) and
   put its access key id and secret in `.env` with
   `WIFIHAVEN_BACKUP_R2_ENDPOINT` (`terraform output -raw r2_s3_endpoint`).

   ```sh
   curl -fsSL $RAW/deploy/operator-prod/backup.sh -o backup.sh && chmod +x backup.sh
   mkdir -p backup-metrics
   ./backup.sh --restore-check        # first run by hand, with the restore check
   for u in wifihaven-backup.service wifihaven-backup.timer; do
     sudo curl -fsSL $RAW/deploy/operator-prod/$u -o /etc/systemd/system/$u
   done
   sudo systemctl daemon-reload && sudo systemctl enable --now wifihaven-backup.timer
   ```

   To restore from R2 by hand: download a dump with `rclone` (same settings as
   `backup.sh`), then `pg_restore -U wifihaven -d wifihaven --clean --if-exists
   --no-owner --no-acl < dump` into the stack's Postgres with the API stopped.

## Capacity test (before cutover)

The open question from #3024's Sizing is disk I/O: the Crucial P3 is QLC, it was
fully stalled ~30% of the time during one Plex transcode, and prod Postgres
writes continuously. CPU, RAM and disk space are not in doubt. Run all of this
with the home stack on `api-home`, `WIFIHAVEN_ENV=production-home` in `.env`
(so its Loki logs don't mix with real prod; `WIFIHAVEN_ENV` labels logs only),
`WIFIHAVEN_EMAIL_ENABLED=false` (the home copy runs the hourly beta-flip job,
`BetaFlipJob` in `api/src/billing/FlipService.scala`, against a copy of prod's
DB while Render still runs it, so with email on customers get every notice
twice), and a test router pointed at `https://api-home.wifihaven.net`.

**1. Baseline (30 min, Plex idle).** Record the numbers below once with nothing
transcoding, so the soak has something to compare against.

**2. Synthetic write stress, with and without a transcode.** This is the
worst case: sustained small fsync'd writes, the shape of ingest. In a scratch
database inside the prod Postgres container (never the restored `wifihaven`
DB):

```sh
C="docker compose -f docker-compose.prod.yml -f docker-compose.operator-prod.yml --env-file .env exec -T postgres"
$C createdb -U wifihaven bench
$C pgbench -U wifihaven -i -s 50 bench
$C pgbench -U wifihaven -c 4 -j 2 -T 600 -P 60 bench   # once Plex idle, once mid-transcode
$C dropdb -U wifihaven bench
```

Compare TPS and latency average/stddev between the two runs. A large drop
mid-transcode means Plex and Postgres are fighting over the drive.

**3. Soak (≥3 days, normal Plex use, including at least one evening with an
active transcode).** Sample every minute into a file:

```sh
while sleep 60; do
  printf '%s %s %s\n' "$(date -Is)" \
    "$(grep full /proc/pressure/io)" \
    "$(free -m | awk '/Swap/{print "swap_used_mb="$3}')"
done >> ~/wifihaven-soak.log
```

plus `iostat -x 60` (sysstat) for the NVMe's `w_await` and `%util`, and
`docker stats --no-stream` now and then for Postgres/API memory against their
limits. For API latency, Alloy (setup step 7) already ships the home API's
metrics with `env="home"`; compare
`histogram_quantile(0.95, sum by (le, route) (rate(http_request_duration_seconds_bucket{env="home", route=~"/api/router/.*"}[5m])))`
with the same query for `env="prod"` (Render) in Grafana.

**Pass, if all hold over the soak:**

- p95 latency on `/api/router/*` routes within 1.5x of Render prod's, and no
  route's p99 above 2s.
- `full avg60` in `/proc/pressure/io` under 10% outside transcodes and under
  25% during them.
- No API health-check failures, no DB pool timeouts in the logs, no OOM kills.
- Mid-transcode pgbench TPS at least half of the idle run.

**If it fails,** try the fixes from #3024 in order (cap Plex transcoding, then
a second SSD for the Postgres volume) and repeat steps 2 and 3. If the gap
doesn't close, stay on Render.

**Also check during the soak:** ws push/apply from the test router, a Stripe
test webhook, `/api/version`, and that the per-IP rate-limit key really is the
visitor IP behind Cloudflare. The login limit is 10 attempts per 15 min
(`api/src/HttpRoutes.scala`), and it locks out that IP's logins for the
window, so run this from a network you won't need to log in from (e.g. a
phone hotspot):

```sh
for i in $(seq 1 12); do
  curl -s -o /dev/null -w '%{http_code}\n' https://api-home.wifihaven.net/api/auth/login \
    -H "X-Real-IP: 10.0.0.$i" -H "X-Forwarded-For: 10.0.1.$i" \
    -H 'Content-Type: application/json' -d '{"username":"nobody","password":"x"}'
done   # expect 401s, then 429 by the 11th attempt
```

Then, **immediately, from a different network** (home Wi-Fi), send the same
request once and expect **401, not 429**. Both results are needed: the 429
shows spoofed headers don't mint new keys, and the 401 shows the key isn't
one shared value for everyone (which happens if `clientIp()` falls back to the
socket address, the same for every caller behind cloudflared). A shared key
would turn every per-IP limit into a global one.

## Before cutover: every gate must be green

Don't pick a window until all of these hold. Each is in this repo; the column
says how to confirm it.

| Gate | Confirm |
|---|---|
| Capacity test passed | The pass criteria above, over the full soak. |
| Backups land in R2 | `rclone lsf r2:wifihaven-prod-backups/daily/` shows a dump from last night; the "Prod backup age" panel shows it once `env` is `prod`. |
| A restore has been tested | `./backup.sh --restore-check` succeeded on this box (log line `restore check ok`). |
| Alloy ships metrics | `http_requests_total{env="home"}` has data in Grafana. |
| External uptime check is live | Grafana → Synthetics shows `wifihaven-prod-api-health` passing (still against Render), and alert C9 exists and is OK. |
| CD confirms the served sha | The last `Master API/UI CD` run's `Deploy production` job ended with "Production is serving the just-deployed build". |
| Router + webhooks through the tunnel | ws push/apply from the test router on `api-home`, a Stripe test webhook, and the client-IP check above. |
| API tunnel token matches Terraform ([#3042](https://github.com/wifihaven/wifihaven/issues/3042)) | Once `wifihaven-home` is running in the stack: run Master Cloudflare CD by hand with `replace_targets` = `random_id.home_tunnel_secret`, put the new `terraform output -raw home_tunnel_token` in `.env` as `CLOUDFLARE_TUNNEL_TOKEN`, recreate the connector with `./start.sh cloudflared` (`docker compose restart` would keep the old token), and `api-home.wifihaven.net/api/health` answers. (The Dec 2026 token was refreshed in the dash after it leaked, so Terraform's copy is stale until this runs.) |

## Cut over

1. Set `WIFIHAVEN_ENV=production` and `WIFIHAVEN_METRICS_ENV_LABEL=prod` in
   `.env`. Leave email off until step 2: the update timer restarts the API
   with the new `.env` within 5 minutes, and Render is still sending.
2. In the window: stop the Render API, take a final `pg_dump`, restore it here
   (`sudo systemctl stop wifihaven-update.timer` so an update can't restart
   the API mid-restore, stop the API, drop and recreate the DB, set
   `WIFIHAVEN_EMAIL_ENABLED=true` in `.env`, restore, start, then
   `sudo systemctl start wifihaven-update.timer`).
3. Set `api_prod_origin = "tunnel"` in `infra/cloudflare/terraform.tfvars` and
   merge. CI's apply repoints `api.wifihaven.net` at the tunnel (proxied), and
   from the next merge on CD's `Deploy production` job skips the Render hook and
   waits for this box to pick up `:latest`.
4. Run `./backup.sh` once by hand and watch the C9 probe and dashboards.
5. Keep the Render DB for a week as a fallback. Rollback is setting
   `api_prod_origin = "render"` and restarting the Render service; writes made
   since cutover stay in the home DB unless you dump them back.

## After the fallback week

- Remove `wifihaven-api-prod` and `wifihaven-pg-prod` from `render.yaml`.
- Trim the Render `wifihaven-alloy` worker to staging only (drop the
  `api_prod` scrape from `deploy/alloy/config.alloy`); it is still the only
  scraper that can reach staging's private address.
- Retire alerts C1 and C3, which watch Render's managed Postgres.
