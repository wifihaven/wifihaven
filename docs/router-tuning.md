# Router cadence tuning

The OpenWRT agent's behaviour is shaped by a handful of cadence knobs that
control how often it polls the API, scrapes counters, samples activity, and
flushes events. This page documents each knob, the trade-offs in raising or
lowering it, and the couplings between them.

All settings live in `/etc/config/wifihaven` (`config wifihaven 'wifihaven'`)
and are read once at agent startup by `wifihaven-agent`. After editing the
file, restart the service so the new values take effect:

```sh
/etc/init.d/wifihaven restart
```

You can edit these in the LuCI web UI under **Administration → Services →
WifiHaven → Settings**, or by hand in `/etc/config/wifihaven`.

## Cadence knobs

### `policy_poll_interval` (default `5`)

Cadence (seconds) of the agent's policy tick.

**This no longer paces a policy fetch.**
[#2736](https://github.com/wifihaven/wifihaven/issues/2736) removed the agent's
HTTP snapshot poll: policy arrives as a websocket push that the sidecar persists
and the agent applies, on `ws.apply_interval` (2 s) plus an event-driven wake
(#2229). What this knob still paces is the block-page-token refresh and the
ws-link check behind the #331/#422 failover edge. The key keeps its historical
name so existing overrides in the field are not silently reset.

- **Lower** → a lost websocket trips per-profile failover marginally sooner;
  negligible cost (no network call — a tmpfs read and an integer compare).
- **Raise** → failover reacts more slowly; the block-page token takes longer to
  land after an API outage.
- **Suggested range:** `3`–`30`. It no longer affects how fast admin-UI edits
  reach the router — that is the push path.

To make policy edits land faster, look at `ws.apply_interval`, not here.

### `usage_report_interval` (default `60`)

How often (seconds) the agent scrapes nftables counters and POSTs
`/api/router/usage`.

- **Lower** → more granular daily usage timeline (#721, #716); more API
  writes; bigger DB churn.
- **Raise** → coarser timeline buckets; reduced API load. The server treats
  each POST as a delta, so raising this does **not** lose bytes — only
  timeline resolution.
- **Couples with** `activity_sample_int`: must divide
  `usage_report_interval` evenly. With defaults (10 / 60) every report
  carries 6 samples.

### `activity_sample_int` (default `10`)

How often (seconds) the agent samples per-MAC conntrack activity to compute
`activeSeconds` (#295, #516).

- **Lower** → finer `activeSeconds` accuracy (a 5 s sample can attribute
  use down to 5 s buckets); more CPU on the router (nft + conntrack scrape
  per tick).
- **Raise** → less CPU; coarser accuracy, and the upper bound on
  under-counting grows (a device that pings the router once every
  `activity_sample_int - 1` seconds would still register as active).
- **Couples with** `usage_report_interval`: must evenly divide it to avoid
  partial buckets at report boundaries. The agent emits a `warn` log line
  at startup if the values are inconsistent and continues with degraded
  accuracy.

### `conntrack_tick_interval` (default `1`)

How often (seconds) the agent's idle heartbeat drives `on_tick` — the
cooperative dispatcher that runs the usage flush, the `activity_sample_int`
sampler, the policy tick, the drop-event poll, and the metrics push.

Before #2024 those timers fired only when a `conntrack -E -e NEW` line
arrived. On a quiet LAN — a single device on a long-lived connection (a kid
alone on a websocket game, one device streaming) emits almost no NEW events —
`on_tick` stalled for minutes: the usage window ballooned to span the whole
un-monitored gap (the server's session-stitch then credited it all as
presence → the #2016 over-count) and the activity sampler starved. The
watcher now multiplexes a heartbeat line into the conntrack popen stream every
`conntrack_tick_interval` seconds, so `on_tick` fires on a wall-clock cadence
regardless of traffic.

- **Lower** → tighter worst-case latency on every cooperative timer when the
  LAN is idle; marginally more CPU (one extra `on_tick` per second is a few
  microseconds of monotonic-diff comparisons that early-return — the agent is
  niced below dnsmasq, #1864).
- **Raise** → fewer idle wakes; the activity sampler and usage flush can run
  up to `conntrack_tick_interval` seconds late, so keep this **well below**
  `activity_sample_int` (a value ≥ `activity_sample_int` reintroduces sampling
  starvation, the exact failure this knob fixes).
- **Leading indicator**: the `usage_window_stall_total` metric increments
  whenever a reported window still exceeds 2× `usage_report_interval` — i.e.
  the heartbeat failed to keep `on_tick` alive. A healthy fleet holds it flat
  at 0 (see the "Usage window stalls per router" panel on the router-fleet
  Grafana dashboard).
- **Related failure mode (#2719)**: the same single-threaded property that makes
  the heartbeat necessary makes any unbounded work inside `handle_flow` fatal —
  an agent that never returns from classifying one flow stops every timer at
  once, and stays up while doing it, so nothing alerts. The conntrack
  DNS-attribution-miss path is therefore capped by `SLOW_PATH_MAX_PROBES`
  (`64`) nftables probes **per stage** — extraBlocked, category, carve-out —
  under one shared `SLOW_PATH_MAX_SECONDS` (`0.5`) deadline, so the hard
  per-flow ceiling is 3 × 64 = 192 probes. Per stage, not one shared pool: a
  large extraBlocked set draining a single pool would silently switch category
  classification off for every DNS-miss flow. Both are Lua constants in
  `conntrack.lua`, deliberately **not** UCI options — a ceiling whose only job
  is to keep the agent alive is not something an operator should raise. When a
  cap
  trips, the flow is labelled without a full nftables membership check and
  `conntrack_slow_path_capped_total{reason}` increments — see the "Conntrack
  slow-path ceiling trips" panel. Flat 0 is healthy; a non-zero series means
  that router's candidate set grew past what the slow path expects, which is a
  labeling problem to investigate, not an outage.

### `eb_refresh_slice_seconds` (default `2`) ([#2785](https://github.com/wifihaven/wifihaven/issues/2785))

How long ONE slice of the `eb_`/`bl_` ipset re-resolve sweep ([#1658](https://github.com/wifihaven/wifihaven/issues/1658))
may hold the cooperative loop. The sweep runs every `eb_refresh_interval`
(default `1800`) and re-resolves its inventory with two resolver forks per
host.

**As of [#2782](https://github.com/wifihaven/wifihaven/issues/2782) that
inventory is the distinct `extraBlocked` hosts only** — tens of entries, which
complete in a single slice (11 hosts, 1.21 s cold / 0.11 s warm, measured on
the prod family router). Category blocklist members are excluded by default: see
`eb_refresh_blocklists` below. So in the shipped configuration this knob is
nearly inert, and it matters only if that flag is turned on.

Before #2785 it ran as one pass, and before #2782 the inventory included the
blocklist catalog. On the prod family router that is ten subscribed lists
(161,523 members), and a measured pass took **~500 seconds** (2000 real hosts
in 6.2 s on the box, extrapolated; the agent reported a 558 s window during the
2026-09-13 incident). The loop is
single-fibered, so for that whole time the agent applied no pushed policy and
reported no usage or events — with both processes alive and nothing in the
syslog but one warning. That is the failure `usage_window_stall_total` had been
recording at 48/day, one every 30 minutes, for as long as retention goes back.

The sweep is now sliced: each tick spends at most this many seconds, then
yields and resumes at its cursor on the **next tick** — not the next
`eb_refresh_interval` — so coverage per ageing window is unchanged and only a
completed sweep re-arms the cadence.

- **Lower** → tighter worst-case latency on every other timer (including a
  pushed policy apply) while a sweep is running; the sweep takes more ticks.
- **Raise** → the sweep finishes in fewer ticks; a pushed policy change can
  wait up to this long behind it. Keep it **well below** `tick_step_budget`,
  or a normal slice will start attributing itself as a slow step.
- **Watch**: `eb_refresh_inventory_hosts` (the "eb_/bl_ re-resolve sweep size"
  panel). With `eb_refresh_blocklists=0` — the default — that reads the
  authored host count, tens of entries, and the sweep completes in one slice.
  Turn the flag on and it reads the blocklist catalog, where slicing makes the
  sweep safe but not cheap: at 161,523 hosts it still cannot complete inside
  the 1 h nftables set timeout it exists to beat. See the next knob.

### `eb_refresh_blocklists` (default `0` — off) ([#2782](https://github.com/wifihaven/wifihaven/issues/2782))

Whether the sweep above also walks **category blocklist members**. Off by
default, and logged at startup so `logread` shows which mode a router is in.

Slicing (#2785) stops the sweep holding the loop for one long pass; it does not
make the catalog affordable. With a working resolver — #2782 fixed a `dig`
shell-out that had never run — a cold resolve measures **0.3145 s/host** on the
prod family router (600 hosts sampled evenly across the blocklist), so its
161,523 members are a **14.1 h** full sweep. An in-progress sweep is due on
every tick and spends its whole slice, and `conntrack_tick_interval` is `1`
against a `2`-second slice, so turning this on parks the cooperative loop inside
the sweep essentially permanently — plus ~8 sustained DNS qps into dnsmasq
([#1864](https://github.com/wifihaven/wifihaven/issues/1864)) and continuous
injection of the catalog into `bl_` sets that carry no `size` cap.

It buys nothing in exchange: 14.1 h is far outside the 1 h kernel timeout the
sweep exists to stay ahead of. The `bl_` sets are populated by dnsmasq's
`--nftset=` callback at client-resolve time, which covers every host a client
actually asks for.

**Leave it off.** A top-up scoped to hosts actually observed resolved —
bounded, and worth enabling — is
[#2783](https://github.com/wifihaven/wifihaven/issues/2783).

### `tick_stall_threshold` (default `30`) and `tick_step_budget` (default `15`) ([#2785](https://github.com/wifihaven/wifihaven/issues/2785))

The direct on_tick liveness signals, and the reason the 2026-09-13 stall
reached us as "my child cannot open an app" rather than as an alert.

- `tick_stall_threshold` — a gap between consecutive `on_tick` entries past
  this many seconds increments `agent_tick_stall_total` and logs a warning.
  Measured against a 1 s idle heartbeat, and above `tick_step_budget` so a
  slow step is attributed as a slow step before the whole tick is called
  stalled. **This is not the same signal as
  `usage_window_stall_total`**: that one observes the same failure one hop
  later, once per usage bucket, and only when there were counters to fold.
- `tick_step_budget` — an individual step inside the tick that runs past this
  many seconds increments `agent_slow_step_total{step}`, where `step` is the
  fixed enum `ws_apply` / `block_page_token` / `blocklist_refresh` /
  `eb_refresh` / `usage_report` / `metrics_push`. This is the attribution: a
  stall without it says only "something blocked me". A step only gets
  attributed if its slow work is inside the timer, so `usage_report` covers the
  whole usage flush (counter read, report build, post, counter reset) and
  `eb_refresh` covers the inventory build as well as the slice
  ([#2796](https://github.com/wifihaven/wifihaven/issues/2796)).

These four knobs form **one ordering**, and it is load-bearing:

```
eb_refresh_slice_seconds (2) < http_max_time (10) < tick_step_budget (15) < tick_stall_threshold (30)
```

Each rung says *the inner thing is allowed to finish before the outer thing
complains about it*. Invert one and enforcement is unaffected but the **signal**
breaks: a curl running to its own configured timeout gets counted as a step that
blocked the loop, or a slow step gets counted as a stalled tick, and an operator
learns to ignore both. The agent validates the ordering at startup
(`tick_guard.check_bounds`) and logs a warning rather than mis-reporting
quietly. The one deliberate exception is `http_bulk_max_time` (120s): a
two-minute blocklist download really did hold the loop, and it only happens when
a list version changed, so it is worth the attribution.

Alert **W16** fires on a sustained non-zero `agent_tick_stall_total` rate.

### `http_connect_timeout` (default `5`), `http_max_time` (default `10`), `http_bulk_max_time` (default `120`) ([#2785](https://github.com/wifihaven/wifihaven/issues/2785))

Bounds on every `curl` the agent runs. All of them execute **synchronously
inside `on_tick`**, so an unbounded one does not slow the agent down, it stops
it — the same property that makes the `#2719` conntrack ceiling necessary.
Until #2785 none of them passed a timeout flag at all, inheriting curl's own
300 s connect default and no total-transfer cap.

`http_bulk_max_time` covers the blocklist body fetch (up to
`blocklist_max_list_bytes`); the other two cover the metrics push and the
block-page token fetch.

**`0` is not "disabled".** curl reads `--max-time 0` as *no timeout*, so a `0`
here is rejected and the default is used instead. There is no way to turn these
off, deliberately.

### `event_batch_size` (default `50`)

How many `connection_attempt` events the agent buffers before flushing to
`/api/router/events`.

- **Lower** → events appear in the UI sooner; more requests/minute.
- **Raise** → fewer requests; events feel laggy and a router crash loses
  more in-flight events.

### `event_flush_interval` (default `10`)

Force-flush the event buffer after this many seconds even if
`event_batch_size` is not reached.

- **Lower** → bounded staleness even on quiet networks; more empty/small
  POSTs.
- **Raise** → fewer POSTs on quiet networks; events from rare devices can
  sit buffered for a long time.

## Non-cadence but cadence-adjacent

- `debug` (default `0`) — does not change cadence but increases log volume
  per tick. Bump to `1` only when actively diagnosing; leave at `0` in
  steady state.

## dnsmasq restart latency — `option force 1` ([#2231](https://github.com/wifihaven/wifihaven/issues/2231))

This knob lives in the operator-owned `/etc/config/dhcp`, **not**
`/etc/config/wifihaven` — the agent never sets it on its own. `install.sh`
offers to set it (explicit y/N consent, default No) after enrollment.

OpenWrt's dnsmasq init script probes for a rogue DHCP server on every
restart: `/etc/init.d/dnsmasq` line 563 runs
`[ $force -gt 0 ] || dhcp_check "$ifname"`, and `dhcp_check` (line 108)
runs `udhcpc -n -q -s /bin/true -t 1 -i "$ifname"` (line 121; line numbers
verified on OpenWrt 25.12.3). On a deployed WifiHaven gateway dnsmasq *is*
the network's DHCP server, so nothing answers and udhcpc burns its full
~3.5s discover timeout — per non-ignored `config dhcp` section, per
restart. Measured on the test bench ([#2231](https://github.com/wifihaven/wifihaven/issues/2231),
10-run averages):

| `/etc/config/dhcp` | `/etc/init.d/dnsmasq restart` |
|---|---|
| default (`force` unset) | **3.53 s** |
| `option force '1'` on `dhcp.lan` | **0.34 s** |

dnsmasq itself cycles in ~4 ms; the probe is essentially the whole cost.

Since [#2230](https://github.com/wifihaven/wifihaven/pull/2230) the restart
is off the enforcement path (`nft -f` applies blocks first), so this is not
pause-latency-critical. A fast restart still helps: rendered `nftset=`
directive changes propagate sooner after policy edits, and `on_tick` —
which blocks for the restart's duration — recovers faster, so rapid
back-to-back policy pushes don't serialize behind a 3.5 s stall.

**Trade-off:** `force=1` disables the double-DHCP guard — dnsmasq will
serve DHCP even if another DHCP server is live on the LAN. That guard has
real value at *first install* into a network that still has its old DHCP
server running; once the WifiHaven gateway is the network's only DHCP
server it is pure cost. Recommended post-deployment, per non-ignored dhcp
section:

```sh
uci set dhcp.lan.force='1'
uci commit dhcp
```

To revert:

```sh
uci delete dhcp.lan.force
uci commit dhcp
/etc/init.d/dnsmasq restart
```

Do **not** patch or fork the OpenWrt init script for this — the supported
knob is exactly this UCI option (the init script's own log message says
"use 'option force 1' to override").

## Safe-range / coupling summary

| Knob | Default | Suggested range | Couples with |
|---|---|---|---|
| `policy_poll_interval` | 5 | 3–30 | — (post-#2736: paces the failover check + block-page token, NOT a fetch) |
| `usage_report_interval` | 60 | 30–300 | `activity_sample_int` (must divide evenly) |
| `activity_sample_int` | 10 | 5–30 | `usage_report_interval`, `conntrack_tick_interval` |
| `conntrack_tick_interval` | 1 | 1–5 | `activity_sample_int` (must stay well below) |
| `eb_refresh_slice_seconds` | 2 | 1–10 | `eb_refresh_interval`, `tick_step_budget` (stay well below) |
| `eb_refresh_blocklists` | 0 | 0 / 1 | `eb_refresh_slice_seconds` (only meaningful when this is `1`) |
| `tick_stall_threshold` | 30 | 20–90 | `tick_step_budget` (must stay above it) |
| `tick_step_budget` | 15 | 10–45 | `http_max_time` (must stay above it), `tick_stall_threshold` |
| `http_connect_timeout` | 5 | 2–10 | `http_max_time` (max is clamped up to connect) |
| `http_max_time` | 10 | 5–30 | `tick_step_budget` (must stay below it) |
| `http_bulk_max_time` | 120 | 30–300 | `blocklist_max_list_bytes` |
| `event_batch_size` | 50 | 10–200 | `event_flush_interval` |
| `event_flush_interval` | 10 | 5–60 | `event_batch_size` |

## Worked examples

**Low-traffic home (default-ish but lighter):**

```
option policy_poll_interval '10'
option usage_report_interval '120'
option activity_sample_int '15'   # 120 / 15 = 8 samples per report
option event_batch_size '25'
option event_flush_interval '15'
```

**Lab / development (fast feedback in the UI):**

```
option policy_poll_interval '3'
option usage_report_interval '30'
option activity_sample_int '5'    # 30 / 5 = 6 samples per report
option event_batch_size '10'
option event_flush_interval '5'
```

**Battery-constrained or weak CPU router:**

```
option policy_poll_interval '20'
option usage_report_interval '300'
option activity_sample_int '30'   # 300 / 30 = 10 samples per report
option event_batch_size '100'
option event_flush_interval '30'
```
