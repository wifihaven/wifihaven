# App-catalog pass — 2026-12-14 (#3046)

## Method

- `GET /api/devices`: kid-managed devices are profile 5 (Arduino Nano R4,
  Arduino UNO R4, Quintus Chromebook, Quintus iPad), profile 6 (Prima iPad),
  profile 7 (Octavius iPad), plus `ca:ef:a1:72:6a:a3` "Kid Laptop"
  (`profileId: null`, per the #2998 precedent).
- Step 0: `recent-apexes?windowDays=30&limit=500` pulled sequentially for
  all 7 devices. The two Arduino boards returned zero items (expected — no
  web browsing). One call (Kid Laptop) hit `Recv failure: Connection reset
  by peer`; `/api/health` was confirmed `{"status":"ok"}` immediately after
  and the single call retried cleanly, so no broader retry of the sweep was
  needed. Aggregated by apex across the 5 devices with traffic: 150 ranked
  by bytes.
- Step 1: `usage-by-app?from=<day>&to=<day>` pulled sequentially, one day
  per request, for profiles 5/6/7 over 5 sampled days
  (2026-12-09, 10, 11, 12, 13 — 5 days × 3 profiles = 15 calls).

## Byte-ranked sweep (Step 0) — top ~150 apexes by aggregate bytes

Dominated by Google/Apple platform infra (`apple.com`, `googlevideo.com`,
`aaplimg.com`, `google.com`, `cdn-apple.com`, `googleapis.com`,
`googleusercontent.com`, `gstatic.com`, `icloud.com`/`icloud-content.com`,
`mzstatic.com`, `akamai.net`/`akamaized.net`, `apple.news`), already-templated
apps (`lego.com`, `bing.com`, `arduino.cc`, `youtube.com`, `khanacademy.org`/
`kastatic.org`, `readingeggs.com`, `codehs.com`, `1password.com`,
`rebrickable.com`, `blocksi.net`, `minecraft-services.net`/`xboxlive.com`/
`playfab.com`/`playfabapi.com`, `microsoft.com`/`microsoftapp.net`),
ad/analytics (`googletagmanager.com`, `doubleclick.net`,
`app-analytics-services.com`, `app-ads-services.com`, `app-measurement.com`,
`nr-data.net`, `flashtalking.com`), and the already-decided `svvsd.org`
watch item (unchanged). One genuine gap: **`etsy.com` / `etsystatic.com`**
(196MB combined bytes, 563 hits, across Octavius iPad and Kid Laptop) — see
below.

Two weak/thin candidates stayed watch-items, no change from prior passes:
`skyboxct.com` (1.95MB/7 hits, no resolvable subdomains, previously
reconfirmed as a watch item at #3015) and a newly-seen opaque
`d1gkhpwbn29okr.cloudfront.net` (one profile/one day, 475 proportional
seconds; direct fetch returns a bare CloudFront 403 "Request blocked" with
no identifying content) — single data point, not enough to act on.
`bronze.systems` (1.18MB/7 hits) reconfirmed as the already-classified
Tutela telemetry SDK (#3019).

## Time-weighted sweep (Step 1) — orphanHosts, profiles 5/6/7, 2026-12-09..13

Top of the list: `bat.bing.com` (3,290s — Bing Ads tracking beacon, skip),
then **`www.etsy.com` (2,839s) and its two CDN hosts `i.etsystatic.com`
(661s)/`v.etsystatic.com` (429s)** — the pass's one finding. Everything else
is the usual Google (`www.google.com`, `googleads.g.doubleclick.net`,
`ssl.gstatic.com`, `accounts.google.com`, `analytics.google.com`,
`play.googleapis.com`, `calendar.google.com`, `docs.google.com`,
`mail.google.com`, etc.) and Apple (`api.apple-cloudkit.com`,
`is1-ssl.mzstatic.com`, `www.apple.com`) platform infra, ad/consent/analytics
SDKs (`siteintercept.qualtrics.com`, `transcend-cdn.com`, `js.sentry-cdn.com`,
`pubads.g.doubleclick.net`, `pagead2.googlesyndication.com`,
`servedby.flashtalking.com`, `odm.app-ads-services.com`,
`ep1.adtrafficquality.google`, `cdp.cloud.unity3d.com`), and
**Klarna** (`js.klarna.com` 956s, `x.klarnacdn.net` 240s,
`na.klarnaevt.com` 120s) — checkout-widget collateral from this same Etsy
browsing, not a separate app. Already-decided assessment-vendor watch items
(`download.testnav.com`, `cdn-download-prod.drcedirect.com`) reconfirmed,
no change.

## Disposition: Etsy — new app template

**New app template** (`etsy.yml`) — a brand-specific marketplace a kid
actually browses, worth its own time budget. `www.etsy.com` cleared the
engagement bar decisively: 1,130 proportional seconds / 1,050 presence
seconds on 2026-12-10 alone for profile 7 — essentially one unbroken ~19min
session, not incidental.

Verification performed (per Step 2's "Verifying a candidate" checklist, all
as of 2026-12-14):

- Cert check: `www.etsy.com` presents `CN=*.etsystatic.com`, issued by
  GlobalSign — a real cert, not our `block.wifihaven.local` self-signed one.
  Control (`example.com`) presented its own correct cert from the same
  machine.
- Body check: `curl -sk https://www.etsy.com` returned no
  `block.wifihaven.local` / `/blocked?host=` marker; title was
  `<title>etsy.com`.
- `dig +short` on each observed/candidate host:
  - `www.etsy.com` → `zone1.www.etsy.com` → `h3.etsy.map.fastly.net` →
    `199.232.67.52` (Fastly shared anycast).
  - `i.etsystatic.com` → `...-sbd.edgesuite.net` → `a520.b.akamai.net` →
    `23.45.123.{164,211}` (Akamai shared edge) at the time of this pass's
    first check. **Re-checked during PR review and it had moved to Fastly**
    (`h3.etsy.map.fastly.net`, same as `www.etsy.com`) — Etsy multi-CDNs
    this name, consistent with the standing "a `dig` snapshot is a SAMPLE,
    not the host's IP set" lesson (#2762). Either way it's the same Class 2
    shared-edge trade; `etsy.yml`'s comment says so rather than naming one
    CDN.
  - `v.etsystatic.com` → `...-sbd.edgekey.net` → `e90671.b.akamaiedge.net` →
    `23.194.127.{167,183}` (Akamai shared edge, different distribution).
  - `dm.etsy.com` → `dualstack.etsy.map.fastly.net` → `199.232.65.224`
    (Fastly). A direct `curl` returns a 404 with no Etsy content and a
    `server: cloudflare` header — but the `via: 1.1 varnish` and
    `x-served-by: cache-den-…` headers on the same response show Fastly
    actually served it (caught on review); `server: cloudflare` is just a
    misleading/wrong header value, not a second CDN in the chain. Either
    way it served nothing Etsy-branded and carried **zero**
    `proportionalSeconds` in the Step 1 sweep. Excluded from the host-set.
  - Bare `etsy.com` apex → Fastly `151.101.x.224` (shared anycast, not used
    for browsing anyway — `www.` is what the traffic hits).
  - `blog.etsy.com` → bare GCP IP `35.202.41.84` (no Etsy-specific
    signature).
  - `help.etsy.com` → `etsy.zendesk.com` (Zendesk, third-party support
    platform).
  - `status.etsy.com` / `support.etsy.com` → bare GCP IP
    `35.190.25.237` (shared, no Etsy-specific signature).
  - `careers.etsy.com` → `d1g615iw6byw0o.cloudfront.net` →
    `99.84.118.{33,84,104,73}` — the **exact flagged shared CloudFront
    `/24`** that `arduino.yml`/`instructables.yml` already document and
    exclude bare apexes over.
  - Bare `etsystatic.com` apex → no answer (NXDOMAIN/empty).
  - Per the codehs.com/canva.com precedent (#2955), this is conclusive:
    listing either bare apex would suffix-match Zendesk, bare GCP infra, and
    the already-flagged CloudFront `/24` alongside the real content. The
    host-set lists the three observed subdomains only.
- Favicon: `https://icons.duckduckgo.com/ip3/etsy.com.ico` → HTTP 200 (real
  icon, not the generic-domain placeholder).
- `#1983` overlap grep: `grep -ril etsy api/resources/` found no existing
  reference anywhere in the repo (app_templates or blocklists) before this
  PR.

Klarna hosts were deliberately left out of `etsy.yml` — they're a
third-party checkout-widget SDK encountered because of this browsing, not
Etsy's own content, consistent with the existing ads.yml/blocklist-pass
division of labor for payment/ad SDKs observed in an app-catalog traffic
pull.
