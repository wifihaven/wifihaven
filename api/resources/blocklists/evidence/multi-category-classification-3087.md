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

## Added

| Apex | List | Bytes | Hits | Observed host(s) | Resolution | Verdict |
|---|---|---|---|---|---|---|
| dsp-se.com | ads | 186,770 | 10 | track.dsp-se.com, static.dsp-se.com | 35.208.75.45, 34.111.60.239 — disjoint from the 142.250.x/172.217.x/173.194.x blocks google.com/gstatic.com themselves answer on, i.e. a GCP customer-LB range, not Google's shared GFE pool | ADD — self-descriptive "DSP" name, registered 2026-12-03 (26 days old), privacy-redacted JP registrant, dedicated GCP compute, absent from ads-extended |
| playhive.com | games | — | — | nethernet.playhive.com (The Hive — Minecraft Bedrock minigame network) | CNAME → ember.hivebedrock.cloud, 109.224.231.202 — dedicated | ADD with RESIDUAL RISK — the only observed host is dedicated, but the bare apex itself (never observed) resolves to Cloudflare (104.21.72.240/172.67.155.232); same shape as the standing `loudecho.ai` entry (#2918) |

`dsp-se.com`'s bare apex does not resolve; no residual risk to flag there.

## Held out — shared infra, no path to a clean add

| Apex | Category sweep | Observed/checked host | Resolution | Reason |
|---|---|---|---|---|
| quantummetric.com | ads (`metric`) | cdn.quantummetric.com (directly observed) | 104.20.36.39 / 172.66.150.204 | Cloudflare (ingest./ingesteu. hosts are clean dedicated GCP, but the observed cdn. host poisons the apex) |
| dotmetrics.net | ads (`metric`) | uk-script.dotmetrics.net (directly observed) | CNAME → CloudFront (d1gzewjq6luteh.cloudfront.net) | CloudFront |
| petametrics.com | ads (`metric`) | unknown — 3 hits/167,590 bytes in recent-apexes, zero `/api/logs` rows over 90 days (#2823 surface disagreement); no host-level attribution possible | bare apex → 7 rotating AWS addresses in 16.15.0.0/21 + 52.219.x, tagged `S3` in `ip-ranges.json` (a shared object-storage endpoint pool); cdn. → Cloudflare (104.20.33.202/172.66.169.96); api./query./query1./query-us-east1. → dedicated GCP | Held out: both the bare apex (shared S3 pool) and its `cdn.` sibling are on shared infra, and with the observed hits unattributed there is no confirmed-dedicated host to add on. Externally corroborated as real tracking infra (listed at the apex + 4 subdomains in ads-extended, the #2503 tie-breaker precedent) but that doesn't resolve which host is safe. |
| terafab.ai | ai (`.ai` sweep) | terafab.ai (bare apex is the only observed host) | 172.67.129.98 / 104.21.1.136 | Cloudflare — apex itself is CDN-fronted, and it's also the one actually observed |
| arkhitek.ai | ai (`.ai` sweep) | cdn.arkhitek.ai (directly observed) | CNAME → DigitalOcean Spaces CDN, resolves Cloudflare (104.18.42.227 / 172.64.145.29) | Cloudflare + DO Spaces (both shared multi-tenant) |
| ac-players.com | games (`play` sweep) | www.ac-players.com (directly observed) | CNAME → Azure Front Door (afd-ac-acplayers-prod-...azurefd.net) | Azure Front Door |

Note on `playhive.com` vs this table: an unobserved CDN answer on the bare
apex is treated identically to one on any other sibling (`cdn.`/`static.`)
— it's a RESIDUAL RISK note on the add, not grounds to skip, per Step 2.3
as written and the standing `loudecho.ai` precedent. A first draft of this
pass invented a stricter "apex is special" rule and wrongly skipped
`playhive.com` on it; independent review caught that the rule has no basis
in how enforcement actually works (nftset only arms on a name a device
actually queries, apex or subdomain alike) and that it was applied
inconsistently against `petametrics.com` in the same draft. Fixed by
reverting to the uniform rule; see the SKILL.md Step 2.3 diff.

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

- **ads**: 1 addition (`dsp-se.com`); `quantummetric.com`, `dotmetrics.net`,
  `petametrics.com` held out (shared infra, no clean host to add on);
  `ad-score.com`, `infmmtag.com`, `syncingbridge.com`, `adaraanalytics.com`
  held out (unconfirmed identity).
- **adult**: no gaps. Keyword sweep (`porn`, `xxx`, `cam`, `xvideo`,
  `onlyfans`) over the uncovered apex list found nothing new.
- **ai**: no gaps. `terafab.ai`/`arkhitek.ai` held out (CDN-fronted); all
  other `.ai`/AI-shaped candidates were already standing holds re-confirmed
  in #3081 three days ago (`eightfold.ai`, `opencode.ai`, `ivy.ai`,
  `verisoul.ai`, `securiti.ai`, `devin.ai`, `trinitymedia.ai`, `mgln.ai`,
  `jetbrains.ai`, `dxtech.ai`, `wknd.ai`).
- **gambling**: no gaps. `betgenius.com` remains held out per #3081
  (Akamai + collateral risk).
- **games**: 1 addition (`playhive.com`, with a RESIDUAL RISK note).
  `abi-games.com`/`abigames.com.vn` remain held out per #3081
  (Cloudflare). `playfab.com`/`playfabapi.com` dual-use SDK;
  `ac-players.com` CDN-fronted; `arcadeitalia.net`/`milehigharcade.com`
  out of category scope.
- **social-media**: no gaps. `freshchat.com` is a false positive
  (customer-support chat widget, not a social network).
