# Multi-category blocklist pass — #3031 (2026-12-08)

30-day prod `recent-apexes` pull across all 32 devices (1,897 distinct apexes
observed), keyword-swept locally against all six curated categories (ads,
adult, ai, gambling, games, social-media), plus a short, foreground
`/api/logs` keyword check for the categories most prone to the
`recent-apexes` byte-floor truncation (ads, adult). Also re-checked the
RESIDUAL RISK watchlist across `ads.yml`/`ai.yml` for materialized collateral.

**Operational note on `/api/logs`:** the full serial keyword-sweep procedure
in the skill (11 ads keywords x up to 6 pages, `hours=720`) did not complete
in a reasonable time in this environment — two attempts hung indefinitely on
what should have been a fast, local `cat` of a cached token, with no curl
process visible as the actual bottleneck; both were killed rather than
diagnosed further. Fell back to (a) the free, already-pulled `recent-apexes`
ranked list for the primary category sweep, and (b) a handful of short,
single-page, `hours=168` foreground `/api/logs` queries for the adult
category specifically, since that's the category with the most severe
documented byte-floor blind spot (#2823). This likely under-covers low-byte
ads/tracker traffic relative to a full keyword sweep; a future pass with a
healthier `/api/logs` round-trip should run the full sweep.

## Residual-risk watchlist re-check

Re-queried `/api/logs` for each apex on the watchlist (`bttrack.com`,
`loudecho.ai`, `stickyadstv.com`, `playablefactory.app`, `cadent.com`,
`wisprflow.ai`):

- **`bttrack.com`'s flagged sibling materialized.** `cdn.bttrack.com` is now
  observed in prod traffic (previously neither `cdn.` nor `video.` had ever
  been seen) and CNAMEs onto shared Akamai EdgeSuite edges
  (`cdn.bttrack.com.edgesuite.net` → `a1093.dscb.akamai.net`,
  `23.45.123.142`/`.204`) — exactly the collateral the entry's own RESIDUAL
  RISK note (#2911) flagged as the removal trigger. **Removed `bttrack.com`
  from `ads.yml`** and pinned its absence in `BundledBlocklistsSpec` (the
  `ebayadservices.com` precedent, #2816), removing the stale presence pin
  from #2911 in the same change.
- The other five residual-risk siblings have not materialized: `loudecho.ai`
  (zero hits on either observed host this pass), `stickyadstv.com`
  (`ads.stickyadstv.com` still the only observed host),
  `playablefactory.app` (`play.playablefactory.com`/
  `playablefactory.b-cdn.net` observed — different apex and a different CDN
  than the flagged `cdn.playablefactory.app`, not a materialization),
  `cadent.com` (`pcs.ssp.cadent.com` observed, not the flagged `www.`),
  `wisprflow.ai` (`api.wisprflow.ai` still the observed host; `inference.
  wisprflow.com` is a different apex entirely, not the flagged `www.`/bare
  `wisprflow.ai`). No action on these five.

## Additions

- **ads.yml: `gssprt.jp`** — Geniee, Inc. (TYO:6562), a Tokyo ad-tech
  company whose core business is the Geniee SSP (RTB-based; ~29% of the
  Japanese SSP market per a 2019 Deloitte Tohmatsu MIC Research Institute
  estimate, per company IR materials). 340B / 2 hits. Observed host
  `cs.gssprt.jp` (a cookie-sync endpoint — the "cs" prefix matches the
  standard ad-sync naming convention) CNAMEs to `common-jp.genieesspv.jp`,
  resolving to dedicated `GENIEE-NET` addresses (203.137.133.36-40,
  confirmed via whois) — not a shared CDN pool, clears the #2823 rule.
- **ads.yml: `bluexad.ai`** — BlueX (the company's own domain is
  `bluexad.ai`), an AI-native mobile-app ad exchange/SDK that grew out of
  Domob's mobile ad network, Singapore-based under BlueFocus Communication
  Group (confirmed via the company's own "About BlueX" page and a
  third-party ad-tech directory profile). 17,144B / 1 hit. Another instance
  of the recurring ads-wearing-a-`.ai`-TLD trap (`axon.ai`/`vdo.ai`/
  `mediayo.ai`/`trygravity.ai`/`koah.ai` class) — correctly filed in
  `ads.yml`, not `ai.yml`, despite the `.ai` TLD and despite surfacing via
  the `ai`-category keyword sweep. Observed host `adx-track.bluexad.ai`
  resolves (direct A record, no CNAME) to `43.166.159.29`, a non-portable
  allocation to Aceville Pte. Ltd — Tencent Cloud's Singapore contracting
  entity for its international cloud services (AS132203, abuse contact
  `qcloud_net_duty@tencent.com`). This is the same "dedicated Tencent Cloud
  compute address" class the `adxflyer.com`/`nexverse.ai` precedent
  (`ads.yml`) already treats as clean, not the "Tencent Cloud CDN-fronted"
  skip class (`admbucket.com`, same precedent) — no CNAME onto any Tencent
  CDN product, just a direct address in Tencent's cloud IP space.
- **adult.yml: `myfreecams.com`** — a major, well-known adult webcam site,
  not previously curated. 30-day traffic surfaced it only via the `/api/logs`
  "cam" keyword check (absent from the `recent-apexes` top-500-by-bytes pull
  on every device, consistent with the #2823 byte-floor blind spot). Only
  observed host is `www.myfreecams.com`, which CNAMEs to
  `myfreecams.com.edge.your.org` → `163.237.254.73`; the bare apex resolves
  separately (no CNAME) to `163.237.254.146`. Both addresses are a dedicated
  Redwood Network Design block, not a shared CDN pool (no Cloudflare/
  CloudFront/Akamai/Fastly/GFE match), clearing the #2823 rule. The
  unobserved `cdn.` sibling does not resolve at all (NXDOMAIN) — no residual
  risk to note.

## Held out — already investigated in a prior pass, re-confirmed only

Re-surfaced in this pass's local keyword sweep; checked against the current
`.yml` files and `evidence/*.md` history before any fresh research, per the
#2756 lesson. No new action:

- `cam4tracking.com` (adult/ads keyword match) — CloudFront-fronted
  `track.cam4tracking.com`, standing #2823/#2816 exclusion.
- `desync.com` (ads `track` substring) — confirmed BitTorrent tracker
  (`exodus.desync.com`), standing #2792 exclusion.
- `gamebassadors.network`, `gd.games`, `xboxlive.com` (games keyword
  matches) — standing #3017/#2952/#2957 CDN-fronted or unconfirmed
  exclusions.
- `lazybumblebee.com` (social-media keyword match) — standing multi-pass
  rejection (unrelated lifestyle blog), re-confirmed #2756.
- `dxtech.ai`, `kapa.ai`, `trinitymedia.ai`, `mgln.ai`, `wknd.ai`,
  `grok-sandbox.com`, `learnings.ai` (ai keyword matches) — standing
  #2792/#2729/#2957/#3017 B2B-scope, dual-use-widget, or unconfirmed-identity
  exclusions. `grok-sandbox.com` is already pinned absent in
  `BundledBlocklistsSpec` (#3000/#3017).

## Held out — new this pass, structurally disqualified or unconfirmed

- `twitteracquisitionlitigation.com` (social-media keyword match on
  "twitter") — a securities-litigation notice site about the Musk/Twitter
  acquisition, not a social platform. Not a gap in any category; no action.
- `twitchy.com` (games keyword match on "twitch") — a political news/opinion
  site unrelated to the Twitch gaming platform. No action.
- `hotpads.com` (ads keyword match on "...hotp-ads...") — Zillow's real-estate
  rental-listing site. No action.
- `trackjs.com` (ads `track` keyword match) — a legitimate JS
  error-monitoring SaaS (same dual-use class as `sentry.io`/`bugsnag.com`).
  Held out, not added.
- `abi-games.com`, `abigames.com.vn` (games keyword matches) — observed
  hosts (`cdn-antfood.abi-games.com`, `config.abigames.com.vn`) both resolve
  onto Cloudflare (104.21.x/172.67.x). CDN-fronted, held out per the #2823
  rule regardless of identity (not independently pursued given the structural
  disqualification).
- `data4game.com` (games keyword match) — self-descriptive
  `playableads.data4game.com` subdomain reads as ad-tech (playable ads for
  games), not a games-category candidate, but the observed host resolves
  onto Akamai (whois netname `AKAMAI`) — CDN-fronted, held out either way.
- `laptrackit.com`, `plusoneads.com` (ads keyword matches) — observed hosts
  resolve onto Cloudflare (172.66.x/172.67.x/104.21.x). Held out per the
  #2823 rule.
- `pointblanktrack.com` (ads `track` keyword match) — observed host
  (`cloudrun.pointblanktrack.com`) resolves onto Google's shared
  `googlehosted.com` (App Engine custom-domain) frontend, 142.250.115.121.
  Treated as the same shared-pool risk class as the Google GFE pool; held
  out.
- `numbersgame.xyz`, `zulusgames.com` (games keyword matches), `spadsync.com`
  (ads `sync` keyword match) — no confirmed company identity, low traffic
  (1-9 hits). Held out unverified rather than guessed from the name.
- `copilot.com`, `decagon.ai`, `devin.ai`, `ivy.ai`, `poly.ai`, `remio.ai`,
  `salespeak.ai`, `terafab.ai` (ai keyword matches) — `decagon.ai`, `ivy.ai`,
  `poly.ai`, `salespeak.ai` read as confirmed B2B/enterprise SaaS (customer
  support agents, higher-ed/government chatbots, enterprise voice AI, sales
  enablement respectively) — out of `ai.yml`'s consumer-product scope per
  the #2792 B2B-exclusion rule, no CDN check needed. `devin.ai` is
  Cognition Labs' AI software-engineer agent — a developer tool, out of
  scope per the #2729 precedent. `copilot.com` (1 hit, `ms-sso.` subdomain)
  has no confirmed consumer-AI identity. `remio.ai` and `terafab.ai` are
  both CDN-fronted on their only observed/resolved hosts (Wix-hosted and
  Cloudflare respectively) regardless of identity. All held out.

## Gambling

Zero candidates surfaced in the local keyword sweep this pass (no apex
matched `casino`/`poker`/`bet`/`betting`/`sportsbook`/`slots`/`wager`/
`gambl`/`lottery`/`stake.` anywhere in the 30-day ranked apex list). A valid,
expected outcome for this category (precedent: #2503, #2212).
