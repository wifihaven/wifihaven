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

### 1. Reconfirmed LEGO watch-items — still below the bar

`lego.yml`'s own comment already lists `identity.lego.com`, `avatar.lego.com`
and `play.lego.com` as watch-items ("still very low volume ... re-check next
pass if volume grows"). This pass's 7-day `orphanHosts` sweep:

| host | days seen | total proportionalSeconds | total presenceSeconds |
|---|---|---|---|
| identity.lego.com | 2 of 7 | 809 | 510 |
| external.bilbo.lego.com | 2 of 7 | 766 | 300 |
| smartplay.lego.com | 1 of 7 | 60 | 90 |

`identity.lego.com` resolves on Cloudflare (104.18.0-1.73) and 307-redirects
(login flow). `external.bilbo.lego.com` resolves to AWS IPs
(52.29.112.253/18.185.245.71) and answers `{"detail":"Not Found"}` at the
root — an internal LEGO API/config service ("bilbo" reads as an internal
codename), same shape as the already-excluded `prod.lake-router.legogroup.io`
(analytics/infra, not content). `smartplay.lego.com` is new this pass, seen
once, 1 minute. None of the three cleared 2+ days of real recurrence at a
volume that would justify a template or host-set addition (contrast
`kids.lego.com`'s graduation last pass at 2 of 7 days but ~200s+/day on its
busier days). Left as watch-items again; re-check next pass.

`cs.analytics.lego.com` (743s/2 days) and `www.lego.com` /
`assets.lego.com` (both reconfirmed recurring, 2 days each) are unchanged
from prior passes' dispositions: analytics and shop-CDN collateral
respectively, already documented in `lego.yml`'s own comment. No action.

### 2. Minecraft's PlayFab backend — checked, skipped

`playfab.com` (80.7 MB / 3 hits, 30d) and `playfabapi.com` (19.0 MB / 16
hits) surfaced near the top of the byte-ranked sweep, entirely on Kid
Laptop and the Chromebook. Minecraft Bedrock uses Microsoft PlayFab
(title ID `20CA2`) as its backend for catalog/marketplace content and player
services — a real, plausible host-set gap in the already-templated
`minecraft.yml`, which has no PlayFab hosts.

Checked before adding anything, per the Follett Azure Front Door lesson
(#3010): `20ca2.playfabapi.com` resolves through
`mainp-alpha-byagfybsgkckb8aj.b01.azurefd.net` to `150.171.109.226`. A
**fabricated** title ID (`6195.playfabapi.com`, `titleid.playfabapi.com`)
resolves through the **identical** Azure Front Door backend name to the same
/32-ish pool (`150.171.109.225/227`) — confirming this is PlayFab's shared,
generic API gateway, not infra dedicated to Minecraft's title. Per the
Follett precedent, a project/title-specific hostname disambiguates the
*tenant at the application layer*, not the *address pool* underneath it; any
other PlayFab-powered game resolves through the same shared Front Door pool.
That is Class-1 shared-platform risk, the disqualifying kind (any unrelated
business can be a PlayFab tenant), not the ordinary accepted Class-2
CDN-edge sharing.

Separately, `content1/content2.prod.catalog.playfab.com` (the 80.7 MB
transfer) sit on Akamai's shared edge (`23.222.27.x`,
`*.akamaized.net`/`a*.dscd.akamai.net`) under PlayFab's own dedicated
hostnames — ordinary Class-2, not itself disqualifying — but time-weighted
volume settles it either way: the same cluster shows only **108 proportional
seconds across the whole week** in the `orphanHosts` sweep (`20ca2.
playfabapi.com`, 108s/100 presence-seconds, one day). The 80.7 MB / 3-hit
byte spike is a one-time bulk content/marketplace-catalog download, not
sustained engagement — the same bytes-without-time-weighted-shape pattern
the Scholastic Book Clubs precedent (#2740) and the SVVSD byte-vs-time check
(#3015) already established. Skip: generic shared-platform risk on the
title-API host, and not enough sustained volume to justify the exposure of
adding the Akamai catalog hosts to `minecraft.yml` on their own. Watch if
volume grows.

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
  flags) — "anon" naming + negligible volume reads as a third-party
  tracking/fingerprinting beacon; too thin to be worth a blocklist entry on
  its own and out of scope for this pass (ads.yml is the separate weekly
  blocklist-pass's territory per the #3019 note). Flagged here for that pass.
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

No PR against `app_templates/` or `blocklists/` this pass. Per the skill's
mandatory Step 6, this pass's learnings (the PlayFab/Azure-Front-Door check,
the title-tag false-positive trap recurring on a THIRD brand, and the
reconfirmed LEGO watch-items) are appended to `SKILL.md` in a skill-only PR.
