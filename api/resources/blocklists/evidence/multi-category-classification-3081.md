# Weekly blocklist pass — 2026-12-25 (#3081)

30-day `recent-apexes` sweep across all 36 prod devices (1,266 distinct
apexes), plus `/api/logs` keyword sweeps across ads, adult, ai, gambling,
games and social-media, and a re-check of every existing RESIDUAL RISK
entry in `ads.yml`/`ai.yml`.

## RESIDUAL RISK watchlist re-check (Step 2.4) — no change

| Entry | Flagged sibling | Observed this pass? |
|---|---|---|
| loudecho.ai | bare apex (Cloudflare) | No — zero rows in `/api/logs?domain=loudecho` |
| stickyadstv.com | cdn.stickyadstv.com (CloudFront) | No — only `ads.stickyadstv.com` (79 hits) |
| playablefactory.app | cdn.playablefactory.app (CloudFront) | No — only `logger2.playablefactory.app` (2 hits) |
| cadent.com | www.cadent.com (Webflow) | No — only `*.ssp.cadent.com` (2 hits) |
| wisprflow.ai | www./bare apex (Webflow) | No — zero rows this window |

## Added to ads.yml

| Apex | Bytes | Hits | Observed host | Resolution | Verdict |
|---|---|---|---|---|---|
| driftpixel.live | 7,533 | 2 | sync.driftpixel.live | Direct A record → Leaseweb USA dedicated address (69.147.224.24) | ADD — "sync." cookie-sync prefix + "pixel" name, dedicated hosting, absent from ads-extended |

No confirmed company identity for `driftpixel.live` (no company page found
via websearch, whois registrant unavailable), but added per the established
inhousedsp.com (#2212) / progrtblive.com (#2759) precedent: a maximally
self-descriptive ad-infra name plus the "sync." cookie-sync subdomain
signal (#2599), dedicated (non-CDN) hosting, and absence from the
StevenBlack `ads-extended` feed is sufficient without a named company
behind it. Unobserved usual siblings checked: the bare apex, `www.`,
`cdn.` and `static.` all fail to resolve — no residual risk to flag.

## Held out — standing hold-out, no new evidence to reverse it

`infmmtag.com` was investigated again this pass (same self-descriptive
"tag" name signal, 56,045 bytes / 2 hits, observed host
`s.upd.infmmtag.com` CNAMEs to `s.admthop.com`, which resolves to a
cluster of plain AWS EC2 addresses — confirmed via the AWS ip-ranges.json
service field, all tagged `AMAZON`, none `CLOUDFRONT`, the #2918
ranges-file technique — dedicated compute, not a shared CDN edge).
**But #2807 already held this exact apex out** ("low traffic (4–25 hits
each), no confirmed company identity") and per the #2742 rule a standing
hold-out needs a *named-source* identification to reverse, not the same
category of circumstantial signal that failed to confirm it the first
time. `admthop.com`'s own DNS also chains to `servify.castify.media` and
`srt.incrementxserv.com` — a cluster of ad-serving-shaped sibling names —
but that is corroborating at best, not an independent source naming who
runs `infmmtag.com`. Stays held out for a future pass with a named
source. (Caught by independent PR review before merge — the first draft
of this PR added it without noting the reversal.)

## Held out — CDN/shared-infra skip (unconditional per #2823)

| Apex | Category sweep | Observed host | Resolution | Skip reason |
|---|---|---|---|---|
| paypal-ads.com | ads | cdn.paypal-ads.com | CNAME → paypal-dynamic.map.fastly.net (151.101.x.x) | Fastly shared anycast |
| pointblanktrack.com | ads | cloudrun.pointblanktrack.com | CNAME → ghs4.googlehosted.com (142.250.138.121); bare apex on CloudFront (99.84.x) | Google GHS shared pool + CloudFront |
| betgenius.com | gambling | gsm-adverts.betstream.betgenius.com | CNAME → betstream.betgenius.com.edgekey.net → akamaiedge.net | Akamai EdgeSuite shared CDN |
| abi-games.com | games | cdn-antfood(-shop).abi-games.com | 104.21.49.175 / 172.67.191.129 | Cloudflare |
| abigames.com.vn | games | config.abigames.com.vn | 104.21.95.86 / 172.67.170.59 | Cloudflare |

`betgenius.com` (Genius Sports' betting-data subsidiary) is additionally a
content-collateral risk even setting the CDN issue aside: its "betstream"
infra is embedded in general sports-media sites for live odds widgets, not
exclusively gambling destinations — same class as `target-video.com`.

## Held out — B2B/dev-tool, out of ai.yml's consumer-product scope

`verisoul.ai` (fraud/fake-account detection SaaS), `securiti.ai` (data
privacy/security platform, now owned by Veeam), `opencode.ai`/`jetbrains.ai`/
`devin.ai`/`ollama.com` (developer coding tools, per the standing #2729
exclusion). None read as ad-tech either.

Re-confirmed, already fully triaged in prior passes (no re-litigation):
`eightfold.ai`, `ivy.ai`, `mgln.ai`, `wknd.ai`, `trinitymedia.ai` (#3000
learning).

## Held out — unconfirmed identity, too obscure to add

`media-lab.ai` (conflicting identity signals — ZoomInfo ties the domain to
one company, CB Insights describes an unrelated German marketing agency),
`data4game.com` (9,458 bytes / 2 hits, no public footprint), `copilot.com`
(40 bytes / 1 hit — noise).

## False positives, no action

`instagram.com`/`cdninstagram.com` (Meta's own apps, already curated under
social-media, not ads), `petapixel.com` (photography news site, matched
`pixel` substring), `twitchy.com` (Salem Media's conservative news
aggregator, matched `twitch` substring — not the Twitch streaming
platform), `twitteracquisitionlitigation.com` (X Corp legal-notice page,
not a social product), `hard-rock-hotel-casino-punta-cana.getoaky.com`
(hotel booking page, matched `casino` substring).

## Dual-use, standing skip (reconfirmed, no new reasoning)

`google-analytics.com`, `googleadservices.com`, `googletagservices.com`,
`googletagmanager.com`, `app-ads-services.com`, `app-analytics-services.com`,
`merchant-center-analytics.goog` (all Google-operated shared product
infra), `hs-analytics.net` (HubSpot), `zetaglobal.io`, `datagrail.io`
(consent-management SaaS), `siteimproveanalytics.com`, `synctrack.io`
(legitimate Shopify order-tracking SaaS, #2816 learning). `doubleclick.net`
and `bttrack.com` remain correctly absent per the standing #2601/#3031
pinned-absent decisions — not re-added.

## Category results

- **ads**: 1 addition (above); `infmmtag.com` stays held out (standing #2807 decision, no new evidence to reverse it).
- **adult**: no gaps. `/api/logs` keyword sweeps (`porn`, `cam`, `xxx`,
  `xvideo`, `onlyfans`) over the trailing 30 days found only
  `www.myfreecams.com` (already curated) and unrelated false positives
  (school/ski-cam/news sites matching `cam`).
- **ai**: no gaps — all `.ai`/AI-product-shaped candidates were either
  already curated, B2B/dev-tool out of scope, or previously triaged.
  `deepseek`/`mistral` keyword sweeps returned zero hits.
- **gambling**: no gaps. `betrivers.com` already curated; `betgenius.com`
  held out (Akamai + collateral); `casino`/`poker` keyword sweeps found
  only the hotel false positive.
- **games**: no gaps. Both new game-studio candidates are Cloudflare-fronted.
- **social-media**: no gaps — the category is thoroughly covered; every
  keyword-sweep hit was already curated or a false positive.
