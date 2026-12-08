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

## Capacity test (before cutover)

The open question from #3024's Sizing is disk I/O: the Crucial P3 is QLC, it was
fully stalled ~30% of the time during one Plex transcode, and prod Postgres
writes continuously. CPU, RAM and disk space are not in doubt. Run all of this
with the home stack on `api-home`, `WIFIHAVEN_ENV=production-home` in `.env`
(so its Loki logs don't mix with real prod; `WIFIHAVEN_ENV` labels logs only), and a test router pointed
at `https://api-home.wifihaven.net`.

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
limits. For API latency, scrape the home API's `/metrics` (bearer
`WIFIHAVEN_METRICS_SCRAPE_TOKEN`) from the box's Prometheus or Alloy, with an
`env="home"` target label (metric `env` labels come from the scraper, as in
`deploy/alloy/config.alloy`), and compare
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

## Cut over

1. Only after the capacity test passes. Set `WIFIHAVEN_ENV=production` in `.env`.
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
