# App-catalog pass — 2026-12-28 (#3085)

## Method

- Logged into prod (`https://api.wifihaven.net`) with the admin credential
  from local memory.
- `GET /api/devices` + `GET /api/profiles`: kid profiles are 5 (Quintus), 6
  (Prima), 7 (Octavius). Kid-profile devices: Arduino Nano R4 / Arduino Uno Q
  / Arduino UNO R4 (profile 5, IoT microcontrollers — no browser traffic),
  Quintus Chromebook, Quintus iPad (profile 5), Prima iPad (profile 6),
  Octavius iPad (profile 7). Also pulled "Kid Laptop" (profileId `null`, per
  the #2998 precedent) — its top apexes were all platform infra or
  already-templated brands, nothing new.
- `recent-apexes?windowDays=30&limit=500` per device, run **sequentially**
  (no `&`, no parallel fan-out) per the #2965 incident note.
- `usage-by-app?from=<day>&to=<day>` for profiles 5/6/7, one day at a time,
  sequentially, for the last 7 days (2026-12-22 .. 2026-12-28). Checked
  `/api/health` before/after; no 502s this run.

## Outcome: clean no-op — no new app, no new host-set gap, no blocklist entry

Every apex in the top of the 30d byte-ranked sweep, and every host in the 7d
time-weighted `orphanHosts` sweep across all three kid profiles, mapped to
one of: platform infra (Apple/Google/Microsoft/Cloudflare/Akamai/CloudFront
edges), ad-tech/RTB, analytics/telemetry SaaS (New Relic, Quantum Metric,
Adobe, Sentry, Braze, Qualtrics, Speedcurve, Medallia, Singular, 6sense,
Datadog), standardized-testing vendors (Pearson TestNav, DRC eDirect — #2908
skip class), already-templated apps, or an apex already explicitly
dispositioned (watch-item or excluded-with-reason) in an existing template's
own comment. Three items worth recording in detail:

### 1. Reconfirmed `identity.lego.com`, plus two genuinely NEW watch-items

`lego.yml`'s own comment already lists `identity.lego.com`, `avatar.lego.com`
and `play.lego.com` as watch-items ("still very low volume ... re-check next
pass if volume grows"). `external.bilbo.lego.com` and `smartplay.lego.com`
are NOT in that list — they're new candidates this pass found, not a
mismatch with it. This pass's 7-day `orphanHosts` sweep:

| host | days seen | total proportionalSeconds | total presenceSeconds |
|---|---|---|---|
| identity.lego.com (already a named watch-item) | 2 of 7 | 809 | 510 |
| external.bilbo.lego.com (new this pass) | 2 of 7 | 766 | 300 |
| smartplay.lego.com (new this pass) | 1 of 7 | 60 | 90 |

`identity.lego.com` resolves on Cloudflare (104.18.0-1.73) and 307-redirects
(login flow) — unchanged disposition. `external.bilbo.lego.com` resolves to
AWS IPs (52.29.112.253/18.185.245.71) and answers `{"detail":"Not Found"}` at
the root — an internal LEGO API/config service ("bilbo" reads as an internal
codename), same shape as the already-excluded `prod.lake-router.legogroup.io`
(analytics/infra, not content). `smartplay.lego.com` was seen once, 1 minute,
not yet investigated past the DNS hit. None of the three cleared 2+ days of
real recurrence at a volume that would justify a template or host-set
addition (contrast `kids.lego.com`'s graduation last pass at 2 of 7 days but
~200s+/day on its busier days). Added `external.bilbo.lego.com` and
`smartplay.lego.com` to `lego.yml`'s own watch-item comment (next to the
existing three) so a future pass finds them as a standing item rather than
re-discovering them from scratch; re-check next pass.

`cs.analytics.lego.com` (743s/2 days) and `www.lego.com` /
`assets.lego.com` (both reconfirmed recurring, 2 days each) are unchanged
from prior passes' dispositions: analytics and shop-CDN collateral
respectively, already documented in `lego.yml`'s own comment. No action.

### 2. Minecraft's PlayFab backend — already excluded by `minecraft.yml`, reconfirmed

`playfab.com` (80.7 MB / 3 hits, 30d) and `playfabapi.com` (19.0 MB / 16
hits) surfaced near the top of the byte-ranked sweep, entirely on Kid
Laptop and the Chromebook, and looked at first like a plausible
`minecraft.yml` host-set gap. **It isn't an open question — `minecraft.yml`
already excludes `playfabapi.com` by name**, added at #2962 alongside
`minecrafteduservices.com`: "Not added from that article: `playfabapi.com`
(PlayFab, a Microsoft game backend used by many unrelated games)." That
comment also already documents that the template's OWN kept hosts
(`login.minecrafteduservices.com`, and by the same Front Door pool
`minecraft.net`/`api.minecraftservices.com`) sit on the identical
`150.171.109.x` Azure Front Door range — so the pool itself isn't what
disqualifies `playfabapi.com`; **the actual, already-stated reason is that
the hostname is shared with other, unrelated games**, not that it sits on a
shared IP range (the app's own hosts do too).

What this pass added to that existing call: confirming it by resolving a
**fabricated** title ID (`6195.playfabapi.com`, `titleid.playfabapi.com`)
through `mainp-alpha-byagfybsgkckb8aj.b01.azurefd.net` — the **identical**
Azure Front Door backend name the real `20ca2.playfabapi.com` (Minecraft's
own title ID) resolves through, both landing in `150.171.109.225-227`. That
shows the title ID disambiguates the tenant at the application layer only;
any other PlayFab-powered game resolves through the same backend name. It's
the Follett `*.azurefd.net` class (#3010) applied to a tenant-ID-shaped
hostname, offered as corroboration of the existing `minecraft.yml`
rationale, not as a new finding.

Independently of the shared-hostname question, `content1/content2.prod.
catalog.playfab.com` (the 80.7 MB transfer) sit on Akamai's shared edge
(`23.222.27.x`, `*.akamaized.net`/`a*.dscd.akamai.net`) under PlayFab's own
dedicated hostnames, and the cluster's time-weighted volume is thin either
way: only **108 proportional seconds across the whole week** in the
`orphanHosts` sweep (`20ca2.playfabapi.com`, 108s/100 presence-seconds, one
day). The 80.7 MB / 3-hit byte spike is a one-time bulk
content/marketplace-catalog download, not sustained engagement — the same
bytes-without-time-weighted-shape pattern the Scholastic Book Clubs
precedent (#2740) and the SVVSD byte-vs-time check (#3015) already
established. No action: `minecraft.yml`'s existing exclusion stands, and
volume wouldn't justify revisiting it regardless.

### 3. One furniture-shopping false lead, caught by title check before it went anywhere

`koala.com` (`us.koala.com`, ~11.9 MB / 2 hits across 2 days, 1 hit each) was
the kind of thin, name-ambiguous cluster worth a title check before writing
anything about it. A naive `grep -o '<title>...</title>'` matched SVG payment
icon labels first (`<title id="pi-amazon">Amazon</title>`, etc — the exact
#3019 Codecademy trap), which would have read as nonsense. The real
`<meta property="og:title">` settles it: "Koala Sofa Beds - Fast & Flexible
Delivery" — an adult furniture e-commerce site, almost certainly a parent's
tab on a shared device. Skip; not a kid app.

### Other low-signal items checked and dispositioned, no action

- `one.one` (`one.one.one.one`, Cloudflare's 1.1.1.1 connectivity-check
  endpoint) — platform infra, skip.
- `anon1.gt162037.com` / `anon2.gt162037.com` (32s/60s each, resolving into
  the same `13.226.251.x` CloudFront /24 the #3019 GeeksforGeeks entry
  flags) — already a named UNVERIFIED watch-item in `ads.yml` (`:275`,
  `:368`), which explicitly says "do NOT re-classify from the name alone
  next pass; verify." Not re-classified here from the "anon" naming for
  that reason; out of scope for this pass regardless (ads.yml is the
  separate weekly blocklist-pass's territory). Left for that pass's own
  verification step.
- `imago.cz` (`img.imago.cz`, 1 hit) and `halloween.com`
  (`images.halloween.com`, 1 hit) — single-hit incidental page loads, below
  the engagement bar.
- `jetbrains.com` (96 KB / 36 hits) and `zoom.us` (138 KB / 11 hits) — both
  already templated (`jetbrains.yml`, `zoom.yml`); this week's volume is
  routine ongoing use, no new subdomain gap found.
- `prod.rewardsplatform.microsoft.com` (521s/1 day in the orphan sweep) —
  resolves through `rewardsplatform...b01.azurefd.net`, the same generic
  Azure Front Door shared-platform class as the PlayFab host above. Low
  volume (under 9 min/week), skip rather than add to `bing.yml` or
  `microsoft-rewards.yml`.

## Conclusion

No PR against `app_templates/` or `blocklists/` this pass (the `lego.yml`
comment update recording two new watch-items is the one exception — no
host-set change). Per the skill's mandatory Step 6, this pass's learnings
(checking an existing template's own exclusion before writing up a
"finding" against it, not re-classifying an already-flagged UNVERIFIED host
from its name, and the title-tag false-positive trap recurring on a second
brand) are appended to `SKILL.md` in this PR.
