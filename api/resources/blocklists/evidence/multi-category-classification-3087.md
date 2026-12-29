# Weekly blocklist pass — 2026-12-29 (#3087)

30-day `recent-apexes` sweep across all 37 prod devices (1,463 distinct
apexes), plus `/api/logs` keyword sweeps across ads, adult, ai, gambling,
games and social-media, and a re-check of every existing RESIDUAL RISK
entry in `ads.yml`/`ai.yml`. Only 3 days since the prior pass (#3081,
2026-12-25), so most candidates here were already fully triaged there —
noted per candidate below rather than re-researched from scratch.

## RESIDUAL RISK watchlist re-check (Step 2.4) — no change

Only 3 days since #3081 ran this same check, so a shorter 72-hour window
was used here (rather than the usual 90-day `hours=2160`) — sufficient to
catch anything that changed since, without re-scanning ground #3081 already
covered.

| Entry | Flagged sibling | Observed this pass (72h window)? |
|---|---|---|
| wisprflow.ai | www./bare apex (Webflow) | No — zero rows |
| stickyadstv.com | cdn.stickyadstv.com (CloudFront) | No — only `ads.stickyadstv.com` |
| playablefactory.app | cdn.playablefactory.app (CloudFront) | No — zero rows |
| cadent.com | www.cadent.com (Webflow) | No — zero rows |

## Added to ads.yml

| Apex | Bytes | Hits | Observed hosts | Resolution | Verdict |
|---|---|---|---|---|---|
| dsp-se.com | 186,770 | 10 | track.dsp-se.com, static.dsp-se.com | 35.208.75.45, 34.111.60.239 — disjoint from the 142.250.x/172.217.x/173.194.x blocks google.com/gstatic.com themselves answer on, i.e. a GCP customer-LB range, not Google's shared GFE pool | ADD — self-descriptive "DSP" name, registered 2026-12-03 (26 days old), privacy-redacted JP registrant, dedicated GCP compute, absent from ads-extended |
| petametrics.com | 167,590 | 3 (recent-apexes only — zero `/api/logs` rows over 90 days, the #2823 surface-disagreement pattern; host-level attribution unknown) | api./cdn./query./query1./query-us-east1. (all five listed in the ads-extended feed, none directly observed in our own traffic) | api./query./query1./query-us-east1. → dedicated GCP (35.190.x/35.197.x/35.201.x/35.230.x); cdn. → Cloudflare (104.20.33.202/172.66.169.96) | ADD with RESIDUAL RISK — ads-extended feed corroboration (#2503 precedent) plus dedicated hosting on 4 of 5 known subdomains; `cdn.` was never observed in our traffic, so per Step 2.3 this is an unobserved-sibling CDN answer (flag, don't skip), not an observed-host one |

`dsp-se.com`'s bare apex does not resolve; no residual risk to flag there.

## Held out — CDN/shared-infra skip (unconditional per #2823)

| Apex | Category sweep | Observed/checked host | Resolution | Skip reason |
|---|---|---|---|---|
| quantummetric.com | ads (`metric`) | cdn.quantummetric.com (directly observed) | 104.20.36.39 / 172.66.150.204 | Cloudflare (ingest./ingesteu. hosts are clean dedicated GCP, but the observed cdn. host poisons the apex) |
| dotmetrics.net | ads (`metric`) | uk-script.dotmetrics.net (directly observed) | CNAME → CloudFront (d1gzewjq6luteh.cloudfront.net) | CloudFront |
| terafab.ai | ai (`.ai` sweep) | terafab.ai (bare apex is the only observed host) | 172.67.129.98 / 104.21.1.136 | Cloudflare — apex itself is CDN-fronted, and it's also the one actually observed |
| arkhitek.ai | ai (`.ai` sweep) | cdn.arkhitek.ai (directly observed) | CNAME → DigitalOcean Spaces CDN, resolves Cloudflare (104.18.42.227 / 172.64.145.29) | Cloudflare + DO Spaces (both shared multi-tenant) |
| ac-players.com | games (`play` sweep) | www.ac-players.com (directly observed) | CNAME → Azure Front Door (afd-ac-acplayers-prod-...azurefd.net) | Azure Front Door |
| playhive.com | games (`play` sweep) | playhive.com (bare apex — never itself observed; the observed host, `nethernet.playhive.com`, is clean, on dedicated `hivebedrock.cloud` infra) | 104.21.72.240 / 172.67.155.232 | Cloudflare. Per the amended Step 2.3 rule (this pass), a CDN answer on the bare apex is an unconditional skip even when the apex itself was never the observed host — the curated entry IS the apex, so this is an immediate risk, not a speculative one the way a `cdn.`/`static.` sibling's unobserved CDN answer would be (contrast with `petametrics.com` above). |

`quantummetric.com`'s/`dotmetrics.net`'s/`arkhitek.ai`'s/`ac-players.com`'s
skip reasons differ from `petametrics.com`'s/`playhive.com`'s in one
respect worth being explicit about: the first four were disqualified by a
host **actually observed** in our own traffic answering on a shared CDN —
the strongest form of the rule. `playhive.com` is disqualified on the
*apex itself* resolving to a CDN regardless of observation (the amended
rule above). `petametrics.com` is the one case this pass that is **not**
disqualified: its CDN-fronted host (`cdn.`) is a sibling, not the apex,
and was never observed in our traffic at all — so it's added with the
risk flagged, not skipped.

## Held out — unconfirmed identity, no new evidence to reverse any standing hold

`ad-score.com` (standing since #2742 — ≥3 unrelated companies share the
name), `infmmtag.com` (standing since #2807, re-confirmed again in #3081),
`syncingbridge.com` (standing since #2836), `adaraanalytics.com` — new
this pass: a websearch for the real Adara (travel intent-data company,
now part of RateGain) found Adara's own blog states its only official
domains are `adara.com` and `rategain.com`; `adaraanalytics.com` is not
one of them, so the name match is not ownership confirmation. Only 1 hit
observed (`tag.adaraanalytics.com`, GCP-hosted). Held out unverified
rather than added on name resemblance alone.

## Held out — out of category scope (not CDN-related)

`playfab.com` / `playfabapi.com` (Microsoft Azure PlayFab — a
backend-as-a-service SDK embedded by many unrelated game studios, same
dual-use class as Unity3D; blocking it would break arbitrary third-party
games' save/matchmaking, not just one title), `arcadeitalia.net` (a MAME
ROM-metadata/scraper reference site for arcade-cabinet hobbyists — an
informational database, not a game itself or a platform to play games
on), `milehigharcade.com` (a Denver-area physical arcade-machine rental
business's own marketing site — no online game content at all),
`freshchat.com` (Freshworks' embeddable customer-support live-chat
widget, matched the social-media `chat` keyword sweep — not a social
network; same content-collateral/widget class as other embedded SaaS
tools).

## False positives, no action

`paperlesspost.com` (matched `ssp` inside "paperle**ssp**ost"),
`petapixel.com` (photography news site, matched `pixel`),
`myfitnesspal.com` (fitness app), `sacredheartboulder.org` (parish
website, no relevant substring match), `synctrack.io` (legitimate
Shopify order-tracking SaaS, standing #2816 learning), `data4game.com`
(9,458 bytes / 2 hits, no public footprint — same as #3081's finding).

## Dual-use, standing skip (reconfirmed, no new reasoning)

`app-analytics-services.com`, `google-analytics.com`,
`googleadservices.com`, `hs-analytics.net`, `bounceexchange.com`,
`ebayadservices.com`, `merchant-center-analytics.goog` — all previously
classified dual-use/CDN-fronted standing skips, re-confirmed.
`doubleclick.net`, `bttrack.com`, `desync.com` remain correctly absent
per the standing #2601/#3031/#2918 decisions — not re-added (`bttrack.com`
and `desync.com` are explicitly documented in `ads.yml`'s own comment
history as a removal and a held-out BT-tracker decoy, respectively).

## Category results

- **ads**: 2 additions (`dsp-se.com`; `petametrics.com` with a RESIDUAL
  RISK note on its `cdn.` sibling); `quantummetric.com`, `dotmetrics.net`
  held out (CDN-fronted on the observed host); `ad-score.com`,
  `infmmtag.com`, `syncingbridge.com`, `adaraanalytics.com` held out
  (unconfirmed identity).
- **adult**: no gaps. Keyword sweep (`porn`, `xxx`, `cam`, `xvideo`,
  `onlyfans`) over the uncovered apex list found nothing new.
- **ai**: no gaps. `terafab.ai`/`arkhitek.ai` held out (CDN-fronted); all
  other `.ai`/AI-shaped candidates were already standing holds re-confirmed
  in #3081 three days ago (`eightfold.ai`, `opencode.ai`, `ivy.ai`,
  `verisoul.ai`, `securiti.ai`, `devin.ai`, `trinitymedia.ai`, `mgln.ai`,
  `jetbrains.ai`, `dxtech.ai`, `wknd.ai`).
- **gambling**: no gaps. `betgenius.com` remains held out per #3081
  (Akamai + collateral risk).
- **games**: no gaps. `abi-games.com`/`abigames.com.vn` remain held out
  per #3081 (Cloudflare). `playfab.com`/`playfabapi.com` dual-use SDK;
  `ac-players.com`/`playhive.com` CDN-fronted; `arcadeitalia.net`/
  `milehigharcade.com` out of category scope.
- **social-media**: no gaps. `freshchat.com` is a false positive
  (customer-support chat widget, not a social network).
