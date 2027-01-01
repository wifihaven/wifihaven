# Warning (notify, look-today) alert rules — W1–W5, W9, W10, W14–W22
# (W1–W5: #1405, parent #1381. W9: #2553. W10: #2646.
#  W14: #2646 follow-up, W10's absence arm.
#  W15: #2736, the ws-cutover safety net — read its block before touching it.
#  W16: #2785. W17: #2843, device assignment drift. W18–W19: #2936, weekly-budget settling.
#  W20: #2978, a bundled blocklist's upstream is permanently gone.
#  W21–W22: #3024, home-server prod backup / restore-check staleness.)
# Implements docs/design/alerting.md §7.2.
#
# Every expression is grounded in a series emitted today (§2 "alert only on
# series that exist"; grep api/src) — except W5, which is shipped DISABLED
# (is_paused = true) because its series is router-pushed and not yet
# trustworthy in prod (§8 + #1382). It is authored now so it activates with a
# one-line flip once the fleet rolls forward.
#
# W6–W8 and W11–W13 (the Claude support/press responder alerts, #2416/#2488/#2477/#2517) were
# removed in #2954 together with the responders and the Plain integration they watched. The W-numbers
# are NOT reused or renumbered: alert titles and runbook references cite them.
#
# W10 (#2646) is not a counter rule: it adds up the hours each router has been
# online on an old agent version. Read its own comment block below before changing it.
#
# W14 (#2646 follow-up) is W10's ABSENCE ARM and the two must be read together.
# W10 keys off the PRESENCE of an `agent_version` series per router, so it is
# structurally blind to a router that reports nothing at all — the laggard just
# vanishes from the comparison and the rule goes quiet. W14 covers
# exactly that door: it compares how many routers are REPORTING against how many
# are CONNECTED. Do not fold them into one rule; they need different reference
# signals and different `for` durations.
#
# All of them carry severity=warning + env=prod labels, which the notification
# policy in alerting.tf routes to the wifihaven-warning (email) contact point.
# None of these except W18 (#2936) are ratio queries, so unlike the critical set
# (§7.1) they need no zero-traffic guard — a counter that never increments is simply absent
# (no_data_state = OK), which must not fire. W14 is the one
# deliberate inversion of that reading: it is a liveness rule, so for it
# absence is the FAILURE, and it therefore turns absence into a value inside
# its own expression (`or vector(0)` + `< bool`)
# rather than relying on a no_data verdict the group template does not — and for
# W10's sake must not — provide. W18 is the one ratio query here and carries its
# own guard: its `and` returns nothing when there were no reads, which is healthy.
#
# W15 (#2736) is a liveness rule too, but it deliberately does NOT make that
# inversion, and the difference is worth being exact about. Its signal
# (`ws_health_age_seconds`) is per-router and agent-pushed, so absence means the
# whole agent stopped — a strictly larger failure than the one W15 detects, and
# one no `or vector(0)` could attribute to a router id anyway. So absence
# correctly lands in no_data → OK there, and the residual is written down in
# W15's own block rather than papered over.
#
# Threshold model: each rule is a two-node Grafana managed condition — an
# instant Prometheus query (ref A) feeding a threshold expression (ref C, the
# condition). The `gt` evaluator parameter is the design's threshold; `for`
# and the rate/increase window come straight from §7.2.

locals {
  # Keyed w1..w20 (stable resource addressing). `window_s` bounds the data fetch
  # and must cover the rate/increase window in `expr` (for W10, its
  # 14d subquery; W14 and W15 have no range selector at all and take
  # the file minimum). `paused` ships W5 off.
  warning_rules = {
    w1 = {
      title    = "W1 Rollup failures"
      expr     = "increase(wifihaven_rollup_runs_total{status=\"error\",env=\"prod\"}[1h])"
      window_s = 3600
      gt       = 0
      for      = "10m"
      paused   = false
      summary  = "A prod rollup run errored in the last hour — analytics tables silently rot. Does not affect live enforcement. Check /api/admin/rollup-status and the rollup-health dashboard."
    }
    w2 = {
      title    = "W2 Cardinality firewall rejections"
      expr     = "sum(rate(metrics_rejected_total{env=\"prod\"}[10m]))"
      window_s = 600
      gt       = 0
      for      = "15m"
      paused   = false
      summary  = "Code is emitting a metric series the MetricGuard allowlist forbids (wrong name or a forbidden label) — a bug in the emitting code, not an attack. Degrades observability, not the service."
    }
    w3 = {
      title    = "W3 Zero-byte traffic rows filtered"
      expr     = "rate(traffic_reports_filtered_zero_bytes_total{env=\"prod\"}[15m])"
      window_s = 900
      gt       = 0
      for      = "30m"
      paused   = false
      summary  = "Rising rate of filtered zero-byte traffic rows — the #858 agent regression (empty rows) may have returned (#864 sentinel). Slow-burning; long for: avoids paging on a blip."
    }
    w4 = {
      title    = "W4 Auth-failure spike"
      expr     = "sum(rate(auth_failures_total{env=\"prod\"}[5m]))"
      window_s = 300
      gt       = 0.5
      for      = "10m"
      paused   = false
      summary  = "Sustained burst of bad_password / bad_router_token (>~30/min) — the household's only brute-force signal. Threshold sits well above a fat-fingered login; tune up if noisy."
    }
    w5 = {
      title    = "W5 Blocklist fetch failures"
      expr     = "sum(rate(blocklist_fetch_failures_total{env=\"prod\"}[15m]))"
      window_s = 900
      gt       = 0
      for      = "30m"
      # DISABLED: blocklist_fetch_failures_total is router-pushed and not yet
      # trustworthy in prod (§8, #1382). Flip to false once the fleet rolls
      # forward and the counter is reliable.
      paused  = true
      summary = "Blocklist fetches are failing on the router (category enforcement degrades). DISABLED until the router-pushed counter is trustworthy in prod (#1382)."
    }
    w9 = {
      title    = "W9 A household was skipped by a rollup tick"
      expr     = "sum(increase(wifihaven_rollup_household_skipped_total{env=\"prod\"}[1h]))"
      window_s = 3600
      gt       = 0
      for      = "15m"
      paused   = false
      summary  = "One tenant's slice of an all-tenant rollup tick was skipped (#2553), so that household's screen time has stopped updating while the run itself still records status=ok — W1 CANNOT catch this. Never self-heals for reason=settings_read, which is almost always a household with no household_settings row (#2386, a provisioning bug): every tick will skip it again. Find the household id in the ERROR log (`... tick skipped household N`) — it is deliberately not a metric label. See the rollup-health dashboard."
    }
    # W10 (#2646) — a router is running an OLD agent version and is not updating. The
    # agent keeps enforcing and reporting, so nothing else surfaces it, and the agent is
    # how security fixes reach the fleet (#2078). Found live when router 3498967e sat
    # four days on 0.3.26 while its peer took 0.3.27 within the hour.
    #
    # HOW IT READS — per router, hours spent ONLINE on its current version while a newer
    # one was running somewhere in the fleet. Fires above 3.
    #   - "old": `agent_version_number` (one series per router, set by RouterMetricsService
    #     from the version it reports) is below the highest in the fleet. No version is
    #     pinned here, and a router that skips a release is not old.
    #   - "on its current version": `agent_version == 1`. The API sets the series a router
    #     moved off to 0. Counting per version restarts the clock at every update.
    #   - "online": `agent_uptime_seconds` is climbing. The API keeps exporting a
    #     switched-off router's last gauges, and time parked is not time it could update.
    #     Agents push every 60s. Keep this window short: a router counts as online for that
    #     long after it goes off, once per trip.
    #
    # WHY ONLINE HOURS, ADDED UP OVER 14d, AND NOT `for` — a car router is only online for
    # a drive at a time, so a condition that must hold without a break never fires for it
    # (decided by the operator 2026-12-31). Once over the line it keeps firing while the
    # router is switched off, until the router reports the new version. An API restart
    # forgets a switched-off router, so a deploy clears it until the router is next online.
    #
    # WHY 3 HOURS — updates run hourly (openwrt/Makefile:165) with up to 600s of jitter
    # (openwrt/files/usr/sbin/wifihaven-update), so an online router takes a release within
    # about 70 minutes. 3h is at least two missed attempts when online without a break.
    #
    # CARDINALITY — `router_id` is per-router. Accepted: the version gauges follow the
    # agent's own push, one or a few series per router (Metrics.scala allowlists the labels).
    #
    # NO-DATA IS THE HEALTHY STATE — no router is old, so the query returns nothing;
    # no_data_state = OK is required. A router that stops pushing metrics is W14's job.
    #
    # KNOWN LIMITS:
    #   - "Newest" means newest in the fleet, not newest published, so it cannot see a
    #     fleet where EVERY router is stuck on the same version.
    #   - If a release is pulled and the fleet rolls back, a router still reporting (or
    #     switched off on) the pulled version makes the rest read as old.
    #   - A router whose version is missing or not X.Y.Z has no number and is not compared.
    #     The API logs a warning when that router's agent starts.
    #   - The 14d subquery grows with fleet size; a recording rule is tracked in #2650.
    w10 = {
      title    = "W10 Router stuck on an old agent version"
      expr     = "max by (router_id, version) (count_over_time((((agent_version{env=\"prod\"} == 1) and on (router_id) (agent_version_number{env=\"prod\"} < scalar(max(agent_version_number{env=\"prod\"})))) and on (router_id) (changes(agent_uptime_seconds{env=\"prod\"}[5m]) > 0))[14d:5m]) * 5 / 60 and on (router_id, version) ((agent_version{env=\"prod\"} == 1) and on (router_id) (agent_version_number{env=\"prod\"} < scalar(max(agent_version_number{env=\"prod\"})))))"
      window_s = 1209600
      gt       = 3 # hours online on an old version
      for      = "10m"
      paused   = false
      summary  = "A router has been online for more than 3 hours in total on an old agent version while a newer one is running elsewhere in the fleet, so its hourly self-update is not working. The router_id and version labels name it. It still enforces and reports, but it will not receive fixes until someone intervenes. On that router, run `wifihaven-update` by hand and read the failure. A common cause is a missing /etc/wifihaven/keys/release.pub (signature verification fails closed, #2078) after a pre-#2559 uninstall/reinstall (#2554). A router that is only online for short trips may just have missed the hourly check; running the command fixes that too."
    }
    # W14 (#2646 follow-up) — W10's ABSENCE ARM. A router that is CONNECTED to us and
    # pushing nothing. Read this with W10's block above; the two cover opposite failure
    # doors and neither subsumes the other.
    #
    # THE GAP W10 CANNOT SEE. W10 compares the version each router reports
    # against the highest in the fleet, so every term is derived from
    # gauges the agent pushes, present only for a router that is PUSHING. A router that
    # stops pushing does not become a laggard in W10's eyes; it disappears from the
    # comparison entirely and W10 goes quiet. That is not hypothetical. On 2026-08-15,
    # prod held `router_ws_connections_active = 2` (both routers with a live socket, and
    # `router ws: connected router=f04dd490-…` in Loki at 18:03:33Z) while
    # `agent_version{env="prod"}` had exactly ONE series (3498967e, 0.3.29). The router
    # W10 was written to protect was invisible to it.
    #
    # CHOOSING THE REFERENCE SIGNAL — this is the whole design, and it is not obvious.
    # Prometheus cannot alert on the absence of a series it has never seen: `absent()`
    # needs a nameable label set, and router ids are not knowable in a static rule. So the
    # rule needs some OTHER series that enumerates the routers which SHOULD be reporting.
    # Three candidates were measured against 14 days of real prod data:
    #   - `agent_connected_routers` — REJECTED, it shares the blind spot. It counts
    #     routers whose `routers.last_seen_at` is inside a 10-minute window
    #     (RouterPresenceMetrics.DefaultWindow, api/src/metrics/Metrics.scala), and
    #     `last_seen_at` is written by the snapshot poll, usage/event ingest and the ws
    #     heartbeat — the same agent-liveness paths that die together with the metrics
    #     push. It read 1, exactly equal to the reporting count, at the moment the failure
    #     was live: it CANNOT distinguish the broken state from the healthy one. It is
    #     also the noisiest of the three — over 14d it flapped between 1 and 2 repeatedly
    #     while both routers were reporting normally.
    #   - A new server-side ENROLLED-router gauge off the `routers` table — REJECTED, and
    #     this is the close call. It would be authoritative about who should report, and
    #     it is unlabelled so it costs no cardinality. But an enrollment row outlives the
    #     hardware: a decommissioned-but-undeleted router, or a household whose box is
    #     simply unplugged for a week, would hold this rule firing forever with no action
    #     available. An alert that cannot be resolved by fixing something is an alert the
    #     operator learns to close. It also fails the "express it with a signal that
    #     already exists" bar — a new metric is warranted when nothing else can carry the
    #     meaning, and here something can.
    #   - `router_ws_connections_active` — CHOSEN. A router holding an open websocket is a
    #     router we have direct, live evidence is up and talking to us; if it is up and
    #     talking and still pushing no metrics, that is precisely the failure. It
    #     self-clears with no bookkeeping: a decommissioned or unplugged router drops its
    #     socket and leaves the reference count on its own, which is the exact property
    #     the enrolled gauge lacks. Replayed over the full retained window
    #     (2026-08-01T19:01Z → 08-15T18:56Z, 4032 samples at 300s — note both integers
    #     below are phase-sensitive at this step, since a 30s dip lands on a 300s grid
    #     point only about a tenth of the time): 3966 at 2 and 66 at 1,
    #     the latter in just two stretches — a 5.3h run at the very start of retention
    #     (08-01 19:01 → 08-02 00:21, which reads as the second router joining rather than
    #     a flap) and one single sample on 08-07 14:16. Both LOWER the reference, so both
    #     fail safe. Three transitions across the fortnight against agent_connected_routers'
    #     48 over the same window (same phase caveat — re-query at a different step phase
    #     and the 48 moves; the order-of-magnitude gap does not): the stablest of the three
    #     by an order of magnitude.
    #
    # WHAT IT DEPENDS ON, stated plainly because it is the fragile part. The gauge is
    # documented as a count of CHANNELS, not routers; it is only a router count because
    # RouterWsRegistry.register SUPERSEDES — a reconnect evicts and shuts down the channel
    # already held for that id (#2561), so a router holds at most one. If that invariant
    # is ever relaxed the reference count inflates and this rule false-fires. Anyone
    # changing the registry's channel-per-router bound must revisit this rule.
    # Second dependency: a router on the REST transport holds no channel at all, so it
    # contributes to the reporting side and not the reference side. That direction fails
    # SAFE (the comparison cannot go true from it) but it does mean a REST-only router is
    # not covered here. ws is the fleet default since #2608, which is what makes this
    # acceptable rather than a hole.
    #
    # WHY COUNTS AND NOT IDENTITIES. The rule fires without naming the silent router. That
    # is deliberate: naming it would need a per-router server-derived series, which
    # docs/process/instrumentation.md forbids as an unbounded label dimension.
    # (`agent_version`'s own `router_id` is the documented exception because it is
    # AGENT-pushed, not server-derived — see W10's cardinality note; that exception does
    # not extend to inventing a new server-side per-router gauge.) "One router is silent"
    # is enough to act on, and the operator identifies which one in two clicks from the
    # paired panel on the router-ws-transport dashboard. A count-comparison that fires is
    # worth far more than an identity-precise rule that does not exist.
    #
    # HOW IT READS. `count by (router_id)` collapses a router's version label so an
    # in-flight upgrade cannot double-count it; the outer `count` is then the number of
    # routers with a live `agent_version`. `or vector(0)` is load-bearing and NOT
    # defensive padding: `count()` over an empty vector returns EMPTY, not 0, so without
    # it the total-silence case (every router stops) produces no sample and reads as
    # healthy — the #2546 shape, and the same hole #2654 is filed for. With it, 0 < 2
    # fires. `< bool` rather than a bare `<` for the same reason: a bare comparison
    # returns the LEFT value, which is 0 in exactly that total-silence case, and gt = 0
    # would then filter out the one sample that matters most. `bool` yields a clean 1/0
    # and gt = 0 is a true boolean test (`== bool` reasoning, as in W14).
    #
    # `max` OVER THE REFERENCE GAUGE IS A NO-OP TODAY, and it is worth being exact about
    # that rather than dressing it up as scale-out safety. deploy/alloy/config.alloy:15-25
    # scrapes ONE target, `wifihaven-api-prod:8080`, with `instance` hard-coded to the
    # literal "wifihaven-api-prod" — so there is exactly one series and max == sum ==
    # the single sample. `max` is chosen only as the conservative aggregator over a gauge
    # documented as channels; it buys nothing else.
    # DO NOT READ IT AS MAKING W14 SCALE-OUT-CORRECT. Raising numInstances (render.yaml,
    # 1 today) does NOT produce per-instance series: Render's internal address
    # round-robins behind that single fixed-`instance` scrape target, so each 30s scrape
    # returns whichever instance answered, and BOTH operands are then sampled from that
    # one arbitrary instance. No choice of aggregator fixes that.
    # WHICH WAY the comparison then breaks is deliberately NOT predicted here. Earlier
    # drafts of this comment did predict a direction and could not support it from the
    # scrape config; it is not determinable without actually running a two-instance
    # deploy. What IS certain is that
    # the reference stops meaning "the fleet's connected routers", which is the property
    # the rule rests on. So: rework the scrape topology in config.alloy (per-instance
    # targets, or a server-side aggregate) BEFORE raising numInstances, and re-derive this
    # rule against whatever that produces rather than reasoning about it in advance.
    # If the reference gauge itself is absent (the API is down), the comparison is empty
    # and the rule correctly lands in no_data → OK — an API outage is C-tier, not this.
    #
    # WHY for = 6h — CALIBRATED AGAINST 14 DAYS OF PROD, not picked. The expression was
    # replayed over the full retained window at 5-minute resolution (4032 samples). It went
    # true in FOUR runs: one single sample on 08-08 00:56, 0.83h on 08-10, 17.25h from
    # 08-14 16:36 to 08-15 09:51, and 3.67h from 08-15 15:06 to 18:46. The single sample is
    # an API restart — the agent-pushed gauges repopulate only on the next push,
    # `metrics_report_interval` 60s (openwrt/files/etc/config/wifihaven) — and it is present
    # in the SHIPPING expression, not an artifact of an earlier draft. Neither it, the 0.83h
    # run, nor the 3.67h one reaches 6h, which corroborates the threshold rather than
    # qualifying it. 6h clears
    # the largest benign run by 7.2x and the metrics push interval by 360x, so no restart,
    # reboot, agent upgrade or scrape gap can reach it; it would have fired ONCE in that
    # fortnight, on the 17.25h event, which is the genuine failure. Shorter would page on
    # the 0.83h dip. Longer (24h) would have missed the 17.25h outage entirely.
    # This detects "stopped talking", where six hours of
    # silence from a box that is holding a socket open is already anomalous.
    #
    # QUERY COST — this has no range selector at all: two instant gauge reads
    # per evaluation, so `window_s` takes the file minimum and the #2650 recording-rule
    # concern does not apply here.
    w14 = {
      title    = "W14 A connected router has stopped reporting metrics"
      expr     = "((count(count by (router_id) (agent_version{env=\"prod\"})) or vector(0)) < bool max(router_ws_connections_active{env=\"prod\"}))"
      window_s = 300
      # gt = 0 against a `< bool` comparison: the expression is 1 when fewer routers are
      # reporting than are connected and 0 otherwise, so this is a boolean test and there
      # is no knob to tune here — tune `for`.
      gt      = 0
      for     = "6h"
      paused  = false
      summary = "Fewer routers are pushing metrics than are holding a live websocket to us — at least one router is CONNECTED and silent, and has been for 6h. This is the door W10 cannot watch: W10 keys off the presence of an agent_version series, so a router that reports nothing vanishes from its comparison instead of being flagged by it, and the stuck-agent detector is silently off for that box. Observed live on prod 2026-08-15 (2 connected, 1 reporting). WHICH ROUTER: the rule cannot name it (a per-router server-derived label is out of bounds under the cardinality firewall in docs/process/instrumentation.md — see W10's cardinality note for why agent_version's own router_id is the documented exception) — open the router-ws-transport dashboard's \"Routers connected vs reporting metrics\" panel to confirm the gap, then the router-fleet dashboard's \"Agent versions across the fleet\" panel, which is the one that carries router_id (the \"Fleet agent-version distribution\" panel next to it counts by version only and CANNOT identify a router); the silent box is the enrolled router missing from that list. THEN: the box is up (it is holding a socket), so this is the metrics push specifically, not the agent. Check POST /api/router/metrics in the API log for that router, and on the box check the agent's metrics reporter and `logread | grep wifihaven`. If instead ALL routers went silent at once (the panel shows reporting at 0), suspect the ingest route or the metrics pipeline rather than any single router."
    }
    # W15 (#2736) — THE ws CUTOVER'S SAFETY NET. A router whose websocket has
    # gone stale or dropped, while the box itself is still alive and talking to
    # us over HTTP.
    #
    # WHY THIS RULE HAD TO EXIST BEFORE #2736 COULD SHIP. Until #2736 the agent
    # carried its own recovery: when the ws-health sentinel aged past
    # `ws.fallback_after` the HTTP snapshot poll woke back up and the router kept
    # receiving policy and reporting usage/events over REST. #2736 removes that
    # poll, so ws is the ONLY policy/telemetry transport. A router that loses the
    # socket now keeps ENFORCING its last on-disk snapshot (enforcement degrades
    # rather than stops) but receives no policy and reports no usage — and it
    # does so silently. Deleting a fallback is only acceptable if the state the
    # fallback used to absorb is loudly alerted instead; this is that alert.
    #
    # NOTHING ELSE COVERED IT — checked against the deployed rules, not just this
    # file, on 2026-08-23:
    #   - C7 keys on `agent_connected_routers < 1`. That is the WHOLE fleet going
    #     dark; one router of two losing ws leaves it at 1 and C7 stays silent.
    #   - W14 uses `router_ws_connections_active` as its REFERENCE (right-hand)
    #     operand. A router that loses its socket LOWERS that reference, so W14's
    #     comparison stays balanced and it goes quiet — the exact failure-mode
    #     inversion its own comment block documents, and the row already recorded
    #     as an uncovered gap in docs/design/alerting.md §8.
    #   - W10 keys off `agent_version`, an info gauge that keeps its last value when a
    #     router goes away; per #2646 it is not a health signal at all, and it says
    #     nothing about the socket.
    #
    # WHY `ws_health_age_seconds` IS THE RIGHT SIGNAL, and this is the crux: it
    # rides a transport that SURVIVES the failure it reports. #2736 removes the
    # REST snapshot poll and the REST usage/events fall-through, but the metrics
    # push deliberately stays on HTTP (openwrt/files/usr/lib/lua/wifihaven/
    # ws_outbound.lua tees only `usage` and `events`), precisely so the ws_*
    # observability series still reach the server while the socket is down. A
    # signal carried over the broken link would be the #2546 shape — silence
    # reading as health. This one is not.
    # It is also the ONE value the agent actually acts on: the same sentinel age
    # that #2731 found sitting 80 minutes stale under a live, heartbeating socket
    # while every other series said the link was fine.
    #
    # IT CAN NAME THE ROUTER, unlike W14. `router_id` here is AGENT-pushed, which
    # is the documented exception to the cardinality firewall in
    # docs/process/instrumentation.md (same exception W10 relies on) — not a
    # server-derived per-router label. So the alert instance carries the id and
    # the operator does not have to go cross-reference a dashboard panel.
    #
    # TWO ARMS, SUMMED, because they are the two ways the gate reads unhealthy
    # and a bare `> 300` would miss the worse one:
    #   - `> bool 300` — the socket is up but has gone cold (the #2731 shape).
    #   - `< bool 0`  — the gauge's `-1` sentinel: the health file is ABSENT.
    #     The sidecar clears it on disconnect, so this is the clean "the
    #     websocket is DOWN" case, and it is a negative number that no
    #     greater-than threshold can ever catch.
    # The arms are mutually exclusive, so the sum is 0 or 1 and `gt = 0` is a
    # true boolean test. Both operands carry the same `router_id` label set, so
    # the vector match is one-to-one per router.
    #
    # THRESHOLD 300s. Ten times the sidecar's 30s heartbeat/pong cadence, which
    # is what refreshes the sentinel (#2731). It is also the value
    # `ws.fallback_after` carried, so the number an operator already associates
    # with "the link is gone" does not move under them — even though the config
    # key itself is deleted by #2736 and the agent now derives its own staleness
    # bound from `ws.heartbeat_interval`.
    # THE AGENT'S BOUND AND THIS ONE ARE INDEPENDENT ON PURPOSE. The agent
    # declares the link down at 3 x heartbeat (90 s by default,
    # ws_outbound.STALE_HEARTBEATS) because its failover edge must react fast —
    # a closed-mode profile should close as soon as we are out of contact. A
    # PAGE must not fire on a blip, so this sits at 300 s with for = 30 m. The
    # consequence to remember: lowering ws.heartbeat_interval on a router
    # tightens ITS failover and does nothing to when you get paged. That is
    # deliberate, not drift, and the same note is on the constant in
    # openwrt/files/usr/lib/lua/wifihaven/ws_outbound.lua.
    #
    # for = 30m, AND BE HONEST ABOUT THE CALIBRATION WINDOW. Unlike W14 there is
    # no fortnight of history to replay: `ws_health_age_seconds` only started
    # being emitted with #2731 (PR #2732), so retention holds 2.1 days —
    # 2026-08-21T16:04Z → 08-23T18:34Z, 1213 samples across both routers at 300s
    # step, no gaps. Over that whole window the gauge never left [0, 31] and the
    # shipping expression above evaluated to 0 on every single sample for both
    # routers: zero false positives, but also no benign excursion to calibrate
    # AGAINST. So 30m is chosen from the cadences rather than fitted to data:
    # 300s + 30m means the socket has been provably dead for ~35 minutes, which
    # is 70x the heartbeat and comfortably clears an agent upgrade or a router
    # reboot (both of which stop the metrics push too, landing in no_data → OK
    # rather than firing). Revisit once a few months of the series exist.
    #
    # WHAT IT STILL DOES NOT COVER, stated so absence is not read as health: a
    # router that dies COMPLETELY stops pushing metrics, so this series goes
    # absent and no_data_state = OK keeps the rule silent. That residual is
    # PRE-EXISTING and unchanged by #2736 (a dead agent never polled either), and
    # it is the same open row in §8 that W14 could not close. W15 covers the
    # state #2736 actually creates — box alive, socket gone — which is the one
    # the deleted fallback used to handle.
    #
    # QUERY COST: two instant gauge reads per evaluation, no range selector, so
    # `window_s` takes the file minimum (same as W14; #2650 does not apply).
    w15 = {
      title    = "W15 A router's websocket is stale or down"
      expr     = "((max by (router_id) (ws_health_age_seconds{env=\"prod\"}) > bool 300) + (max by (router_id) (ws_health_age_seconds{env=\"prod\"}) < bool 0))"
      window_s = 300
      # gt = 0 against a sum of two `bool` comparisons: 1 when the link is stale
      # or the sentinel is absent, 0 otherwise. Boolean test — tune `for`, not this.
      gt      = 0
      for     = "30m"
      paused  = false
      summary = "Router {{ $labels.router_id }} has had no live websocket to the API for ~35 minutes (its ws-health sentinel is stale past 300s, or absent entirely). Since #2736 the websocket is the ONLY policy and telemetry transport: this router is still ENFORCING its last on-disk snapshot, so blocking has not stopped, but it is receiving no policy updates and reporting no usage or connection events, and it will stay that way until the socket comes back. This alert exists because #2736 deleted the HTTP snapshot-poll fallback that used to absorb exactly this state. WHY IT CAN BE TRUSTED: the value rides the agent's metrics push, which deliberately stayed on HTTP, so it is still arriving while the socket is down. FIRST: check router_ws_connections_active and the 'ws health sentinel age' panel on the router-ws-transport dashboard to see whether the server ever had the channel. THEN on the box: logread | grep wifihaven-ws (TLS failure, connect timeout, a NAT/CGNAT rebind that killed the socket without a close handshake) and /etc/init.d/wifihaven status to confirm the sidecar is actually running. A -1 age means the sidecar cleared the sentinel on a clean disconnect; a large positive age means it holds the socket but the heartbeat pong is not landing (the #2731 shape). If instead EVERY router fires at once, suspect the API's /api/router/ws endpoint or the ingress, not the fleet."
    }

    # W16 (#2785) — the agent's cooperative loop STALLED. This is the state the
    # 2026-09-13 incident was in for 4m11s, and the reason it reached us as "my
    # child cannot open LEGO Builder" instead of as an alert: nothing about it
    # was visible off the device. The agent's on_tick loop is single-fibered and
    # drives BOTH the ws pushed-policy apply and the usage/event reporting path,
    # so while it is blocked the router enforces stale policy AND goes silent —
    # with the process alive, the websocket up, and W15 perfectly happy. That is
    # precisely the gap W15 cannot see, which is why this is its own rule rather
    # than a widened one.
    #
    # WHY A RATE AND NOT A GAUGE. `agent_tick_stall_total` is a counter the
    # agent increments once per on_tick entry whose gap from the previous entry
    # exceeded the router's tick_stall_threshold (30 s by default, against a 1 s
    # idle heartbeat). There is no "currently stalled" gauge to read, and there
    # could not be: a blocked loop is by definition not updating anything. The
    # counter is the after-the-fact trace, pushed on the next metrics cycle.
    #
    # THRESHOLD 0 (any stall at all), for = 15m. Steady state MUST be zero: a
    # healthy agent's ticks are one second apart and nothing in the loop is
    # allowed to hold it for thirty — the step budget above it is 15 s. The calibration is honest about its
    # window: this series does not exist yet, it ships with #2785, so there is
    # no history to fit against. What we DO have is its predecessor.
    # `usage_window_stall_total` — the #2024 detector, which observes the same
    # failure one hop later — ran at 48/day on the prod family router, dead flat
    # across all 14 days of retention, one increment every 30 minutes: the
    # unsliced eb_refresh sweep #2785 bounds. So the pre-fix rate of the thing
    # this rule watches was ~2/hour on the affected router and 0 on every other,
    # and post-fix it should be 0 everywhere. `for = 15m` at a 60 s evaluation
    # interval means a single isolated stall (an unusually slow apply, a router
    # under memory pressure) resolves before it notifies, while anything
    # recurring holds the condition true and fires.
    #
    # WHAT IT DOES NOT COVER, so absence is not read as health: a stall long
    # enough to swallow the metrics push itself delays the counter reaching us
    # rather than losing it (the registry is cumulative and never reset on
    # failure), but an agent that dies outright stops pushing and lands in
    # no_data → OK. That residual is the same one W14/W15 record and is not
    # closed here.
    #
    # QUERY COST: one 15 m rate over a low-cardinality counter, so `window_s`
    # covers the range selector.
    w16 = {
      title    = "W16 A router agent's tick loop is stalling"
      expr     = "sum by (router_id) (rate(agent_tick_stall_total{env=\"prod\"}[15m]))"
      window_s = 900
      gt       = 0
      for      = "15m"
      paused   = false
      summary  = "Router {{ $labels.router_id }} keeps stalling its agent tick loop: on_tick has gone more than 30s between entries against a 1s heartbeat, repeatedly, for at least the last 15 minutes. That loop is single-fibered and runs BOTH the websocket pushed-policy apply and the usage/event reporting path, so for the length of each stall this router is enforcing the snapshot it applied BEFORE the operator's last change, and is reporting no usage and no connection events. It will look healthy everywhere else: the process is up, the websocket is live, and W15 will not fire. This is the 2026-09-13 shape, where a granted time extension took 4m11s to reach the device. FIRST: the 'Which step blocked the tick' panel on the router-fleet dashboard — agent_slow_step_total{step} names the offender out of ws_apply / block_page_token / blocklist_refresh / eb_refresh / usage_report / metrics_push. If it is eb_refresh, check the sweep-size panel: that sweep re-resolves every member host of every subscribed blocklist and is sliced (eb_refresh_slice_seconds) rather than cheap. If it is usage_report, the step is the WHOLE once-a-minute usage flush (nft counter read, report build, post, counter reset): check how many counters that router is folding and whether the report build is resolving hostnames against one parse of the dns-tail cache (#2796: re-parsing it per counter cost 27.5s a flush on the family router). If it is one of the three curl steps, an upstream is sitting at its timeout bound — check http_connect_timeout / http_max_time on the box and whether that router's WAN is flapping (logread | grep udhcpc). If it is step=other, an agent call site used a name outside tick_guard.STEPS, which is a bug in itself. If NO step is attributed, the time went somewhere this instrumentation does not cover yet, and that is worth an issue of its own. Corroborate against usage_window_stall_total on the same router: it observes the same failure one hop later, so the two should move together."
    }
    # W17 (#2843) — a writer is bypassing DeviceAssignment.assign. The standing
    # drift check on every per-household reevaluate tick repairs any device whose
    # devices.profile_id disagrees with its open device_profile_assignments row
    # and counts each repair. A repair is expected only while an old API image
    # overlaps a deploy (Render runs both briefly), which the `for` rides out; a
    # rate that persists past that means current code writes the column
    # without history. The 5 m window with a 30 m `for` means a repair has to
    # recur through half an hour; one isolated repair drops out of the window
    # after 5 m and never fires. The counter is written (+0) on every tick, so
    # the series exists from the first tick and the first repair after a
    # restart is visible to increase().
    #
    # QUERY COST: one 5 m increase over a single unlabelled counter.
    w17 = {
      title    = "W17 Device assignment drift keeps being repaired"
      expr     = "sum(increase(device_assignment_drift_repaired_total{env=\"prod\"}[5m]))"
      window_s = 300
      gt       = 0
      for      = "30m"
      paused   = false
      summary  = "The #2843 drift check has kept repairing device profile assignments for at least 30 minutes, with a repair in every 5-minute window: something is writing devices.profile_id without going through DeviceAssignment.assign, so those devices' usage history is being attributed by a record the repair has to reconstruct at tick granularity. FIRST: grep the API log for 'device assignment drift repaired', which names the household and the device count per tick. If it started at a deploy and is still firing, the new image has a writer that bypasses the primitive: check the 'Device Profile Writer Check' CI job on the deployed commit and any statement that builds the devices write from fragments, which that text scan cannot see. If no deploy is in flight, look for a manual SQL session or script writing devices.profile_id on prod. The repair itself is safe to leave running while you look; it never loses an assignment, it only moves the transition to the tick instant. Dashboard: data-quality-ingest, 'Device assignment drift repaired' panels."
    }

    # W18/W19 (#2936) — the weekly-budget settle path (#2932, design
    # docs/design/weekly-limits-and-app-groups.md §6.4, §11). Both read
    # `budget_usage_settle_total{outcome}`, incremented per settled past day read in
    # TimeStatusService.priorDays: `hit` when the settled row is usable, `refill` when the day
    # is computed live and written back, `error` when that refill fails.
    #
    # W18 THRESHOLD, from the source and not from prod history: the series was not on prod when
    # this was written (a 6 h query on 2026-10-26 returned nothing), so there is no history to
    # fit against. A refill is expected once per (household, day) when a day first becomes
    # settleable (SettleDelay = 2 x TimeUsedRollupJob.Interval = 30 min after the day ends), and
    # up to six per household after an edit that invalidates the week (a settings save, an
    # assignment or attachment change, an app-template sync). The rollup job's settle pass runs
    # every 15 min, so that is the longest a refill should wait for the job, and every read
    # between the invalidation and the next tick that misses a row also refills it. Hits, by
    # contrast, accrue on every snapshot build and every /api/time/status read of every prior day
    # of the week, and on the rollup job's own settle pass, which calls settleWeek (and so
    # priorDays) for every household on every 15 min tick. So in steady state refills are a small fraction of reads, and a sustained high
    # FRACTION means rows are not staying settled (the write-back is failing quietly, or
    # something keeps invalidating, or the settle pass is not running). A fraction is used rather
    # than an absolute rate because the household count is not a metric.
    # The expression fires when refills are more than 20% of settled-day reads over 1 h AND there
    # were more than 12 refills in that hour (two households' full-week invalidations, so a quiet
    # fleet cannot trip the ratio on a handful of reads). `for = 3h` rides out a one-off
    # invalidation burst and the 15 min settle tick. The `and` returns nothing when either side is
    # false, which no_data_state = OK reads as healthy; the value that does come back is the
    # ratio, always above the gt = 0 of the condition.
    w18 = {
      title    = "W18 Weekly-budget settle is not keeping up"
      expr     = "(sum(increase(budget_usage_settle_total{env=\"prod\",outcome=\"refill\"}[1h])) / sum(increase(budget_usage_settle_total{env=\"prod\"}[1h]))) > 0.2 and sum(increase(budget_usage_settle_total{env=\"prod\",outcome=\"refill\"}[1h])) > 12"
      window_s = 3600
      gt       = 0
      for      = "3h"
      paused   = false
      summary  = "More than 20% of settled-day budget reads have been refills (computed live and written back) for 3 hours, with more than 12 in the last hour. Past days should be read as hits after they settle, so rows are not staying settled. Weekly and group budget enforcement still works because a refill returns the same figure. Each read now pays a live per-day computation, and DB load grows with it. FIRST: the 'Weekly budgets: settled-day reads by outcome' panel on the rollup-health dashboard. If errors are also non-zero, see W19. If refills line up with a deploy or with settings or profile edits, it is invalidation churn and should settle on its own. Otherwise check that the rollup job is ticking (rollup-health) and grep the API log for 'settled usage: not settling' (a write-back skipped because the day's definition changed meanwhile), 'time_used_daily tick skipped household' and 'rollup time_used_daily tick ok'."
    }
    # W19 THRESHOLD: any `error` at all, sustained. An error is a refill whose live computation or
    # write-back failed (a DB error or timeout), which fails that week read, and with it the
    # snapshot and /api/time/status for that household. Steady state is zero. A 10 min increase
    # with a 15 min `for` means a lone error drops out of the window before it notifies, while
    # errors recurring through 15 minutes hold the condition true and fire.
    w19 = {
      title    = "W19 Weekly-budget settled-day reads are erroring"
      expr     = "sum(increase(budget_usage_settle_total{env=\"prod\",outcome=\"error\"}[10m]))"
      window_s = 600
      gt       = 0
      for      = "15m"
      paused   = false
      summary  = "Settled-day budget reads have been failing for at least 15 minutes (budget_usage_settle_total outcome=error). Each error is a failed live computation or write-back of a past day's usage. It fails that household's week read, and with it the snapshot and time-status for the week. FIRST: grep the API log for 'time_used_daily tick skipped household' and the exception around it, and check db-health for timeouts or connection exhaustion; the 'Weekly budgets: settled-day reads by outcome' panel on the rollup-health dashboard shows when it started."
    }

    # W20 (#2978) — a bundled remote blocklist's upstream answers with a 4xx that retrying will
    # not fix. A failed fetch keeps the existing rows and logs a WARN, which is the right answer
    # to a flaky upstream and the wrong one to a source that is gone: urlhaus retired its
    # hostfile with a 410 and the `malware` list went stale for weeks behind that WARN.
    # `blocklist_fetch_total{outcome="gone"}` counts 404/410/401/403-class answers only (408, 429
    # and 5xx count as `error`). It is compared as a LEVEL, not a rate: the fetch runs at API
    # startup and on an admin refresh, so there is no steady stream for rate() to see, and the
    # counter resets on restart, which is when the fix (a new URL) arrives. An absent series is
    # healthy (no_data_state = OK). An admin refresh that later succeeds does not clear it until
    # the next restart, which a fix needs anyway.
    #
    # QUERY COST: one instant read of a low-cardinality counter (one series per bundled list).
    w20 = {
      title    = "W20 A bundled blocklist's upstream is gone"
      expr     = "max by (blocklist_id) (blocklist_fetch_total{env=\"prod\",outcome=\"gone\"})"
      window_s = 300
      gt       = 0
      for      = "5m"
      paused   = false
      summary  = "Blocklist {{ $labels.blocklist_id }} cannot be refreshed: its upstream URL answers with a 4xx (404/410/401/403), so the API is serving the rows it seeded earlier and will keep doing so. This is a configuration problem, not a flaky network: the source was retired or now requires credentials. FIRST: grep the API log (Loki: {service=\"wifihaven-api\", env=\"production\"} |= \"failed to fetch bundled blocklist\") for the URL and status, then check that URL with curl. The URL lives in api/resources/blocklists/<blocklist_id>.yml. Dashboard: enforcement, 'Bundled blocklist fetches by outcome (#2978)'."
    }

    # W21 (#3024) — the nightly off-box prod Postgres backup has stopped landing.
    # deploy/operator-prod/backup.sh writes this textfile gauge only after the
    # dump is uploaded to R2 and listed there; Alloy on the home server ships it.
    # 30h = one missed nightly run plus slack for the 10-minute randomized delay.
    # No-data (before cutover, while env="home", or before the first backup)
    # stays OK; the external uptime check C9 covers the box being down.
    w21 = {
      title    = "W21 Prod backup is stale"
      expr     = "time() - max(wifihaven_backup_last_success_timestamp_seconds{env=\"prod\"})"
      window_s = 300
      gt       = 108000
      for      = "10m"
      paused   = false
      summary  = "No prod Postgres dump has reached the R2 bucket in over 30 hours (#3024). The off-box copy is the only recovery path for the home-server DB. FIRST: on the server, `systemctl status wifihaven-backup.service` and `journalctl -u wifihaven-backup.service -n 100`. Common causes: R2 token expired or revoked, .env missing a WIFIHAVEN_BACKUP_* key (backup.sh lists them), disk full under /var/tmp, Postgres down. Dashboard: API health, 'Prod backup age'."
    }

    # W22 (#3024) — the weekly restore check has stopped passing. backup.sh
    # records the backup success BEFORE the Sunday restore check, so a dump that
    # uploads but won't restore keeps W21 quiet; this catches it. 8 days = one
    # missed weekly check plus a day of slack.
    w22 = {
      title    = "W22 Prod restore check is stale"
      expr     = "time() - max(wifihaven_backup_last_restore_check_success_timestamp_seconds{env=\"prod\"})"
      window_s = 300
      gt       = 691200
      for      = "10m"
      paused   = false
      summary  = "No prod dump has been restored successfully into a scratch DB in over 8 days (#3024). Backups may still be landing (W21 is about uploads only), but nobody has proved they restore. FIRST: on the server, `journalctl -u wifihaven-backup.service --since -8d | grep -i restore` for the failing Sunday run; then run `./backup.sh --restore-check` by hand. A Flyway-head mismatch means the dump came from a different DB or the restore stopped early. Dashboard: API health, 'Prod backup age'."
    }
  }
}

resource "grafana_rule_group" "warning" {
  name             = "wifihaven-warning"
  folder_uid       = grafana_folder.alerts.uid
  interval_seconds = 60

  dynamic "rule" {
    for_each = local.warning_rules
    content {
      name      = rule.value.title
      condition = "C"
      for       = rule.value.for
      is_paused = rule.value.paused

      # A never-incremented counter is absent, not zero — absence is healthy,
      # so no-data must resolve OK rather than fire. Genuine eval errors surface
      # as Error in Grafana (visible) without notifying as the alert.
      no_data_state  = "OK"
      exec_err_state = "Error"

      labels = {
        severity = "warning"
        env      = "prod"
      }

      annotations = {
        summary = rule.value.summary
      }

      # Node A: instant Prometheus query.
      data {
        ref_id = "A"
        relative_time_range {
          from = rule.value.window_s
          to   = 0
        }
        datasource_uid = var.prometheus_datasource_uid
        model = jsonencode({
          refId         = "A"
          datasource    = { type = "prometheus", uid = var.prometheus_datasource_uid }
          editorMode    = "code"
          expr          = rule.value.expr
          instant       = true
          range         = false
          intervalMs    = 1000
          maxDataPoints = 43200
        })
      }

      # Node C: threshold expression over A (the rule condition). Fires when the
      # last value of A is greater than the design threshold.
      data {
        ref_id = "C"
        relative_time_range {
          from = rule.value.window_s
          to   = 0
        }
        datasource_uid = "__expr__"
        model = jsonencode({
          refId      = "C"
          datasource = { type = "__expr__", uid = "__expr__" }
          type       = "threshold"
          expression = "A"
          conditions = [{
            type      = "query"
            evaluator = { type = "gt", params = [rule.value.gt] }
            operator  = { type = "and" }
            query     = { params = ["C"] }
            reducer   = { type = "last", params = [] }
          }]
        })
      }
    }
  }
}
