# App-catalog pass — 2026-12-07 (#3028)

## Method

- `GET /api/devices`: kid-managed devices are profiles 5 (Arduino Nano R4,
  Arduino UNO R4, Quintus Chromebook, Quintus iPad), 6 (Prima iPad), 7
  (Octavius iPad), plus `ca:ef:a1:72:6a:a3` "Kid Laptop" (`profileId: null`,
  per the #2998 precedent).
- Step 0: `recent-apexes?windowDays=30&limit=500` pulled sequentially for
  Quintus Chromebook, Quintus iPad, Prima iPad, Octavius iPad, Kid Laptop.
  Aggregated by apex across devices: 150 ranked by bytes.
- Step 1: `usage-by-app?from=<day>&to=<day>` pulled sequentially, one day
  per request, for profiles 5/6/7 over the trailing 7 days
  (2026-12-01..2026-12-07, 7 days × 3 profiles = 21 calls). `/api/health`
  checked `{"status":"ok"}` before the sweep and stayed healthy throughout.

## Byte-ranked sweep (Step 0) — top ~150 apexes by aggregate bytes

Dominated by already-templated apps (`lego.com`, `arduino.cc`, `jetbrains.com`,
`minecraft-services.net`/`xboxlive.com`, `khanacademy.org`/`kastatic.org`,
`readingeggs.com`, `i-ready.com`, `codehs.com`, `1password.com`,
`rebrickable.com`, `blocksi.net`), Google/Apple platform infra
(`apple.com`, `googlevideo.com`, `aaplimg.com`, `google.com`,
`googleusercontent.com`, `gstatic.com`, `icloud.com`/`icloud-content.com`,
`googleapis.com`, `akamai.net`/`akamaized.net`, `ytimg.com`, `apple.news`),
ad/analytics (`doubleclick.net`, `googletagmanager.com`,
`app-analytics-services.com`, `app-ads-services.com`, `app-measurement.com`,
`nr-data.net`, `quantummetric.com`), shared corporate infra
(`githubusercontent.com`, `pythonhosted.org`, `microsoft.com`, `office.net`,
`azure.com`, `cloudflare.com`), and known LEGO corporate-analytics exclusion
(`sentry.thelegogroup.com`/`cs.analytics.lego.com`, reconfirmed per #2490).
`svvsd.org` traffic (14.4 MB/104 hits) is the already-decided ClassLink/
Infinite Campus split (#2962/#2943) — no change this week. `mouldkingcorp.com`
(Shopify-origin, #2774) — skip. No new byte-ranked candidate cleared the bar.

## Time-weighted sweep (Step 1) — orphanHosts, profiles 5/6/7, 2026-12-01..07

Top of the list is the usual Google/Apple/Microsoft platform infra
(`lh3.googleusercontent.com`, `ssl.gstatic.com`, `play.googleapis.com`,
`oauth2.googleapis.com`, Apple's `init-p01md.apple.com`/`wps.apple.com`,
LEGO's `cs.analytics.lego.com`/`sentry.thelegogroup.com`) and ad-tech
(`googleads.g.doubleclick.net`, `bat.bing.com`, `skan.singular.net`,
`mproxy.banner.linksynergy.com`). One genuine finding:

**Microsoft Rewards / Bing app host-set gap.** `microsoft-rewards.yml`
(merged this same week, #3027, as a single-host AI-category sign-in carve-out
for `ms-sso.copilot.microsoft.com`) is a narrow allow carve-out, not a usage
bucket — but the Bing app's own search + Rewards surface, which drives this
household's traffic through that same physical app, had no template of its
own at all. Aggregate proportional seconds over the week, concentrated on
Octavius's iPad (profile 7):

| host | proportionalSeconds | presenceSeconds |
|---|---:|---:|
| www.bing.com | 3560 | 2750 |
| rewards.bing.com | 2466 | 1790 |
| th.bing.com | 1845 | 1520 |
| r.bing.com | 1145 | 840 |
| gateway.bingviz.microsoftapp.net | 1027 | 690 |
| c.bing.com | 934 | 680 |
| 4.bing.com | 506 | 460 |
| bat.bing.com | 333 | 300 |
| platform.bing.com | 221 | 120 |
| bingapiauth.sapphire.microsoftapp.net | 220 | 220 |
| bingclientmsa.sapphire.microsoftapp.net | 173 | 180 |
| bingapp.microsoft.com | 121 | 90 |
| tse4.mm.bing.net | 60 | 50 |
| bingtravelms.azureedge.net | 60 | 50 |
| bing.com (bare) | 41 | 50 |
| www2.bing.com | 10 | 30 |

Total ≈ 212 proportional minutes / 7 days — sustained, repeated engagement
(search-for-points), not a one-off ping; `recent-apexes` on Octavius's iPad
confirms the same subdomain set at 307 hits / 132 MB over 30 days.

### Classification and verification

- **Cert check (Step 2's verification block):** `www.bing.com` and
  `rewards.bing.com` both presented genuine Microsoft-issued TLS certs
  (`O=Microsoft Corporation`, Microsoft TLS CA), not our own block page —
  confirmed real, reachable, not something we're dropping.
- **DNS resolution — two different CDN pools, not one.** First draft of
  this pass's write-up claimed every `bing.com` host landed in Microsoft's
  own `150.171.0.0/16`. That is wrong for three of them, caught by
  independent review:
  - `www.bing.com`, `th.bing.com`, `r.bing.com` resolve through
    `edgekey.net` → `akamaiedge.net` — Akamai's own multi-tenant edge
    (`23.45.123.x` / `23.211.124.x` on 2026-12-07), a genuine third-party
    shared CDN. Accepted anyway: README Class 2 (a branded host on a shared
    CDN carrying the app's real dedicated bytes — same disposition as
    `kastatic.org`/`jtvnw.net` elsewhere in the catalog), not stripped,
    because these three ARE the search surface.
  - `rewards.bing.com`, `c.bing.com`, `4.bing.com`, `platform.bing.com`,
    `www2.bing.com`, `tse4.mm.bing.net` resolve through
    `trafficmanager.net` → `ax-msedge.net`, landing on `150.171.0.0/16`
    (Microsoft Corporation per whois) — Bing/MSN's own edge, not shared
    with arbitrary third parties.
  - `gateway.bingviz.microsoftapp.net`, `bingapiauth.sapphire.
    microsoftapp.net`, `bingclientmsa.sapphire.microsoftapp.net`,
    `bingapp.microsoft.com` CNAME through Azure Front Door (`*.azurefd.net`)
    to `150.171.109.x` — still inside the same Microsoft `/16`, but Azure
    Front Door is itself a multi-tenant product open to any Azure customer,
    so these four are `shared_hosts:`, not `hosts:`.
- `bat.bing.com` is Bing Ads / UET conversion tracking — excluded as
  ad-tech, same disposition as `doubleclick.net`/`googletagmanager.com`
  elsewhere in the catalog.
- `bingtravelms.azureedge.net` (travel widget, ~50s/week) is bare
  `azureedge.net` with no Microsoft-branded hostname of its own — generic
  multi-tenant Azure CDN, excluded for negligible volume relative to the
  collateral.
- Bare `bing.com` apex (41s/week) excluded — negligible traffic, and
  including it would widen the suffix match to any future Bing subdomain
  rather than the ones actually observed.

### Decision: a separate template, not an extension of microsoft-rewards.yml

**First draft of this pass folded the above host-set into
`microsoft-rewards.yml` itself, reasoning it was one physical Bing app.
Independent review caught a real behavior change that draft never
disclosed**: `microsoft-rewards.yml` exists so an operator can set it to
Allowed and carve exactly `ms-sso.copilot.microsoft.com` past an AI-category
block — its own header says "not a usage bucket" and that widening the host
set "would only widen the carve." But `exempt_from_daily` defaults TRUE
(`V28__apps.sql:36`), and an Allowed app's hosts (and a TimeLimited app's
under-cap hosts) carve into `extraAllowed`, which beats Paused / Schedule /
daily-limit blocks (`ProfileAppDispositions.scala`). Folding general Bing
search into that template would have meant: the moment an operator sets
`microsoft-rewards` to Allowed for its documented sign-in purpose, general
Bing search becomes unblockable during every other block type AND exempt
from the daily cap — silently, with no mention in the PR.

**Fix: kept `microsoft-rewards.yml` exactly as merged in #3027 (single host,
no shared_hosts), and shipped the Bing search + Rewards surface as a new,
separate template (`bing.yml`)** that an operator independently assigns
Allowed / TimeLimited / Blocked, same as any other app. The two templates
share no hosts (`bing.yml` does not include `ms-sso.copilot.microsoft.com`,
since Copilot sign-in is unrelated to search/Rewards).

## Conclusion

One new app template (`bing`), no change to `microsoft-rewards`, no
blocklist entry. Shipped as a regular app-catalog-pass PR referencing #3028.
