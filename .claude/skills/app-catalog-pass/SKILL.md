---
name: app-catalog-pass
description: Do a traffic-driven WifiHaven app-catalog pass — pull real device traffic from prod, find high-volume hostname clusters no existing app covers, and author new app templates (and/or curated-blocklist entries) for them. Invoke whenever the operator says "do an app-catalog pass", "update the apps", "author app templates from traffic", "what apps are we missing", "add a <brand> app", or wants new entries in api/resources/app_templates/. Self-updating: records new learnings back into this file on every run.
---

# WifiHaven app-catalog pass

Repeatable process for turning **observed device traffic** into **app templates**
(`api/resources/app_templates/*.yml`) and, where appropriate, **curated
blocklist** entries (`api/resources/blocklists/*.yml`). The point is
consistency: the same evidence-driven method, the same host-set discipline, the
same validation + review gate every time.

Apps are **template-authored only** (UI app editing is being removed, #1798) —
this is repo YAML work, not DB/UI edits.

This file is the **process**. The **data + conventions** live elsewhere and are
read live — do not duplicate them here:

- Host-set authoring rules, icon fields, shared-CDN/collateral guidance →
  [`api/resources/app_templates/_README.yml`](../../../api/resources/app_templates/_README.yml).
- The registry the loader validates against →
  [`api/resources/app_templates/_index.yml`](../../../api/resources/app_templates/_index.yml).
- Enforcement/attribution model (DNS never enforces; per-(mac,host) nftset
  drops) → [`AGENTS.md`](../../../AGENTS.md) + [`docs/architecture.md`](../../../docs/architecture.md).
- The merge-gating independent review → [`docs/pr-review-checklist.md`](../../../docs/pr-review-checklist.md).

When this skill and those docs disagree, **those docs win** — update this skill
if the process itself changed (see Step 6).

---

## Step 0 — Pull active traffic (READ-ONLY prod)

Prod cloud API `https://api.wifihaven.net`. The admin password lives in **local
Claude memory** (`prod_api_admin_password.md`) — read it, never echo/commit it.

```bash
# read the password WITHOUT printing it, log in, cache the JWT
PW=$(grep -oE 'is `[^`]+`' ~/.claude/projects/*wifihaven*/memory/prod_api_admin_password.md | head -1 | sed 's/^is `//; s/`$//')
TOKEN=$(curl -sS -X POST https://api.wifihaven.net/api/auth/login \
  -H 'Content-Type: application/json' \
  -d "{\"username\":\"admin\",\"password\":\"$PW\"}" | jq -r '.token')
curl -sS -H "Authorization: Bearer $TOKEN" https://api.wifihaven.net/api/devices \
  | jq -r '.[] | "\(.mac)\t\(.name)\t\(.profileId)"'
```

Then pull **per-apex bytes per device** over a recent window. The
`recent-apexes` endpoint already groups FQDNs by apex and returns
`subdomains[]` — exactly what you need:

```bash
# focus on the kid devices (the app catalog is about kid-facing apps)
# SEQUENTIAL on purpose (#2965): a parallel sweep exhausts the prod DB pool.
for mac in <kid-macs>; do
  curl -sS -H "Authorization: Bearer $TOKEN" \
    "https://api.wifihaven.net/api/devices/$mac/recent-apexes?windowDays=30&limit=500" \
    > /tmp/apex_$mac.json
done
# aggregate across devices, ranked by bytes
jq -r '.items[] | "\(.apex)\t\(.bytes)\t\(.hits)"' /tmp/apex_*.json \
  | awk -F'\t' '{b[$1]+=$2; h[$1]+=$3} END{for(a in b) printf "%d\t%d\t%s\n", b[a], h[a], a}' \
  | sort -rn | head -120
# inspect a candidate's real subdomains (drives host-set scoping):
jq '.items[] | select(.apex=="<apex>")' /tmp/apex_*.json
rm -f /tmp/wh_token.txt   # don't leave creds on disk
```

> **CAVEAT — RESOLVED as of 2026-06-23 (#1922 run).** IPv6 host attribution
> *was* broken on prod (v6 recorded as bare literals / dropped — #1796), making
> the sample IPv4-biased. #1796 is now **closed** and its fixes **#1807** (NDP-
> neighbor v6 events) and **#1802** (v6 in per-device usage) are **merged**, so
> the sample now includes v6 traffic. **Still cross-check every candidate with
> web research**, not byte counts alone. Re-confirm this state at run time
> (`gh issue view 1796/1807/1802`) — if a new attribution gap appears, restore
> the IPv4-biased warning here.

## Step 1 — Gap-check against existing apps

**Start from the server's own gap list, not a hand diff.**
`GET /api/profiles/<id>/usage-by-app?from=YYYY-MM-DD&to=YYYY-MM-DD`
(`UsageRoutes.scala:150`; `from` defaults to today, `to` defaults to `from`)
returns `apps[]` — what IS attributed — and `orphanHosts[]`, every host carrying
real time that no app covers, each with `proportionalSeconds`/`presenceSeconds`.
That is already time-weighted, which the raw byte table is not.

> **One day per request, one request at a time (#2965).** The route answers at
> most `UsageRoutes.UsageByAppMaxRangeDays` (1) day: `from` must equal `to`,
> anything wider is a 400. It loads every raw row in the range onto the API's
> heap, and on 2026-11-03 parallel 30-day calls for six profiles ran prod out of
> memory. For a multi-day view, loop over the days **sequentially** and merge
> client-side. Never background (`&`) or `xargs -P` these calls, or the
> `recent-apexes` sweep above: each holds a DB connection from a 12-connection
> pool shared with `/api/health`.

Two cautions before you treat an orphan as a gap:

- **`orphanHosts` is not a clean "uncovered" list.** Per #1898
  (`UsageRoutes.scala:801-807`) a host declared under a template's
  `shared_hosts:` still contributes its *unattributed* span to the orphan
  bucket, possibly alongside its own app row. A plain `hosts:` entry that
  matches a template never orphans, so most orphans ARE genuine gaps — but
  confirm against `_index.yml` and the `*.yml` host-sets before authoring.
- **Google/Apple platform infra dominates the top of the list.** That is the
  usual skip pile (Step 2), not a finding.

Then, for each surviving candidate, decide: already covered? adjacent to an
existing app (extend that app's host-set instead of duplicating)? or a genuine
gap? Use `recent-apexes` to scope the host-set — it is the endpoint that
returns `subdomains[]`.

## Step 2 — Classify each cluster: app, blocklist, or skip

- **New app template** — a brand-specific apex/sub-experience a kid actually
  uses, worth a per-app **time limit / allow / block** surface. Tinkercad,
  Duolingo, LEGO Builder, etc.
- **Curated blocklist entry** — a whole **category** the operator blocks
  wholesale (`api/resources/blocklists/games.yml`, `social-media.yml`,
  `adult.yml`, …). A legit browser-game portal can be BOTH an app (time-limit)
  and a games.yml entry (category block) — duplicates dedupe at the router
  (precedent: roblox, crazygames, poki are both). **But a filter-bypass /
  "unblocked games" / web-proxy site (duckmath.org, holyunblocker.org, now.gg,
  the TitaniumNetwork stack) is blocklist-ONLY — never an app.** There's no
  reason to give a kid a daily time *budget* for a filter-evasion tool; it's a
  block target, full stop (operator decision, #1815). Put it in `games.yml` and
  do NOT author an app template for it.
- **Display-cleanup app** — a host that isn't really an "app" but carries
  enough time to clutter the per-device / orphan list (IP-check utilities like
  `icanhazip`, background weather polling, other ambient utilities). **Author an
  app for it anyway** (operator decision, #2805): a named row is cleaner than a
  loose orphan host and un-buries the real gaps. Note in the template comment
  that it exists for display, and if it sits on a shared pool, that it is for
  attribution not blocking. This overrides "skip" for ambient-utility hosts;
  ad/RTB networks and shared CDN pools still skip.
- **Skip** — ad/RTB networks (flashtalking, adsrvr, pubmatic…), shared
  service/CDN pools (icloud-content, apple-dns, fastly, akadns, googleapis),
  shared corporate infra (adobe.com, autodesk.com), and below-engagement-bar
  incidental hosts. When in doubt, skip and say so.

### Verifying a candidate — you are INSIDE the enforcement plane

Checking what a candidate serves (`curl` its `<title>`, resolve it, look at its
TLS) is how most of the calls above get settled. **The machine you run those
from is behind this deployment's own enforcement**, so a fetch that fails is
evidence about US before it is evidence about the site. Run the cert check on
every candidate you intend to write anything about:

```bash
# 1. who actually answered? CN=block.wifihaven.local means WE are DNAT'ing it.
#    stderr is NOT discarded on purpose — see the forward-drop note below.
echo | openssl s_client -connect <candidate>:443 -servername <candidate> \
  | openssl x509 -noout -subject -issuer
# 2. confirm from the body. grep the marker; do NOT `head` it — an unblocked
#    page is often ONE minified line, so `head -5` dumps the whole document
#    (12,725 bytes when #2833 ran it). Empty output = not our block page.
#    The `/blocked?host=` branch is the one that matches today; the
#    `block.wifihaven.local` branch is for a future page that names the host
#    in its body (today that string is only in the cert).
curl -sk "https://<candidate>" \
  | grep -o 'block\.wifihaven\.local\|/blocked?host=[^"]*' | head -2
# 3. control: a host you know is NOT blocked, from the SAME machine
echo | openssl s_client -connect example.com:443 -servername example.com 2>/dev/null \
  | openssl x509 -noout -subject
```

**Two ways a candidate gets blocked, and only one of them shows a cert.** The
check above catches the HTTP/80 + HTTPS DNAT path, where our block page answers
and names itself. A connection-layer forward-drop looks different: the
handshake never completes, so `openssl` prints nothing on stdout and the reason
is only on stderr. That is why step 1 keeps stderr — **empty stdout plus an
error means the connection never completed, so suspect a drop** (a typo or a
host with no TLS looks the same, which is what the control is for).

A control is what separates host-specific interception from a blanket proxy —
without one you cannot tell them apart. Prefer `example.com` plus one sibling
of the candidate: if several hosts of the same brand are blocked together,
`example.com` alone will not show it. And note what the #1983 overlap grep
does NOT cover: `grep` over `api/resources/blocklists/` sees the curated,
repo-authored lists only, so a FETCHED blocklist, an `extraBlocked` entry or
`blockIpOnly` is invisible to it. A clean grep next to a host that is
demonstrably being dropped is not a contradiction. **When a candidate looks
dead, suspect our own drop before the site.** (#2833 wrote the same row wrong
twice for exactly this reason.)

**And timestamp whatever you conclude.** What is blocked changes under you. The
host that drove all of this, `scratchfoundation.org`, was serving our block
page during #2833's review and was serving its own cert and real page a few
hours later, with no repo change in between — a fetched blocklist had rotated.
Write the observation in the past tense with an as-of date, or the next pass
re-runs your command, gets the opposite answer, and concludes the whole section
is wrong.

## Step 3 — Author tight, correct host-sets

Follow `_README.yml`. Key discipline:

- **Host entries are NOT limited to registrable apexes.** You can scope an app
  to a **sub-experience** by listing the building/feature subdomains and leaving
  the rest of the brand's apex untouched. This is verified end-to-end:
  - `Hostname.parse` ([`shared/src/types/Hostname.scala`](../../../shared/src/types/Hostname.scala))
    accepts any valid multi-label host — no apex requirement.
  - Nothing in the API→agent path reduces a host to its apex; app `_.hosts` flow
    verbatim into `extraAllowed/extraBlocked`/exempt/attribution sets
    ([`api/src/policy/ProfileAppDispositions.scala`](../../../api/src/policy/ProfileAppDispositions.scala)).
  - The agent emits **one verbatim `nftset=/<host>/...` per host**
    ([`openwrt/files/usr/lib/lua/wifihaven/render.lua`](../../../openwrt/files/usr/lib/lua/wifihaven/render.lua), ~L559).
  - **Both enforcement AND attribution suffix-match the host's own subtree.**
    `HostMatch.matchesApex(host, x) = host == x || host.endsWith("." + x)`
    ([`shared/src/types/HostMatch.scala`](../../../shared/src/types/HostMatch.scala)).
    So a host entry of `services.lego.com` covers `appconfig.services.lego.com`
    for **both** the drop set and the per-app time budget, and never
    `www.lego.com`. (Worked example: the `lego` app is scoped to
    `cobuild.i.lego.com` / `dbix.i.lego.com` / `services.lego.com` /
    `apps.lego.com` — the LEGO Builder building experience — excluding the shop.)
  - The `_README.yml` "list apex hostnames" line is the **default** convention,
    not a constraint. Deviate only with a clear reason, and document it inline.
- **Keep it tight:** apex + the app's real branded subdomains/CDNs you actually
  observed. Don't pin rotating shared-CDN artifacts; don't pull in a shared
  vendor-API anycast host (collateral — see `_README.yml` shared-pool section).
- **Only template what you've seen used** (or web-confirmed as the app's real
  domains). Don't add marketing apexes with no observed kid traffic.

## Step 4 — Register + keep the pinned test in sync

- Add the slug to `api/resources/app_templates/_index.yml`.
- **Update the hardcoded expected slug set** in
  [`api/test/src/feature/AppTemplatesSpec.scala`](../../../api/test/src/feature/AppTemplatesSpec.scala)
  (the `expected` set ~L90-122) — it pins the full slug list and WILL fail
  otherwise. This is an additive edit, not a weakening.
- New blocklist entries: edit the `*.yml`; `BundledBlocklistsSpec` asserts
  *presence* of representative hosts, not an exact count, so additions are safe.
- Keep a short evidence doc under `evidence/classification-<issue>.md` with the
  per-apex byte table + disposition + host-set coverage check.

## Step 5 — Validate + ship

```bash
mill api.test.testOnly 'wifihaven.api.feature.AppTemplatesSpec'
mill api.test.testOnly 'wifihaven.api.feature.BundledBlocklistsSpec'   # if you touched blocklists
scalafmt --check --non-interactive                                     # only if any .scala changed
```

- Worktree off `origin/main` (`git worktree add .claude/worktrees/<slug> -b <branch> origin/main`).
- Open a PR. Use "Relates to #<issue>" (don't auto-close unless fully covered).
- Run `/pr-review`, address BLOCKERs + cheap SHOULD-FIX, push, re-run until no
  BLOCKER. Take the PR through to MERGED per the
  [merge rule](../../../docs/pr-review-checklist.md#monitor-to-merged).
- Post a brief summary on the issue: new apps (slug + host-set + rationale) and
  any app-vs-blocklist / sub-experience-scoping decisions.

## Step 6 — Self-update (MANDATORY, every run)

Before you finish, reflect on what THIS run taught you that the steps above
didn't already capture — a new endpoint, a new shared-CDN to skip, a host-set
gotcha, a changed caveat (e.g. #1796 fixed), a new blocklist category, a
classification judgment call. **Append it to the Learnings log below and include
that edit in the same PR** (or, if the pass shipped no code PR, a tiny
skill-only PR). Keep entries one or two lines, newest first, dated. If a step
above is now wrong, fix the step too — don't just log around it.

---

## Learnings log (newest first)

- **2026-12-28 (#3085)** — **CORRECTED, caught by independent PR review: a
  write-up that doesn't check an existing template's own comment first can
  re-derive a decision that's already there, and overstate what's new about
  it.** `minecraft.yml:24-26` already excludes `playfabapi.com` by name
  ("a Microsoft game backend used by many unrelated games") when
  `minecrafteduservices.com` was added at #2962, and `minecraft.yml:17-19`
  already documents that the template's OWN kept hosts
  (`login.minecrafteduservices.com`, `minecraft.net`,
  `api.minecraftservices.com`) sit on the identical `150.171.109.x` Azure
  Front Door pool. So `20ca2.playfabapi.com` was never an open question —
  it's the template's existing, named exclusion, and the real reason is
  that the hostname is shared with OTHER GAMES, not that the pool itself is
  disqualifying (the pool can't be disqualifying on its own: this app's own
  core hosts already sit on it). The one thing this pass added to that
  existing call: confirming it by resolving a **fabricated** title ID
  (`6195.playfabapi.com`, `titleid.playfabapi.com`) through the identical
  Azure Front Door backend name as the real `20ca2.` — showing the title ID
  disambiguates the tenant at the application layer only, not the address
  pool underneath, which is the Follett `*.azurefd.net` class (#3010).
  **Reusable check for a tenant-ID-shaped hostname on a BaaS platform:
  resolve a hostname that cannot be the real vendor's own (a made-up ID) on
  the same pattern — if it lands on the same backend, the "unique-looking"
  part of the real hostname is a tenant selector, not dedicated infra.**
  Separately, and independently of the shared-platform question, the bulk
  of this cluster's bytes (80.7 MB) was a one-time catalog/content download
  (3 hits total) with only 108 proportional seconds across the whole week
  in the time-weighted `orphanHosts` sweep — the
  bytes-without-sustained-engagement shape (#2740/#3015) says skip on
  volume alone too. **Before writing up a shared-platform exclusion as a
  finding, grep the already-templated app's own file for the candidate
  hostname first** — it may already be there, decided, with its own reason
  stated.
- **2026-12-28 (#3085)** — **CORRECTED, same review pass: don't re-classify
  an already-flagged "UNVERIFIED, do not re-classify from the name alone"
  host from its name.** `ads.yml:275` and `:368` already hold
  `gt162037.com` out as unverified ad-tech with an explicit instruction not
  to re-derive its classification from the name — this pass's first draft
  of the evidence doc called `anon1/anon2.gt162037.com` "a third-party
  tracking/fingerprinting beacon" based on the "anon" naming, exactly the
  thing that instruction forbids. The correct move when a host is already a
  named UNVERIFIED watch-item elsewhere in the catalog is to say so and
  defer to that pass's own verification step, not write a fresh classification
  on sight.
- **2026-12-28 (#3085)** — **The `<title>[^<]*</title>` regex false-positive
  trap (#3019, Codecademy's SVG icon labels) recurred on a SECOND,
  completely unrelated brand** (`us.koala.com`, a furniture e-commerce
  site — the regex matched inline payment-icon SVG labels
  `<title id="pi-amazon">Amazon</title>` etc. before the real title). Two
  recurrences across two passes is enough to change the default: **check
  `<meta property="og:title">` or `<meta name="description">` first for any
  ambiguous candidate**, falling back to a title grep only when meta tags
  are absent — don't lead with the naive regex and hope it didn't hit an
  SVG.
- **2026-12-28 (#3085)** — Clean no-op pass otherwise: every top-byte apex
  and every time-weighted `orphanHosts` entry across the three kid profiles
  mapped to platform infra, ad-tech, analytics/telemetry SaaS, an
  already-templated app, or a watch-item/exclusion an existing template's
  comment already names. `lego.yml`'s own comment already tracks
  `identity.lego.com`, `avatar.lego.com` and `play.lego.com` as watch-items;
  this pass reconfirmed `identity.lego.com` still thin (2 of 7 days) and
  found two genuinely NEW low-volume candidates not previously named in
  that file — `external.bilbo.lego.com` and `smartplay.lego.com` — both at
  1-2 days of recurrence and under 15 minutes/week, so added to the
  watch-item set rather than templated. Still below the bar that
  `kids.lego.com` cleared at
  #3079. See `evidence/classification-3085.md` for the full candidate list
  and dispositions, including a flagged-but-out-of-scope ad-tech pair
  (`anon1/anon2.gt162037.com`) for the separate blocklist-pass process.
- **2026-12-21 (#3079)** — **A same-brand-family cluster that all shows up on
  the exact same single day, with near-identical durations and zero
  repetition on other days, is a shape worth distrusting before templating
  it — but say so as a hypothesis, not a confirmed mechanism** (a first draft
  of this entry stated it as fact; caught by independent PR review). Seven
  hosts (CubeCraft, The Hive, Lifeboat, InPvP/MegaSMP, Enchanted, Galaxite —
  all real, Microsoft-partnered Bedrock server networks, confirmed via title
  fetch or vendor support docs) showed up together in a 7-day orphan sweep,
  each with modest (~1-5 min) presence — individually plausible as real play.
  But all seven landed on the exact SAME single day and SAME profile, with
  near-identical durations and zero repetition on the other six days in the
  window — consistent with, but not proof of, the Bedrock client's own
  "Featured Servers" tab pinging its partner list for live player counts
  (no packet capture or vendor doc actually confirms this). **Before
  templating a same-brand-family cluster that all shows up together, check
  whether it recurs on MULTIPLE DAYS or just once**, and write the
  explanation as "consistent with X" rather than "is X" when you haven't
  independently verified the mechanism. Left as a watch-item (not
  templated); would need to show up on a second, different day to count as
  real either way. Note this is the OPPOSITE conclusion from the #2699
  Eaglercraft-relay precedent, which used the same "matched pattern across
  multiple hosts" shape as POSITIVE evidence — the difference is that
  Eaglercraft's relays are the SAME app's own client-side relay-selection
  logic (support infra for one app, confirmed by the creator's own
  published relay list), while these seven are independent third-party
  businesses the game happens to list in a menu. Don't let the shape alone
  decide; check what owns the pattern.
- **2026-12-21 (#3079)** — **GOT THIS WRONG IN THE FIRST DRAFT, caught by
  independent PR review: a generic-looking `assets.<brand>` host can be the
  BRAND'S OWN SHOP'S asset CDN, not a kids-only one — check it against the
  EXCLUDED site's own page source, not just its DNS/CDN.** The first draft
  shipped `assets.lego.com` alongside `kids.lego.com`, reasoning that because
  `www.lego.com` (the shop, deliberately excluded) resolves through a
  DIFFERENT CDN (Cloudflare) than `assets.lego.com` (CloudFront), the shop
  couldn't be pulling it in. That reasoning is backwards: enforcement matches
  on the HOSTNAME a device resolves, not on which CDN fronts a DIFFERENT
  hostname — what matters is whether the excluded site's own HTML references
  the candidate host directly. A live fetch of `www.lego.com/en-us/themes`
  found hundreds of `assets.lego.com` references (637 image, 154 thumbnail,
  102 logo, 91 icon) on the shop's own page, plus 281 more on
  `/categories/new-sets-and-products` and heavy use on `/minifigure-factory`
  — `kids.lego.com` itself only used a handful of icons from it. **Before
  shipping any `assets.`/`cdn.`/`static.`-shaped host whose apex you've
  deliberately excluded elsewhere in the same template, fetch the EXCLUDED
  page's own HTML and grep for the candidate hostname** — a CDN-provider
  comparison between two DIFFERENT hostnames proves nothing about whether one
  references the other. `kids.lego.com` itself (title-confirmed "LEGO.com for
  kids", its own distinct kid-facing site) shipped fine on the same
  time-weighted recurrence check — re-checking a watch-item list with
  `usage-by-app`'s proportional/presence seconds (not just `recent-apexes`
  bytes) is still the right method; it just isn't a substitute for checking
  what a generic-shaped asset host actually serves.
- **2026-12-14 (#3046)** — **A `curl: (56) Recv failure: Connection reset by
  peer` on exactly one `recent-apexes` call, in an otherwise-healthy
  sequential sweep, is a single transient hiccup — check `/api/health`,
  then retry just that one call, rather than re-running the whole sweep or
  treating it as a sign of the #2965 connection-pool-exhaustion failure
  mode.** `/api/health` returned `{"status":"ok"}` immediately after, and
  the lone retry of the Kid Laptop pull succeeded cleanly (106 items). The
  #2965 incident is about PARALLEL fan-out exhausting the pool; a single
  reset mid-sequential-loop is ordinary network flakiness and doesn't call
  the incident's diagnosis into question.
- **2026-12-14 (#3046)** — **A bare apex can be a dead end in more than one
  direction at once, and each one needs its own `dig` — don't stop checking
  siblings once you've found one disqualifying example.** `etsy.com`'s
  siblings hit three DIFFERENT disqualifying shapes in one pass:
  `help.etsy.com` is a third-party platform (Zendesk) with no Etsy IP at
  all; `careers.etsy.com` lands on the exact `99.84.118.x` CloudFront `/24`
  already flagged by `arduino.yml`/`instructables.yml`; `blog.`/`status.`/
  `support.etsy.com` sit on bare, unbranded GCP IPs with no distinguishing
  signature. Any ONE of these alone would be enough to exclude the bare
  apex (per the `codehs.com`/`canva.com` precedent), but check all the
  likely siblings (`blog.`, `status.`, `help.`, `support.`, `careers.`)
  before writing the exclusion rationale — a single `dig` hit doesn't tell
  you whether the others are clean too, and a future reader may want to
  know which specific siblings forced the call.
- **2026-12-14 (#3046)** — Reconfirmed that a direct fetch of a thin,
  low-time subdomain found alongside a real app's traffic (`dm.etsy.com`,
  seen in the same `recent-apexes` cluster as `www.etsy.com`) is worth one
  `curl` even when the time-weighted sweep already shows it at zero: the
  response (a bare 404 with no Etsy content) actively confirmed it carries
  no content, rather than leaving it an unexplained gap in the write-up.
  Don't skip the fetch just because the orphan-hosts number already
  settled the disposition. **Caught by independent review: the response's
  `server: cloudflare` header is misleading** — the `via: 1.1 varnish` and
  `x-served-by: cache-den-…` headers on the SAME response show Fastly
  actually served it (matching the Fastly `dig` result for the hostname).
  Check the full header set, not just `server:`, before calling a result
  inconsistent with a `dig`.
- **2026-12-14 (#3046)** — **Caught by independent review, re-checking a
  dig from the same pass days later: `i.etsystatic.com` had moved from
  Akamai to Fastly** between this pass's first check and the PR review.
  Confirms the #2762 "a `dig` snapshot is a SAMPLE" lesson applies across
  a review cycle, not just across devices/subdomains within one pass —
  don't name a specific CDN in a template comment when the claim is only
  "this is a Class 2 shared-edge host," which doesn't change if the CDN
  behind it rotates.
- **2026-12-07 (#3028)** — **GOT THIS WRONG IN THE FIRST DRAFT, caught by
  independent review: widening an "allow carve-out" template's host-set is
  not the same move as widening an ordinary app's host-set, because the
  carve-out template's whole purpose is to be set Allowed.** First draft
  folded a genuine host-set gap — the Bing app's own search + Rewards
  surface, ~212 proportional min/7d, found via this pass's `orphanHosts`
  sweep — directly into `microsoft-rewards.yml` (#3027's single-host AI
  sign-in carve-out for `ms-sso.copilot.microsoft.com`), reasoning it was
  "one physical app." That ignored what the template's own header already
  said: `exempt_from_daily` defaults TRUE (`V28__apps.sql:36`) and an
  Allowed/TimeLimited-under-cap app's hosts carve into `extraAllowed`,
  which beats Paused/Schedule/daily-limit blocks. Widening the host-set
  would have meant: the moment an operator sets `microsoft-rewards` to
  Allowed for its documented sign-in-only purpose, general Bing search
  becomes unblockable and off the daily cap too — a real behavior change
  the PR never mentioned. **When a genuine host-set gap sits on a template
  whose own comment says "not a usage bucket" / "this is a carve-out, not
  general access," that is a signal to ship a SEPARATE template, not to
  widen the carve-out** — fixed by shipping `bing.yml` alongside the
  untouched `microsoft-rewards.yml`. Check what an existing template's own
  header says it's FOR before adding hosts to it, not just what app the
  traffic belongs to.
- **2026-12-07 (#3028)** — **GOT THIS WRONG IN THE FIRST DRAFT TOO, same
  review pass: don't generalize one `dig` result across a whole brand's
  subdomains — trace each host's OWN CNAME chain.** First draft claimed
  every observed `bing.com` host (`www.bing.com`, `rewards.bing.com`, the
  numbered/lettered redirect hosts) landed in Microsoft's own
  `150.171.0.0/16`, because a couple of them did. Re-checked individually:
  `www.bing.com` / `th.bing.com` / `r.bing.com` actually resolve through
  `edgekey.net` → `akamaiedge.net` (Akamai's own multi-tenant edge,
  `23.45.123.x` / `23.211.124.x`) — a real third-party shared CDN, not
  Microsoft's exclusive pool. Only `rewards.bing.com`/`c.bing.com`/
  `4.bing.com`/`platform.bing.com`/`www2.bing.com`/`tse4.mm.bing.net` are on
  Bing's own `ax-msedge.net`/`trafficmanager.net` edge
  (`150.171.0.0/16`, Microsoft Corporation per whois). The two groups are
  still both acceptable to keep (Akamai-backed ones are README Class 2 —
  the app's own dedicated-bytes search hosts, same as `kastatic.org`/
  `jtvnw.net`) but the WRITE-UP calling them all "Microsoft-exclusive" was
  simply false, and this is exactly the mistake the skill's own #2762
  entry already warned about ("a `dig` snapshot is a SAMPLE, not the
  host's IP set... never justify keeping or excluding a host with a claim
  about which pools it does or doesn't share" without checking each one).
  Separately, four `*.microsoftapp.net` backend hosts CNAME through Azure
  Front Door (`*.azurefd.net`) to a DIFFERENT address in the same
  `150.171.0.0/16` — Azure Front Door is itself a multi-tenant product any
  Azure customer can provision, so "same whois /16" doesn't even imply
  "same CDN product": these four are `shared_hosts:`, not `hosts:`. **Dig
  every host in a cluster individually before writing a collateral claim
  that covers more than one of them** — the `*.cloudfunctions.net`/
  `*.run.app` lesson (#2955) generalizes to Azure Front Door/CDN too.
- **2026-11-30 (#3019)** — **A naive `grep -o '<title>[^<]*</title>'` check
  can silently match the WRONG `<title>` element, and the fix is to check
  what actually matched, not to invent an explanation for why it looks odd.**
  `www.codecademy.com`'s title check came back with unrelated-looking strings
  ("Grid Loose", "Checker Dense") and this pass's first draft guessed they
  were "an A/B-test/feature-flag artifact" — plausible-sounding, and wrong.
  They are the accessibility `<title>` labels inside inline SVG icon
  patterns in the page body; the page's real title,
  `<title data-next-head="">Learn to Code - for Free | Codecademy</title>`,
  carries an attribute the bare `<title>[^<]*</title>` pattern doesn't match,
  so the regex skipped it and matched the SVG labels instead. Caught by PR
  review, not by the original check. **When a title check returns something
  that doesn't fit the brand, suspect the regex before writing a theory about
  the site** — grep for `<title` (no `>`) to catch attributed title tags, or
  just grep the body for the brand name, which this pass did correctly as a
  second signal and which is what actually confirmed the real site.
- **2026-11-30 (#3019)** — **"Each host has its own distinct CloudFront
  distribution name" is not the same claim as "dedicated address" — say
  which one you mean.** `www.`/`assets.`/`media.geeksforgeeks.org` each
  have a different `dNNNN.cloudfront.net` name, but all three resolve into
  the same `13.226.251.x` /24 — the ordinary accepted Class 2 CDN risk
  (same as bricklink.yml/sportys.yml), not a dedicated-address argument.
  Caught by PR review after a first draft called them "dedicated". Separately,
  a first-party ad-serving/ops subdomain can land on the SAME flagged-risky
  shared CloudFront /24 (`99.84.118.x`, per arduino.yml/instructables.yml)
  that an unrelated app's bare apex was excluded over — exclude the
  subdomain from the new app's host-set the same way, even though the app
  itself is unrelated to Arduino. `cdnads.geeksforgeeks.org` and
  `utilapi.geeksforgeeks.org` both resolve into that pool. Check every
  observed subdomain's IPs against the catalog's own known-risky pools, not
  just against other hosts of the same brand.
- **2026-11-30 (#3019)** — **Confirming a candidate is ad-tech by fetching the
  observed host directly (not just the bare apex) settles it fast and cheaply
  — a Prebid Server landing page or a bare 1x1 tracking-pixel GIF is as
  definitive as a cert check.** `s2s.t13.io` literally serves "Prebid Server
  is a server-to-server proxy for Prebid.js users"; `sync.ingage.tech`
  returns a GIF89a pixel with no page at all. Both are genuine ad-tech gaps
  (not yet in `ads.yml`), but this pass deliberately did NOT add them there —
  `ads.yml` is actively iterated by the separate weekly blocklist-pass
  process (see its own evidence files), and this pass isn't the right place
  to also edit that file concurrently. Found-but-out-of-scope ad-tech from an
  app-catalog traffic pull belongs in this evidence doc, flagged for that
  other pass to pick up, not folded into this PR.
- **2026-11-30 (#3019)** — **A bucket name inside an XML `ListBucketResult`
  response can identify the real vendor behind an opaque custom domain
  faster than any other check.** `qt-google-cloud-cdn.bronze.systems`
  (observed alongside `qt-gcp-upload-cdn.`/`qt-oregon.`) answered with a GCS
  bucket listing whose `<Name>` was `tutela-qt` — Tutela, a background
  network-measurement/telemetry SDK, not a kid-facing product. The domain
  name alone ("bronze.systems") gave zero hints; the bucket name in the
  response body did.
- **2026-11-23 (#3015)** — **Clean no-op pass; two process notes worth
  keeping.** (1) `recent-apexes` gives apex-level bytes/hits only, never a
  per-subdomain breakdown — when an already-templated app's apex shows a new
  subdomain in `subdomains[]` that isn't in the template's `hosts:` (here
  `assets.lego.com`, seen on 3/4 kid devices, not in `lego.yml`), you cannot
  tell from that endpoint alone whether it carries real volume or is
  incidental. Cross-check the time-weighted `usage-by-app` orphanHosts sweep
  for the same host before deciding; if it doesn't show up there either (as
  here), that's still not proof of zero — it just means you don't have
  enough to add it with confidence, so leave it a watch item rather than
  guessing either way. (2) A byte-heavy apex with real hit counts
  (`svvsd.org`, 19.9 MB / 195 hits over 30d, all from one device) can still
  have **zero** presence in a time-weighted orphan sweep covering that same
  device over a shorter window — bulk/background sync can inflate bytes
  without the sustained-use shape that time-weighting measures. When a
  byte-ranked candidate and a time-weighted sweep disagree this sharply on
  the SAME device, that's a real (if narrower-than-30d) data point toward
  "not sustained use" — but check it names the same device(s) the bytes came
  from before trusting it, and don't conflate it with a separate,
  volume-independent exclusion decided on other grounds: the already-logged
  `classlink.svvsd.org` exclusion in `classlink.yml`'s comment (#2962) is
  district-run-host reasoning, unrelated to this byte-vs-time check, and
  `ic.svvsd.org` (#2943, a different subdomain) is its own still-open
  watch item that this kind of data point can inform but not single-handedly
  close. Also reconfirmed two thin single-subdomain ad-tech-shaped
  candidates (`t13.io` via the `s2s.`
  server-to-server tracking-callback label, `skyboxct.com` with no
  resolvable subdomains and no independent web confirmation of what it is)
  as watch items rather than templating on weak signal.
- **2026-11-16 (#3010)** — **GOT THIS WRONG TWICE, caught by independent
  review BOTH times: (1) NS records tell you who runs a zone, not where
  that zone's hostnames resolve, and "the bare apex has a dedicated-looking
  IP" says nothing about its SUBDOMAINS; (2) `shared_hosts` only stays out
  of the BLOCK side — the ALLOW side still carves the full host-set in,
  `shared_hosts` included.** The first draft of `follett-destiny.yml`
  claimed all five observed `follettsoftware.com`/`follettdestiny.com`
  subdomains were dedicated infra because the BARE apex and NS records
  looked dedicated — neither fact says anything about the subdomains
  actually in the host-set. `dig`ging each one individually: `portalapi.`/
  `titlepeek2.follettsoftware.com` AND `flagstafflmc.follettdestiny.com`
  are on Azure Public IPs (`*.cloudapp.azure.com`, a dedicated-per-resource
  Azure primitive Follett itself provisions — the same accepted class as
  `unagi.amazon.com`, shared across a vendor's OWN customers but not a
  generic third-party platform); `prd-appcdn.`/`search.`/
  `security.follettsoftware.com` are on Azure Front Door (`*.azurefd.net`)
  and `portal.follettdestiny.com` is on Azure Static Web Apps
  (`*.azurestaticapps.net`) — GENERIC multi-tenant PaaS platforms used by
  countless unrelated companies, the disqualifying class (same as the
  CloudFront `/24` pool / `shops.myshopify.com`).
  The **second** mistake: the fix moved the disqualifying three into
  `shared_hosts` and wrote "never enters a drop/allow set" — false.
  `ProfileAppDispositions.enforcement` keeps `shared_hosts` OFF the block
  list (`distinctive` only) but puts the FULL host-set (`hosts` +
  `shared_hosts`) on the allow list; `PolicyService.exemptUnderCapHosts`/
  `timeLimitedUnderCapHosts` do the same for the under-budget/exempt
  carves. So a `shared_hosts` entry on a generic PaaS platform still gets
  carved into `extraAllowed` whenever the app is Allowed or
  TimeLimited-under-cap — exactly what `onenote.yml`'s own writeup says
  ("`shared_hosts` never enter a drop set, but in Allowed mode they ARE
  carved into `extraAllowed` too"). The exposure doesn't go away by moving
  a host from `hosts` to `shared_hosts`; only the BLOCK-side exposure does.
  Accept the allow-side exposure and document it explicitly (both
  directions, `onenote.yml`-style) when there's no narrower alternative —
  don't write a one-directional "safe" claim for `shared_hosts`.
  **Checklist for next time**: (a) `dig` every individual subdomain, never
  infer from the bare apex; (b) when deciding `hosts` vs `shared_hosts` for
  a borderline "shared across this one vendor's own customers" host (vs.
  a universal third-party PaaS), the question is whether OTHER PEOPLE'S
  UNRELATED businesses might also sit on that address, not whether the
  SAME vendor's other customers might; (c) `shared_hosts` narrows only the
  block side — write the allow-side carve down every time, don't claim it
  doesn't happen.
- **2026-11-16 (#3010)** — **An app's host-set can legitimately span
  several wholly independent domains with no shared apex at all** — Vernier
  ships three separate single-purpose science-class PWAs
  (`graphicalanalysis.app`, `spectralanalysis.app`, `instrumentalanalysis.app`),
  one domain per app, no subdomain relationship between them, extending the
  two-apex `plex.tv`+`plex.direct` precedent to three unrelated apexes in
  one template.
- **2026-11-16 (#3010)** — **A favicon-service 404 for EVERY sibling domain
  of a multi-apex app (not just one, as the #2833 Scratch case was) is
  reproducible and can mean the icon source just doesn't have that specific
  app domain indexed — fall back to the parent brand's own domain for the
  icon rather than re-polling the same 404 or using `icon_type: emoji`.**
  All three Vernier app domains 404'd on retry; `vernier.com` (the company's
  main site) returned a real icon. Unlike the #2833 case (a transient
  cold-cache miss that resolved on retry), this one didn't change on a
  second request — the two failure modes look identical in the moment, so
  retry once, and if it's still 404 for a domain whose PARENT brand has an
  obvious apex, try that apex before concluding the icon service has no
  answer at all.
- **2026-11-16 (#3010)** — **One hit per 30d on a school-curriculum domain
  can still clear the engagement bar that a consumer app's one-off visit
  does not — state which signal is doing the work.** Vernier's three PWAs
  shipped at one hit each; `jrustonapps.info`/`adeept.com` stayed watch-items
  at three hits each. The difference isn't hit count — it's that Vernier's
  title/meta-description explicitly identify dedicated school-science
  curriculum software (same institutional-use signal as `savvas-realize`/
  `iready`, which also don't need high hit counts because they're assigned
  classroom tools used in short, infrequent sessions), while
  jrustonapps/adeept are ordinary consumer sites with no institutional
  signal and nothing to distinguish one visit from idle curiosity. When a
  low-hit candidate ships anyway, write down the specific signal that
  overrode the hit count, in the evidence doc, not just in this log.
- **2026-11-16 (#3010)** — Reconfirmed the "diff the 4-tuples, not just the
  /24" rule (#2915) resolves a candidate that would otherwise look
  disqualified by prefix alone: `virtualnerd.com`'s three hosts all resolve
  to `99.84.118.{16,55,68,78}`, inside the same AWS CloudFront `/24` that
  `arduino.yml`/`instructables.yml` document as shared-collateral risk at
  `99.84.118.{29,99,100,106}` — but the actual 4-tuple is disjoint, so it's
  a different dedicated distribution, not a collision. Worth the 10-second
  `dig` check before reflexively excluding a candidate just because its
  resolved subnet matches a name already flagged elsewhere in the catalog.
- **2026-11-09 (#2998)** — **A brand's game-hosting apex can be a THIRD,
  independently-named apex distinct from its editor and its CDN — check the
  page's own title/meta description before assuming an unfamiliar short
  domain is unrelated.** `gd.games` read like a generic multi-game portal
  name (same shape as `crazygames`/`poki`), but its meta description reads
  "Play multiple web games on gd.games! Discover and play games created
  with GDevelop" — it's GDevelop's own community game-hosting portal, a
  direct host-set gap in the already-templated `gdevelop.yml` (which only
  had the editor `gdevelop.io` and its asset CDN `gdevelop-app.com`). One
  `curl` of the homepage settled it; don't skip that check just because a
  domain name doesn't obviously match the brand. **This OVERTURNS #2952
  (2026-10-27) and #2955 (2026-11-02), which both classified `gd.games` as
  "confirmed GameDistribution (Azerion)" and held it out of the catalog as
  a deliberate blocklist-only skip** — a direct fetch this pass found zero
  "gamedistribution"/"azerion" anywhere on the page and 450+ "gdevelop"
  occurrences, with the title and meta description both naming GDevelop.
  Corrected the stale comments in `games.yml`, `ads.yml`, and
  `evidence/classification-2955.md`. **Don't treat a prior pass's
  "confirmed X" as settled without re-checking it yourself** when your own
  pass's traffic surfaces the same host again — a brand identity call from
  a prior pass can simply be wrong (or the domain's content can have
  changed since, per the `scratchfoundation.org` timestamp lesson), and
  nothing here pins down which.
- **2026-11-09 (#2998)** — **A broad generic-cloud `whois` CIDR (a /14 or
  /17, not a specific CDN distribution) is still disqualifying collateral,
  even when it isn't the AWS Global Accelerator range the catalog has
  flagged before.** `account.jetbrains.com` resolved to
  13.248.188.196/76.223.63.197; `whois` showed `13.244.0.0/14`/
  `13.248.0.0/14` (OrgName "Amazon Technologies Inc.") and
  `76.223.0.0/17`/`76.223.128.0/19` (OrgName "Amazon.com, Inc.") — generic
  Amazon address space with no CloudFront/distribution-specific signature,
  unlike the other JetBrains hosts (which are each their own CloudFront
  distribution, the ordinary accepted Class 2 risk). Excluded it; it's
  sign-in/account management, not needed to download or run the IDE itself.
- **2026-11-09 (#2998)** — Reconfirmed the `sgtm.<apex>` = server-side
  Google Tag Manager tracking-relay pattern (first seen on Arduino, #2754)
  on a second, unrelated brand (`sgtm.jetbrains.com`, resolving to a single
  GCP IP) — worth grepping for on every pass: any `sgtm.` subdomain of an
  app's own apex is a tracking relay, not app content, regardless of brand.
- **2026-11-09 (#2998)** — A device with `profileId: null` in `GET
  /api/devices` (here "Kid Laptop") can still be the single biggest source
  of real app traffic in the sample (1.5 GB of JetBrains IDE downloads, the
  pass's main finding) — don't restrict the traffic pull to devices with a
  non-null kid `profileId`; a device's *name* ("Kid Laptop") is as good a
  signal as its current profile assignment, which can lapse or be
  mid-reassignment without the traffic stopping.
- **2026-11-03 (#2962)** — **This pass caused a prod incident. Never fan out
  the Step 0/1 pulls in parallel, and keep `usage-by-app` off the adult
  profiles over long ranges.** About 30 concurrent
  `recent-apexes?windowDays=30` calls used up the API's 12-connection DB
  pool, which returned 503s. Then parallel 30-day `usage-by-app` calls on
  every profile ran out the JVM heap: profiles 2/3/4 hold about 1–1.8M raw
  rows over 30 days, and that endpoint loads every row into memory. Render
  restarted the API, and `/api/health` returned 502 for about two minutes
  (per the incident session's prod logs, #2965). Do this instead:
  - Run every call serially, with a plain `for` loop and no `&`.
  - Query only the kid profiles (5–7), and request ONE day per
    `usage-by-app` call (`from == to`), looping day by day. Once #2970 (for
    #2965) merges, the server rejects longer ranges with a 400.
  - Check `/api/health` before retrying anything that returned a 502.
  - If a device's `recent-apexes` call fails, the profile-level
    `usage-by-app` row already covers that device, so don't retry it in a
    loop.
- **2026-11-03 (#2962)** — **A product delivered inside another templated
  platform gets documented there, not templated.** enVision Math is Savvas
  courseware inside Savvas Realize: no host of its own in vendor docs or
  traffic. A second template on the same hosts would split one budget
  between two apps. Record it in the host platform's template comment so a
  later grep for the product name finds the decision. Don't rename the
  host app's `name:` to mention it: `AppReconciler` sets an app's name only
  on create (`repo.create(t.name, ...)`), so a rename reaches new installs
  only and existing rows keep the old name.
- **2026-11-03 (#2962)** — **School vendors publish allowlists that are
  mostly OTHER vendors' services.** The i-Ready PDF lists Learnosity,
  Vidyard, 3Play, Gainsight, Box and bare CloudFront distributions next to
  `*.i-ready.com`. Take only the vendor's own apexes, and confirm each with
  `dig NS`, a cert check and a `<title>`. A district-branded SSO host
  (`classlink.<district>.org`) is the district's, not the vendor's: skip it
  even when it's in traffic, since the catalog is shared across households.
  Savvas and ClassLink help-center articles are JavaScript-rendered and
  can't be fetched; mark anything sourced from search summaries as
  unverified in the evidence file.
- **2026-11-02 (#2955)** — **A prior pass's "skip, no content-facing
  sibling" verdict can flip the very next time a brand's usage grows —
  re-check every recent skip against this run's orphan list before assuming
  it still holds.** #2943 (2026-10-26) skipped CodeHS for exactly that
  reason, seeing only `scalinghub.codehs.com` (403, backend-looking). This
  pass's orphan sweep found `codehs.com` itself serving the real,
  title-confirmed site, plus three distinct per-exercise `codehs.me`
  sandbox subdomains (Vigenere cipher, Caesar cipher, letter frequency) —
  a real curriculum sequence. Templated as `codehs.yml` — though the
  authoring draft wrongly listed the bare `codehs.com` apex and `codehs.me`
  as hosts; both turned out to be shared-pool collateral (see the next two
  entries) and were dropped before merge. The six remaining CDN/backend
  subdomains still carry ~24 real minutes/30d, enough to justify the
  template on their own.
- **2026-11-02 (#2955)** — **A Cloudflare-bot-challenged candidate that
  can't be title-confirmed by `curl` is not permanently stuck — corroborate
  its purpose via independent THIRD-PARTY sources (company profiles,
  review sites) instead of the site's own claims, which you can't reach.**
  `coddy.tech` was left a watch-item at #2915 (2026-10-19) for exactly this
  reason. This pass confirmed it's Coddy, a real gamified coding-practice
  platform (4M+ learners per independent company profiles), and templated
  it as `coddy.yml` — the challenge page blocks automated verification, not
  the kid's real browser, so it's not itself a reason to keep deferring once
  purpose is otherwise confirmed.
- **2026-11-02 (#2955)** — **GOT THIS WRONG IN THE FIRST DRAFT, caught by
  independent review: a delegated zone (its own NS set, distinct from its
  parent brand's) is NOT automatically safe to list bare — the delegation
  argument from the `scratch.mit.edu` precedent (#2833) only holds when the
  delegated zone points at DEDICATED infra. `codehs.me` (CodeHS's
  per-exercise sandbox domain, `<slug>-<id>.codehs.me`, unenumerable) *is*
  its own Route53-delegated zone, but `dig +short codehs.me` resolves it
  into CloudFront's shared 99.84.118.x pool — the EXACT pool
  `arduino.yml`/`instructables.yml` EXCLUDE their own bare apexes over, not
  "accept" as the first draft of this entry claimed. Re-read those two
  files' own comments before citing them as precedent for a pool being
  safe — both say the opposite. When a candidate's only coverage path is a
  bare apex with no enumerable children, `dig` the apex's own A records
  before writing anything about its safety, delegation or no.
- **2026-11-02 (#2955)** — **An already-blocklisted brand can still have an
  un-blocked SIBLING apex (not a subdomain) that reaches its real content —
  check a blocklisted brand's own CDN/embed domain, not just its main
  apex.** `itch.io` has been in `games.yml` since early on, but `itch.zone`
  (itch.io's CDN/embed domain, confirmed via matching Cloudflare
  nameservers) is a different apex entirely, so the existing block doesn't
  suffix-match it — a kid could still load an embedded itch.io game's
  actual playable content via a direct `itch.zone` URL. Added `itch.zone`
  to `games.yml` alongside `itch.io`. When gap-checking, don't stop at
  "is the brand's main domain blocked" — check its CDN/embed sibling
  domains too, the same way an app template's host-set check does.
- **2026-11-02 (#2955)** — **Before listing a bare apex as a host, `dig`
  its own likely top-level subdomains (`blog.`, `status.`, `help.`,
  `support.`, `careers.`) — a suffix match sweeps them in regardless of
  whether you ever intended to cover them, and a brand's own blog/status
  page is routinely hosted on a wholly different third party than its main
  site.** The first draft of `codehs.yml` listed bare `codehs.com`; review
  caught that `blog.codehs.com` is WP Engine, `status.codehs.com` is
  Statuspage.io, and `help.codehs.com` sits on the same shared CloudFront
  pool as the already-excluded `codehs.me`. All three would have ridden
  into the drop set under the apex. Fixed by excluding the bare apex
  entirely (same move `canva.yml` makes for `canva.com`) and accepting the
  residual: real traffic to the literal apex — which was this app's single
  largest orphan host — goes unattributed. Add this `dig` check as a
  standing step whenever a candidate's content genuinely lives on its bare
  apex (most don't — most templates already list only specific
  subdomains, which is why this trap is rare in the existing catalog).
- **2026-11-02 (#2955)** — **A project-specific hostname is not the same
  thing as a dedicated IP — don't use "this subdomain name is unique to the
  vendor" as a substitute for actually resolving it.** The first draft of
  `coddy.yml` kept `us-central1-coddy-15505.cloudfunctions.net`, reasoning
  that the project id in the hostname made it dedicated, by analogy to
  `amazon-telemetry.yml`'s `unagi.amazon.com`. Review `dig`'d it:
  216.239.36.54, inside Google's shared 216.239.32.0/19 range —
  `canva.yml`'s own documented collateral risk for `ct.canva.com`. The
  amazon analogy doesn't transfer: `unagi.amazon.com` is distinctive
  because Amazon's own infra answers it on Amazon's own IPs; a Cloud
  Functions / Lambda / Cloud Run hostname is a vendor-platform tenant
  slot — the project id disambiguates the TENANT, not the IP pool
  underneath it, which the hosting platform still shares across all its
  tenants in the region. Treat any `*.cloudfunctions.net`,
  `*.run.app`, `*.lambda-url.*.on.aws`, or similar managed-platform
  hostname as Class-1 shared-pool risk by default, and `dig` it before
  trusting a specific-looking name.
- **2026-11-02 (#2955)** — A single play session (one game, ~6 min, no
  repeat) reads as below the engagement bar even for a well-known, genuinely
  popular free browser game (PolyTrack / `kodub.com`) — don't let "this is a
  real, non-sketchy indie game" substitute for the recurring-engagement
  check the Scholastic Book Clubs precedent (#2740) established. Left as a
  watch-item; revisit if traffic recurs.
- **2026-10-26 (#2943)** — **A thin cluster can be a real app rather than a
  beacon when it spans two DIFFERENT apexes of one vendor — don't require
  all hosts to share one apex before trusting the shape, but don't rest the
  same-vendor claim on name-similarity alone either.** GDevelop (a no-code
  game-creation engine, same category as `scratch`/`tinkercad`) showed only
  34 combined proportional minutes across `gdevelop.io` (the editor,
  title-confirmed), `public-game-resources.gdevelop.io` and
  `resources.gdevelop-app.com` — two different apexes (`gdevelop.io` vs
  `gdevelop-app.com`) for one vendor's editor + CDN split. What actually
  established the two apexes are one vendor's (not just the #2753 whois-trap
  shared-Cloudflare-edge coincidence) was a direct link: gdevelop.io's own
  homepage embeds a "games-showcase" section whose images are served from
  `gdevelop-app.com/games-showcase/images/…`. The `freckle`/#2596 and
  `serato`/#2331 "diversity over volume" precedent already covered
  multi-subdomain-one-apex cases; `plex.yml` (#1705) already covers a
  two-apex case too (`plex.tv` control plane + `plex.direct` media bytes) —
  this is not the first candidate to cross an apex boundary, just the first
  one that needed an explicit ownership check (gdevelop.io's) rather than
  the operator's own prior knowledge (Plex) to make the pairing legitimate.
- **2026-10-26 (#2943)** — **An `api.`/infra-looking single host for an
  otherwise-legitimate school platform is still a skip without a
  content-facing sibling, even when the main brand is well known and
  clearly real.** `scalinghub.codehs.com` (CodeHS, a genuine K-12 CS
  platform) answered 403 on plain AWS IPs with no page body — no
  `codehs.com`/`www.codehs.com`/editor host anywhere in the same window.
  Don't let "I recognize this brand and it's clearly legitimate" substitute
  for the #1922 content-host check; a brand being real doesn't mean the
  *specific observed host* is where a kid's browser actually goes.
- **2026-10-26 (#2943)** — **A single-host, single-session school SSO/
  portal candidate (`ic.svvsd.org` → Infinite Campus, a different vendor
  from the already-templated `classlink.yml`) stays a watch-item below
  `classlink`'s own bar (76 min / 12 subdomains) rather than getting its own
  template at 15 min / 1 host / 1 presence session.** The #2908
  "different vendors, not interchangeable" precedent licenses a SEPARATE
  template for a different SSO vendor — it doesn't lower the volume bar for
  shipping one. Keep the two questions (same-function-different-vendor →
  separate template; is there enough volume to template at all → the
  ordinary bar) independent.
- **2026-10-19 (#2915)** — **A brand's digital-experience footprint can
  migrate to a whole new apex family over time, and the gap hides from a
  simple `_index.yml` diff because the OLD app slug still looks covered.**
  `lego.yml` (written at #1815) scoped the Builder app to `lego.com`/
  `services.lego.com`/`apps.lego.com`; this pass's orphan sweep found a
  second generation of LEGO kids products — "Kids Mini Games", "Brick Kit
  Studio", "Avatar Site", "LEGO | Cube" — all living on `legogroup.io` /
  `thelegogroup.com`, apexes the original pass never saw. None of this shows
  up by diffing `_index.yml` slugs against observed apexes, because the
  `lego` slug "exists" — it only shows up by reading the ACTUAL orphan host
  list and asking, for every surviving candidate, "is this brand already
  templated under a different domain?" **When a major, frequently-updated
  brand (LEGO, any big platform) shows a new cluster that LOOKS unrelated to
  its existing template, `curl` the title before assuming it's a different
  company** — all four of these hosts answered with first-party LEGO
  product titles on the first request. (Two more backend/CDN hosts in the
  same cluster, `bff.`/`cdn.kids-creations.legogroup.io`, don't serve
  titled pages — they're APIs — and were confirmed live by HTTP status
  instead.)
- **2026-10-19 (#2915)** — **An overlapping CloudFront `/24` across unrelated
  brands is NOT a demonstrated collision by itself — check the actual 4-tuple
  of IPs, not just the range.** This pass almost excluded four live,
  title-confirmed LEGO hosts because they resolved into the same `99.84.118.x`
  /24 that `arduino.yml`/`instructables.yml` flag, and almost repeated the
  mistake with LEGO/MathWorks/Savvas hosts on `18.154.101.x` and
  `99.84.105.x`. In every case the SPECIFIC four IPs each host answered with
  were disjoint from the other brands' — same CDN provider's address space,
  different distribution. `bricklink.yml` and `sportys.yml` already
  established this as the accepted Class-2 latent risk, not a Class-1
  strip-it signal; this pass is the first to spell out the actual test:
  **diff the 4-tuples, not just the /24 prefix, before treating "same range as
  an existing template" as a reason to exclude a dedicated-bytes host with no
  alternative.**
- **2026-10-19 (#2915)** — **ClassLink (and by extension any school SSO/
  LaunchPad vendor — Clever is the other common one) is the same
  display-cleanup class as Blocksi/GoGuardian, but a DIFFERENT function**:
  those two are passive content filters; an SSO portal is how the district
  routes the student INTO their actually-assigned apps, so it shows up as a
  single-sign-on identity host (`myapps.<vendor>.com`, "My Apps" title) with
  real recurring minutes (~76 min/30d here) that has nothing to do with
  content filtering. Check for both vendor classes separately — a
  Chromebook profile can have a content filter AND an SSO portal AND no
  overlap between their learnings.
- **2026-10-19 (#2915)** — A Cloudflare bot-challenge ("Just a moment...")
  blocked clean title verification of a candidate (`coddy.tech`, a plausible
  kids'-coding-education site, ~26 min/30d) over BOTH HTTPS and plain HTTP.
  Per the `rebrickable.com` precedent (#2774) this means inconclusive, not
  dead — but with no other way to positively confirm the site's purpose this
  pass, it stayed a watch-item rather than being templated on partial
  evidence. Re-check next pass; the Cloudflare challenge may not always
  trigger for this UA/IP.
- **2026-10-12 (#2908)** — **Chromebook content-filter/monitoring vendors
  (Blocksi, GoGuardian) are a recurring display-cleanup class distinct from
  utility pings and widget polling**, and worth checking for on every pass
  that includes a school-managed Chromebook profile. Both run as background
  Chrome extensions pushed by district MDM — not something a kid chooses to
  use, and not overridable by the operator (school-side filter rules win) —
  so they're attribution-only like `icanhazip`/`weather`/`onenote`, never a
  blocking/time-limit target: blocking either risks breaking the
  Chromebook's compliance with district policy. Unlike the icanhazip/ipify
  merge, these stayed as **two separate templates** — different vendors,
  not interchangeable instances of one function — even though they're the
  same functional category. Grep for `blocksi`, `goguardian`, and other
  classroom-management brands (Securly, Lightspeed, ContentKeeper, Linewize)
  on any profile with a school Chromebook; they tend to cluster into a
  handful of FQDNs under the vendor's own single-purpose apex, which is
  usually safe to list bare (not a shared platform) once you've confirmed
  the backend IPs aren't on a shared anycast/CDN pool.
- **2026-10-12 (#2908)** — **A single-event download from a standardized
  state-testing platform (Pearson TestNav, DRC INSIGHT/eDirect) is a
  skip-with-note, not a template**, for the same reason as the Scholastic
  Book Clubs skip (#2740): low `presenceSeconds` relative to
  `proportionalSeconds` on exactly one orphan row reads as a one-time
  administered test session, not something the kid returns to. Watch for
  this pattern (one row, presence << proportional, a known assessment-vendor
  domain) before spending a template on it; revisit only if a later pass
  shows the same host recurring across multiple days.
- **2026-10-05 (#2833)** — **The measurement host sits INSIDE the enforcement
  plane, so a `curl` that fails is evidence about US before it is evidence about
  the site.** `scratchfoundation.org` was written up twice and wrong twice —
  first "no answer", then "HTTPS presents a self-signed cert, so no page
  served". The self-signed cert was `CN=block.wifihaven.local`, and
  `curl -k` returned our own block page redirecting to
  `app.wifihaven.net/blocked?host=scratchfoundation.org&mac=…`. The site was
  fine; this household was dropping it (and had stopped hours later — see the
  timestamp rule in Step 2). **Before writing anything about a
  candidate's HTTP/TLS behaviour, check the cert subject** — one
  `openssl s_client … | openssl x509 -noout -subject -issuer` — and run a
  control host from the same machine to tell host-specific interception from a
  blanket proxy. A bare HTTP status is not trustworthy from inside the plane;
  this is the AGENTS.md anti-pattern wearing new clothes, and every
  `curl`-the-title check in this skill inherited the flaw. **Fixed in the step,
  not just logged**: Step 2 now ends with a *Verifying a candidate* block
  carrying the cert check, the body check and the control.
  **Corollary the same finding exposed: the #1983 overlap grep is narrower than
  it reads.** `grep` over `api/resources/blocklists/` covers the curated,
  repo-authored lists ONLY — a FETCHED blocklist, an `extraBlocked` entry or
  `blockIpOnly` is invisible to it. A clean grep plus a host that is demonstrably
  being dropped is not a contradiction. Say which check you ran, and when a
  candidate looks dead, suspect our own drop before the site.
- **2026-10-05 (#2833)** — **An NS DELEGATION is the strongest
  apex-vs-FQDN argument available, and it is the one test no prior pass had
  run.** Scratch lives at `scratch.mit.edu`, under a shared university apex, so
  the issue's whole concern was the #1636 over-drop shape. What settled it was
  not traffic and not an IP comparison but `dig +short NS`: MIT's `mit.edu` zone
  is on Akamai nameservers and delegates `scratch.mit.edu` to its own Route 53
  set, which MIT's own authoritative server confirms. That makes the whole
  subtree administratively the app's by construction — so ONE FQDN entry is both
  sufficient (suffix matching covers every child) and tight (nothing else in the
  parent is reachable). **Add `dig +short NS <candidate>` and `dig +short NS
  <parent>` to the per-candidate checks.** It is stable, checkable, and
  satisfies the `youtube.yml` standard where a pool-overlap claim cannot. The
  same command also found `ocw.mit.edu` is a SECOND independently delegated zone
  on a different Route 53 set — a present demonstration that the parent is
  multi-service, not a hypothetical.
- **2026-10-05 (#2833)** — **When every observed host of a brand is a child of
  one FQDN, list that FQDN alone and do not enumerate.** All ten observed Scratch
  hosts (`scratch`, `api`, `projects`, `assets`, `cdn.assets`, `cdn`, `cdn2`,
  `uploads`, `backpack`, `clouddata`) sit under `scratch.mit.edu`; enumerating
  them adds zero coverage and rots as the brand adds subdomains. It also resolves
  the Class-2 shared-CDN tension in one line rather than per host: five of those
  lanes CNAME to `d.sni.global.fastly.net`, so an enumerated set would have
  tempted someone to either strip them (defeating the block, losing 53% of the
  app's proportional time) or pin the Fastly target (which rots). The delegated-zone
  entry keeps the branded names in and the shared names out by construction.
  Check the attribution bound before relying on this: `apexTails(maxHops = 5)`
  found the entry on the 3rd tail of the deepest observed host, so there is
  headroom here — a deeper anchor would need the `amazon-telemetry.yml` warning.
- **2026-10-05 (#2833)** — **A 404 from the favicon service is not durable, so
  one reads as "this domain has no icon" when it has one.** The #2762
  entry warns that `icons.duckduckgo.com/ip3/<d>.ico` answers 404 with a generic
  placeholder for domains it does not know. The inverse bit it: `mit.edu` came
  back 404 with a 1,478-byte PNG on the first request and HTTP 200 with a real
  15,406-byte icon minutes later, and a template comment had already been
  written around the 404. The 404 did not reproduce in five subsequent
  requests and **the cause is unknown** — resist naming one; an earlier draft
  guessed "cold-cache miss" and that guess is not established. The
  prescription stands on the observation alone: **request a 404 a second time
  before writing anything about it**, and never let an icon's availability
  carry an argument a reader cannot re-check. The independent review caught
  this one.
- **2026-10-05 (#2833)** — **A per-profile orphan table does not sum the way a
  reader assumes, and three published figures in this pass were wrong because of
  it.** `orphanHosts` rows are per-(profile, host) and the minutes come out of
  `proportionalSeconds`, so flooring each cell loses up to a minute per row (236
  vs the true 242 here) and a cell is one profile's share, not a host total — a
  54-minute cell got written up as "the largest single orphan host" when another
  host totalled 72 across profiles. **Compute every headline figure from raw
  seconds, state the per-host totals separately from the per-profile cells, and
  prefer a share (53% of the app's time) over a derived minute count that a
  reader will try to add up.** All three slips landed in the PR body, the
  template comment AND this log before review found them, which is the real
  lesson: a figure copied into three artifacts is wrong in three places.
- **2026-10-05 (#2833)** — **State the scope of an exclusion honestly: a
  structural trap is not an observed one.** Swept all 30 devices on the roster
  over 90 days: every byte under `mit.edu` was `*.scratch.mit.edu`, on the five
  devices that had any — no other MIT hostname appeared anywhere. (Sweep the
  WHOLE roster before writing a claim like that; the kid-device sample the rest
  of the pass is built on cannot support it.) So the apex exclusion prevents a
  LATENT collateral trap; it does not fix something that was happening. Writing it as an observed
  incident would have been the overclaim this log keeps catching. The structural
  argument (both matchers are pure suffix tests, enforcement is IP-layer) is
  enough on its own and does not need inflating.
- **2026-10-05 (#2833)** — **"Is this app background or engagement?" is now a
  question a template must answer in prose, because the catalog has both kinds
  and they look alike in YAML.** After `icanhazip`/`ipify`/`weather`, a
  single-host template with a utility-ish name reads as display-cleanup by
  default. Scratch is the opposite — a kid building a project is engagement whose
  time belongs in a budget — so the template says so explicitly, names the
  background classes it must NOT be added to (`InfraHosts.cloudBackground`), and
  says not to re-document it the way those three are. **Write that paragraph into
  every new template from here on, in whichever direction applies**; a later pass
  reading only the host set cannot tell.
- **2026-10-05 (#2833)** — **Decide third-party mods of a brand explicitly, and
  let zero traffic be the deciding evidence rather than a reason to skip the
  question.** TurboWarp (+ `packager.`) and PenguinMod are live sites
  (HTTP 200, confirmed titles) that run Scratch projects, but they are other
  operators' sites; `scratchjr.org` is the same foundation's separate tablet
  product. None had a single byte in the 90d sample across all devices, so all
  three stayed out — mods excluded outright (they would bill another site's time
  to this budget; each gets its own template if it ever shows traffic), ScratchJr
  recorded as a watch-item. `curl` the title of each candidate even when you
  intend to exclude it: it costs one command and it is what distinguishes "other
  people's business" from "a lane of this app".

- **2026-09-28 (#2811)** — Delivered the two display-cleanup candidates #2805
  left (`weather`, `ipify`) plus a real gap the byte table would have hidden:
  **OneNote for the web** (~2.7k orphan min, no app). Things this pass taught:
  - `usage-by-app` orphans are `{host: {type: "fqdn"|"ip", value}, proportionalSeconds,
    presenceSeconds}`, so filter literals with `select(.host.type=="fqdn")`
    instead of the `:`/digit regex; aggregate the four kid profiles' files with
    the same `jq | awk` shape as Step 0. `GET /api/profiles` rows are nested
    under `.profile` (same trap as `/api/apps`), and `/api/devices` gives the
    profile id but no kid flag: profiles 1 (Kids) and 5-7 held all the signal.
  - **Office Online is one shared front door.** `onenote.officeapps.live.com`,
    `oauth.officeapps.live.com` and `common.online.office.com` all resolve via
    `app-geo.wac.trafficmanager.net` to the same 52.108.8.x addresses, which
    front Word/Excel/PowerPoint Online too, so a OneNote block/allow has
    collateral in both directions (`onenote.yml` documents it). Pattern used:
    the app-specific hosts in `hosts:`, the Office backing hosts in
    `shared_hosts:` (co-presence credit; never a drop-set member, but in
    Allowed mode they ARE carved into `extraAllowed`), and the
    identity hosts (`login.live.com`, `login.microsoftonline.com`,
    `storage.live.com`) left out entirely.
  - Scope a small-utility app to its `api.` hosts when the apex has a
    `www` on a shared pool: `www.ipify.org` sits on the CloudFront 99.84.118.x
    pool `arduino.yml` already flags, `api.ipify.org` does not.
  - Display-cleanup weather: `api.weather.com` CNAMEs to Fastly's shared edge, so
    it ships for attribution only (same wording as `icanhazip`). Apple
    WeatherKit is platform infra, skip. Unity SDK analytics
    (`collect.analytics.unity3d.com`, `cdp.cloud.unity3d.com`, ~5k min) is the
    largest remaining non-platform orphan and is skipped as shared-SDK
    telemetry; revisit only if a per-game scoping appears.
  - macOS shell gotchas in Step 0/5: no `timeout` binary; BSD `sed -i` needs
    `-i ''` and does not do `{a,b}` brace expansion in paths. Prior pass issues
    (#2774/#2790/#2805) carry no board Epic, so none was set here.

- **2026-09-21 (#2805)** — A no-cluster pass is still worth the `orphanHosts`
  read: the top of the list was ~all platform infra, ad-tech and shared
  IP-check utilities (`ipv4.icanhazip.com` is #1 at ~18k min; `api.ipify.org`
  too) — not real apps, but per the operator they now get display-cleanup apps
  (Step 2); `icanhazip` shipped, `ipify`/weather are candidates next pass
  (`weather.com`/`weatherbug` show large bytes, 376 MB, but are background
  widget polling). Dedicated-address check for a small brand: amateur
  radio's `hamstudy.org` resolves into AMPRNet 44.x (dedicated, no collateral);
  operator then asked for it as an app despite the sub-bar volume — an explicit
  operator ask overrides the engagement bar.

- **2026-09-13 (#2778)** — **A shared-pool host-set has TWO collateral
  directions, and every pass so far has only reasoned about one.** The
  `eb_`/over-drop argument is the reflex. The other one is worse: `extraAllowed`
  beats every drop it reaches (#421) and the `AppMode.Allowed` branch of
  `ProfileAppDispositions.enforcement` carves such an app's hosts into it — so
  allowing an app whose host sits on a shared pool carves EVERY tenant of that
  pool out of the category lists, the per-host drops AND the whole-MAC blocks on
  that MAC. **Do not flatten the modes together**: a `TimeLimited` under-cap
  carve is gated on `!state.blocked` (#1980), so it beats the category and
  per-host drops but stays subordinate to pause / schedule / daily-limit; and a
  Hard pause zeroes every per-profile carve (#1418). For GitHub Pages that
  means `*.github.io`, which is a common home for web proxies and
  unblocked-games mirrors. The #2369 / #2601 shape in mirror image, on a
  platform no Google-oriented ban list catches. **When you write a collateral
  paragraph, write both directions — Blocked over-drops, Allowed over-permits —
  and say which narrowing fixes both.** Two drafts of this entry got it wrong
  and the independent review caught both: the first omitted the allow direction
  entirely, the second said TimeLimited "does the same" as Allowed.

- **2026-09-13 (#2778)** — **GitHub Pages is a demonstrated-sharing origin, and
  it is the static-hosting analogue of `shops.myshopify.com`.** Every Pages site
  — custom domain or `*.github.io` — answers on the SAME fixed global four
  addresses `185.199.108-111.153`, stable across repeated lookups
  (`emojikitchen.dev`, `xsalazar.github.io`, `pages.github.com`, `jekyllrb.com`,
  `bootstrap-vue.github.io` all returned the identical set). Note the CNAME test
  alone does NOT catch this: `www.emojikitchen.dev` CNAMEs to
  `xsalazar.github.io`, an ACCOUNT-scoped name that looks like the accepted
  `eaglercraft-99f.workers.dev` precedent. The addresses are what give it away,
  so **run both tests** — platform-wide CNAME target, and identical A records
  across unrelated sites. Same shape to check for: `*.netlify.app`,
  `*.pages.dev`, `*.vercel.app`, `*.surge.sh`.
- **2026-09-13 (#2778)** — **AWS API Gateway collateral is REGIONAL, so check
  the region before calling it shared.** `backend.emojikitchen.dev` CNAMEs to
  `d-….execute-api.us-west-2.amazonaws.com`; the kid devices' three other
  `execute-api` endpoints are all us-east-1, a different regional edge with a
  different address pool. Record the REGION, not the addresses — the ones
  observed here rotated within a day. A blanket
  "API Gateway is a shared vendor pool, skip" would have been wrong here — the
  regions don't overlap, so it stays README Class 2 (latent), not Class 1.
- **2026-09-13 (#2778)** — **"Demonstrated collateral" is not automatically
  "skip" — that conclusion only follows when a collateral-free host exists to
  fall back to.** `emojikitchen.dev` has no dedicated-bytes host at all: the
  front-end is GitHub Pages, the back-end is API Gateway. Skipping would have
  shipped nothing while the kid kept using it unseen. What actually resolved it
  is that **attribution is hostname-based and carries zero collateral**, so the
  visibility half of a template is always safe even when the block half is
  compromised. Ship, document the collateral at the same volume as the headline
  exclusion, and name the narrower host-set an operator can edit to if they want
  zero collateral (here `backend.` alone: mashups stop, page loads, Pages pool
  never enters the drop set, at the cost of 28 of 35 attributed minutes).
  Operator host edits win over the seeder, so that guidance is actionable.
- **2026-09-13 (#2778)** — **Look-alike domains around a brand are mostly other
  people's businesses — check what each one SERVES before listing it.** Of six
  emoji-kitchen-shaped domains, one was the real site, three were unrelated
  operators' own emoji products, one did not answer, and `emojikitchen.io` was
  squatted and serving a Vietnamese football-streaming page. Padding a host-set
  with untrafficked look-alikes to "cover the brand" would have put a stranger's
  streaming site into a kid's app budget. `curl` the `<title>` of every
  candidate; it takes one command and it is the whole check.

- **2026-09-11 (#2774)** — **First pass driven by `orphanHosts`, and the method
  works: it put the single highest-value finding at the top of the list instead
  of buried in a byte table.** `www.youtube-nocookie.com` — YouTube's
  privacy-enhanced EMBED domain — was 799 unattributed proportional minutes and
  had been missing from `youtube.yml` since the template was written. A
  byte-ranked `recent-apexes` sweep had missed it across many passes because
  31.9 MB is unremarkable; time-weighted, it was the biggest genuine gap in the
  catalog. **When a brand serves the same content from a second domain for
  privacy/embed/no-cookie reasons, that domain is a host-set gap by default** —
  check for `-nocookie`, `-static`, `embed.` and regional-privacy variants of
  every already-templated brand.
- **2026-09-11 (#2774)** — **A shared multi-tenant ORIGIN is disqualifying in a
  way a shared CDN edge is not, and the allow side is what makes it bite.** Two
  unrelated shops in this household's own traffic — `mouldkingcorp.com` and
  `thetraindepartment.com` — both CNAME to the literal hostname
  `shops.myshopify.com` and answer on the identical `23.227.38.74`. The usual
  argument against templating them is the `eb_` one `arduino.yml` makes for its
  own store, but the stronger one is the ALLOW side: per #1899 the block side
  takes distinctive hosts only, while the under-cap carves take the full set, so
  the shared address reaches `ea_` — and `extraAllowed` beats every drop it
  reaches (#421). **Do not try to write the exact scope from memory: two
  successive drafts of this entry got it wrong and review caught both.** What is load-bearing for the skip is just
  that the carve exists and reaches the `bl_`/`eb_` drops. If a future decision
  actually turns on the precise scope, read `PolicyService.computeBlockRules`
  and `ProfileAppDispositions.enforcement` — the gates that kept getting missed
  are `val timeLimitedUnderCap = if (state.blocked) Nil else
  timeLimitedUnderCapHosts(state)` (`:1506-1507`),
  `if (isHardPause) Nil`, which zeroes all the PER-PROFILE carves together,
  Allowed-mode included (`:1509-1511`, #1418) — `global.extraAllowed` survives it
  by design (`:1486-1497`), though an app template's hosts never land there, `capGroups = perApp.filter(_.mode == AppMode.TimeLimited)`
  (`ProfileAppDispositions:53-54`) which makes the exempt carve TimeLimited-only
  even with `exemptFromDaily` set (#2747), and `suppressedByScheduleToggle`
  (`:145`, #1679). The `eb_` half bites regardless of any of this — a brand host
  is distinctive, so it lands there too.
  **Before templating any brand, resolve `www.<brand>` and check whether the
  CNAME target is a platform-wide hostname** (`shops.myshopify.com`,
  `*.hosted-by-discourse.com`, `*.zendesk.com`, `wp.wpenginepowered.com`). If
  two unrelated candidates in your own sample land on the same address, that is
  demonstrated sharing, not a hypothetical — and it is the strongest skip
  argument available. Contrast Cloudflare's 104.26/172.67: multi-tenant too, but
  ordinary accepted Class 2, and no address in the sample was shown serving a
  second unrelated site.
- **2026-09-11 (#2774)** — **A third of orphan time (33.7%, 48,079 of 142,672
  minutes across the kid profiles) is bare IP literals — 1,093 distinct
  addresses, nearly all IPv6 Google/Apple/Akamai.** Budget for this when reading
  an orphan list: the denominator is not all catalogable, so "what fraction of
  screen time is unattributed" overstates how much the catalog can ever fix.
  Filter literals out before ranking candidates (`$3 ~ /:/ || $3 ~ /^[0-9.]+$/`)
  or they crowd the top. **Do not diagnose this inside a catalog pass** — some
  literal share is expected by design (`blockIpOnly` exists for destinations with
  no attributable hostname) and #1796's v6 fixes are merged, so it is not simply
  that bug. Filed as #2775 with first steps rather than guessed at.
- **2026-09-11 (#2774)** — Two smaller traps this pass hit. A Cloudflare
  bot-challenged site (`rebrickable.com` returns "Just a moment…" / HTTP 403 to
  `curl`) looks dead to a fetch-based check but is perfectly healthy — say so in
  the template so the next author doesn't "fix" a live app. And when an issue
  number is needed in a template comment or evidence filename, **file the issue
  BEFORE writing them**: guessing the next number cost a repo-wide renumber this
  pass when the real number came back four higher than expected.
- **2026-09-11 (#2762)** — **There is a server-side gap list; stop deriving it
  by hand.** `GET /api/profiles/<id>/usage-by-app?from=YYYY-MM-DD&to=YYYY-MM-DD`
  (`UsageRoutes.scala:150`; `from` defaults to today, `to` defaults to `from`)
  returns `apps[]` — what IS attributed, with per-host `proportionalMins` — AND
  `orphanHosts[]`: every host carrying real time that **no app covers**, each
  with `proportionalSeconds`/`presenceSeconds`. That is precisely the Step-1
  gap-check, computed by the server, and it beats diffing `recent-apexes`
  against `_index.yml` by hand because it is already time-weighted. **It is NOT
  a clean "uncovered hosts" list, though** — per #1898 (`UsageRoutes.scala:801-807`)
  a host declared under a template's `shared_hosts:` still contributes its
  *unattributed* span to the orphan bucket, possibly alongside its own app row.
  Mechanically (`allocByHost`, `UsageRoutes.scala:724-740`) there are TWO ways a
  host gets the `None` key, and only the first is the obvious one:
  `distinctiveAppOf(h)` returns `Option[AppId]` (`:603-604`) and yields `None`
  for a host in no template — the ordinary uncovered-host orphan you are
  hunting for; and a host with a non-empty `sharedAppsOf(h)` (built from
  `mappings.filter(_.shared)`) goes through `allocateSharedHostSeconds`, whose
  `None`-keyed allocation is the #1898 leftover. A plain `hosts:` entry that
  matches a template resolves to `Some(appId)` and never orphans. So the trap is
  narrow but real: a `shared_hosts:` host can look like a gap while already
  being in the catalog. So always confirm a
  promising orphan is genuinely uncovered (grep `_index.yml` and the
  `*.yml` host-sets) before authoring an app for it, or you will ship a
  duplicate of an app that already exists. Use it to
  FIND candidates, then `recent-apexes` to scope the host-set (it's the one
  that returns `subdomains[]`). Verified live this pass: with `amazon` and
  `sportys` merged and seeding on prod, `unagi.amazon.com` still showed up as an
  orphan at 55 proportional minutes — the exact gap the `amazon-telemetry` app
  closes. Expect Google/Apple platform infra to dominate the top of the list;
  that's the usual skip pile, not a finding.
- **2026-09-11 (#2762)** — **`HostMatch.hasApexMatch`'s 5-hop bound costs you a
  block-page REASON, never a drop — and mistaking it for the latter is the
  AGENTS.md anti-pattern in a new costume.** A draft of this entry claimed a
  blocklist-category apex deeper than five labels "stops matching on the
  enforcement side too." Inverted. `hasApexMatch` has exactly ONE production
  caller — `PolicyService.scala:1249`, inside `categoryBlock` under
  `decideDetailed` — and `decideDetailed` is reached only from
  `BlockedRoutes.scala:153` (the block page's reason) and
  `POST /api/router/decision` (`RouterRoutes.scala:181`), which **no agent code
  calls**. Category ENFORCEMENT is the `bl_`/`bl6_` nftables sets, populated one
  verbatim `nftset=/<host>/4#inet#wifihaven#bl_<id>,…` line per blocklist member
  (`blocklists.render_shards`; format at `render.lua:527-531`) — dnsmasq suffix
  matching, as unbounded as the per-host `eb_` path. `grep -rn 'apexTails\|maxHops'
  openwrt/files` returns NOTHING: the agent has no bounded tail walk anywhere.
  **Before writing that anything is bounded "on the enforcement side", check
  whether the code you are reading is even on the enforcement plane** — an API
  decision endpoint the router never calls is not. Resist the urge to write the
  tidy two-column taxonomy of which matcher is bounded and which plane it serves:
  five drafts of this entry tried, and every one mis-sorted something, because
  bounded-vs-unbounded (`apexTails` walk vs `matchesApex` suffix test) and
  API-vs-enforcement are INDEPENDENT axes: a matcher's boundedness tells you
  nothing about which plane it serves. If you need
  to know where a specific matcher runs, grep its call sites and read the
  enclosing function — don't consult a summary, including this one.
- **2026-09-11 (#2762)** — A PR you opened THIS session can merge while you are
  still working, which silently turns its branch into a dead branch: a follow-up
  commit pushed there is unreachable from `main` and ships nothing. This
  happened here — #2763 merged at 22:53:35Z and the `amazon-telemetry` commit
  was committed at 00:36:32Z, ~103 minutes later, onto the dead branch; only
  the review caught it. **Re-check
  `gh pr view <n> --json state` immediately before pushing any follow-up, even
  one to a PR you opened minutes ago** — the standing "never push to a merged
  PR's branch" rule is usually read as being about OLD PRs, and that reading is
  what makes this one easy to walk into. Recovery is cheap and lossless:
  branch fresh off `origin/main`, `git cherry-pick <sha>`, open a new PR
  referencing the old one.
- **2026-09-11 (#2762)** — On prod, `GET /api/apps` returns rows nested under
  `.app` (`{app: {id, slug, name, icon, iconType, templateId}, hosts: [...],
  assignments, blocklisted}`), NOT a flat app object — a naive
  `jq '.[] | select(.slug==...)'` silently returns nothing and reads as "the
  template didn't seed." Confirm a seed with
  `jq -r '.[] | "\(.app.id) \(.app.slug)"'` before concluding a deploy failed.
- **2026-09-10 (#2762)** — **A template's icon MUST be `icon_type: url` with an
  http URL** — `AppTemplatesSpec:271` pins it for EVERY starter template
  (#1041), so an `icon_type: emoji` template fails two tests even though
  `_README.yml` documents emoji as a valid type. Convention is
  `https://icons.duckduckgo.com/ip3/<domain>.ico`; check it actually returns
  200 first, because the service answers 404 with a generic placeholder PNG for
  domains it doesn't know (`a2z.com` and `amazon.dev` both do). When the honest
  favicon duplicates a sibling app's, take the duplicate — reaching for a
  different brand's icon to look distinct (the AWS logo, here) mislabels the
  app, and the NAME is what disambiguates in the list.
- **2026-09-10 (#2762)** — Telemetry hosts an app template deliberately EXCLUDES
  don't vanish; they surface as loose per-site rows on the device page, and at
  real durations (`unagi.amazon.com` 28m, `data.amazon.com` 24m). That is worth
  its own app rather than an extension of the brand's: a time-limited app's
  host-set is ONE aggregated budget (#1505), so folding telemetry into the
  shopping app would bill background chatter to the shopping budget, while a
  sibling app lets the operator see and budget it separately. **Ubiquity is the
  classifier** — `unagi`/`data`/`fls-na` on all eight devices is the tell that
  it's background infrastructure, not anyone's activity. Keep the split honest
  inside the new app too: ad surfaces go to `blocklists/ads.yml`, and experiment
  CONFIG/ROUTING (`weblab.a2z.com`) stays out of a "telemetry" app, because
  nothing reads a telemetry response but something does read config.
- **2026-09-10 (#2762)** — A CNAME sibling is NOT covered by its parent-looking
  name: `unagi.amazon.com` CNAMEs to `unagi-na.amazon.com`, but `matchesApex` is
  `host == x || host.endsWith("." + x)`, and `"unagi-na.amazon.com"` does not
  end in `".unagi.amazon.com"`. Both need listing; only `ipv6.unagi-na.` is a
  true child. Conversely, a suffix anchor is the ONLY way to cover hosts with
  randomized per-device labels — the Minerva device-telemetry endpoints are
  63-hex-labelled per device, so `minerva.devices.a2z.com` is not a shortcut but
  a necessity.
- **2026-09-10 (#2762)** — An operator-named pass ("create apps for amazon
  and sportys") still runs Step 0, just inverted: the traffic pull is no longer
  for *finding* candidates but for *scoping* the ones you were handed, and it
  is what turns a guess into a host-set. Here it produced the catalog's
  strongest apex-exclusion argument to date — every host that made the case
  against a bare `amazon.com` entry (`aws.amazon.com`, `api.amazon.com`,
  `read`/`music`/`watch`/`apay-us`/`pharmacy`) was in this household's own 30d
  traffic, not a hypothetical from web research. **Don't skip the traffic pull
  because the operator already named the brand.**
- **2026-09-10 (#2762)** — Two apexes of the same brand can take OPPOSITE
  apex-vs-subdomain calls in one template, and the contrast is worth stating
  inline: `ssl-images-amazon.com` is listed as a bare apex (single-purpose
  static-image zone, every child is storefront imagery by construction) while
  `media-amazon.com` is not (its `metrics.` child is telemetry). The test isn't
  "apex or subdomain" as a house style; it's **how single-purpose the zone is**,
  which you can only answer by enumerating its observed children. **Rest that
  call on what the children ARE, never on an IP-pool-disjointness claim** — the
  first draft of this pass justified the `metrics.` exclusion as "a Fastly pool
  no kept host touches" and the independent review disproved it with one `dig`,
  because the kept hosts are DNS-steered across CDNs (Fastly included). A
  disjointness claim over CDN-fronted hosts is close to unfalsifiable; don't
  make one.
- **2026-09-10 (#2762)** — A brand's per-device subdomain split can be the
  whole classification: Sporty's showed 2.04 GB / 365 hits on Kid Laptop with
  `stream.videos`/`dl.videos`/`ye.courses` and NO `www` — pure course video from
  Sporty's Online Training, zero store browsing — while the adult device hit all
  five hosts including the shop. Per-apex bytes alone would have read this as
  ambiguous shop-or-courses traffic. **`recent-apexes` gives no per-subdomain
  byte split, so when a brand has both a kid surface and a parent-purchasing
  surface, diff the `subdomains[]` lists ACROSS devices** — the device that
  lacks the store host tells you what the kid actually uses.
- **2026-09-10 (#2762)** — A `dig` snapshot of a CDN-fronted host is a SAMPLE,
  not the host's IP set, and this pass got caught assuming otherwise twice.
  Amazon's `images-na`/`images-eu.ssl-images-amazon.com` and `m.media-amazon.com`
  were seen resolving through `c.media-amazon.com` to CloudFront in one minute
  and through Akamai (23.215.223.x) in another. So: resolve the whole chain
  (`dig +short` prints it), repeat it, and **never justify keeping or excluding
  a host with a claim about which pools it does or doesn't share** — describe
  the steering and rest the decision on what the host IS (app content vs
  telemetry vs shared vendor API), which doesn't move between lookups.
  Corollary, and get this one right: a host observed as a DIRECTLY-QUERIED name
  is worth its own entry — but NOT because "a CNAME target earns no
  attribution." That is false. #1344/#1346 fold a re-queried CNAME target back
  onto its branded chain head, and `each_candidate_host` walks that recovered
  head alongside the answered name
  (`openwrt/files/usr/lib/lua/wifihaven/dns_tail_sets.lua`). The real reason is
  that the alias edge is TTL-bounded (`resolve_head`) and capped at
  `max_aliases` with oldest-LEARNED eviction (`evict_oldest_alias`, which
  drops the lowest `seq` and is not refreshed on read) — both in
  `dns_log.lua` — so the fold-back is best-effort and an explicit entry is
  the reliable version. Two drafts of this pass asserted a mechanism instead of
  reading the agent code; **go read the Lua before writing "how attribution
  works" into a template comment.**
- **2026-09-10 (#2762)** — The prod traffic pull can be refused by the Claude
  Code permission classifier: the block lands on READING the credential
  (`prod_api_admin_password.md`), not on the API call — a plain
  `curl https://api.wifihaven.net/api/health` succeeds while the login command
  is denied. Splitting the read from the POST doesn't help. Say so and ask the
  operator rather than reshaping the command to slip past it; the fix is on
  their side (auto-mode setting or a Bash permission rule).
- **2026-08-31 (#2754)** — A brand-new template can ship with its own
  host-set gap: `arduino.yml` merged this same week (#2753) missing
  `login.arduino.cc` — the sign-in host every already-kept Arduino Cloud page
  (`app`/`create`/`cloud.arduino.cc`) links to directly. **When a template is
  brand new, don't just diff observed traffic against its host-set — `curl`
  the already-kept pages' own HTML and grep for same-apex hostnames they
  reference.** Byte/hit volume alone wouldn't have caught this: the gap is a
  broken user flow (can load the shell, can't log in), not a missing-bytes
  cluster. Also confirmed a zero-incremental-IP add is worth taking even with
  unconfirmed purpose: `builder.arduino.cc` resolved to the *identical* 4 IPs
  and `awselb`+CloudFront signature as the already-kept `api2.arduino.cc`.
  **Careful with the inference this licenses** — matching edge IPs prove the
  same CDN *edge*, not the same *distribution* (edge IPs are shared across
  many distributions within a PoP), so don't generalize this to "matching A
  records ⇒ same distribution ⇒ safe to add." What actually licenses the add
  is narrower and still correct: no IP *outside the already-accepted set*
  enters the drop set, which is all the collateral argument needs regardless
  of distribution identity.
- **2026-08-31 (#2754)** — Extended the "randomized-label subdomain = likely
  CNAME-cloaked third-party telemetry" tell (first noted implicitly via the
  `aayinltcs.arduino.cc` cluster this pass) as a general heuristic: a
  same-apex subdomain with a non-descriptive, non-brand-related label (no
  recognizable product/service name) paired with `api`/`evs`(events)/`t2`-style
  child names is analytics/tracking infra hiding behind a first-party domain
  to dodge ad-blockers — exclude it even when `dig` can't identify the actual
  vendor behind the CNAME. Server-side Google Tag Manager (`sgtm.<apex>`,
  resolving to an isolated Google Frontend IP with `x-cloud-trace-context` in
  the response headers) is the same call under a more legible name — both
  get the same disposition as `ct.canva.com` (a Google-routed click-tracking
  redirector found the same pass): tracking relay, not app content, exclude
  regardless of first-party hosting.
- **2026-08-31 (#2754)** — Autodesk's product family keeps producing genuine
  gaps even in a mature catalog: `instructables.com` (DIY/maker tutorials,
  same Autodesk family as the already-templated `tinkercad`/`thingiverse`)
  cleared the bar at just 8.1 MB / 18 hits. Its bare apex sits on AWS
  CloudFront's shared `99.84.118.x` pool — the *exact* pool `arduino.yml`
  already flags as collateral — while its two real subdomains each have their
  own dedicated CloudFront distribution. When a candidate's apex lands on a
  pool already named as shared-risk elsewhere in the catalog, that's a strong
  prior for scoping to observed subdomains over templating the bare apex,
  even before checking whether those subdomains have dedicated infra.
- **2026-08-24 (#2740)** — Another clean no-op: no new app, no host-set gap,
  no blocklist entry. Two new things worth recording:
  - `api.mcsrvstat.us` (7.8 MB / 89 hits, real recurring volume) is a **shared
    third-party Minecraft-server-status API** used by many unrelated
    sites/bots (web-confirmed) — not owned or branded by Mojang or
    Eaglercraft. Treat "single `api.` host, real bytes, but the *owner* is a
    generic multi-consumer service" as its own collateral class, distinct
    from both "vendor-API-with-no-branded-surface" (skip, e.g.
    `elevenlabs.io`) and "brand-dedicated infra for an app you already
    template" (extend the app's `hosts:`, e.g. the eaglercraft relay
    servers). The tell is ownership, not volume: don't add a shared-service
    apex to an app's host-set just because the app's users are the ones
    hitting it — confirm the *service itself* is brand-owned first.
  - `scholastic.com` (8.0 MB / 6 hits, spread thin across `clubs`/`ltm`/
    `sstats`/`webchat-customer`/`www`) is a parent/school book-ordering
    commerce flow (Scholastic Book Clubs), not a kid-facing recurring app —
    skip even though the byte count alone would clear prior "thin cluster"
    bars (cf. `serato`/#2331, `freckle`/#2596). When a candidate's real-world
    function is a parent/administrative transaction rather than something
    the kid personally engages with, that's disqualifying regardless of
    subdomain diversity or byte volume.
  - The device roster itself can rotate between passes (the #2129-era "Kid
    Mac" is gone; Prima's MAC changed) — always pull `GET /api/devices`
    fresh each run rather than reusing a MAC list from a prior evidence doc.
- **2026-08-14 (#2699)** — A #1705-era "watch-item" deferral can graduate
  years later on a plain re-check, not just a byte-growth trigger: `poki.com`
  was explicitly deferred in the original `poki.yml` comment as "marketing
  surface only... add it later if traffic shows otherwise" — this pass's 30d
  window showed `games.poki.com`/`poki-auth.poki.com`/`devs-api.poki.com`
  (real navigational + auth traffic), so it graduated along with two branded
  Poki CDN/GDN domains (`poki-cdn.com`, `poki-gdn.com`). **Grep every existing
  template's inline comments for "add it later" / "watch" / "if traffic
  shows" language before starting the traffic sweep** — those are standing
  TODOs the same as a skipped apex in a prior evidence doc.
- **2026-08-14 (#2699)** — Multiplayer/relay support infra for an
  already-templated browser game is a real host-set gap, not noise: three
  near-identical-byte-pattern apexes (`lax1dude.net`, `deev.is`,
  `shhnowisnottheti.me`, each ~69KB+23KB or similar paired hits) turned out to
  be Eaglercraft's WebSocket LAN-world relay servers (web-confirmed —
  `lax1dude` is the game's creator; the client tries its relay list in order,
  producing the matched-pattern byte pairs). Treat a cluster of thin apexes
  with matching byte/hit shapes as one signal, not N separate below-bar
  apexes — and route relay/infra hosts like this into the app's `hosts:` (not
  `games.yml`), same precedent as the existing account-scoped `workers.dev`
  entry: support infra for an app you already time-limit, not a new
  game-hosting mirror.
- **2026-08-14 (#2699)** — A communications/utility app (not games/social/
  entertainment) can still clear the app-catalog bar: `zoom.us` showed 213 MB
  / 95 hits on one kid device across `cdn.zoom.us` + `us.telemetry.zoom.us`
  only — no bare `zoom.us` or dated meeting-join subdomain. Byte volume
  consistent with real video-call media plus a non-trivial, non-single-burst
  hit count was read as genuine engagement (same "recurring shape over raw
  volume" bar as `serato`/#2331) even without a page-load host to point to.
  Don't require a literal "the kid navigated to this URL" host before
  templating — CDN + telemetry alone can be the right signal for an app whose
  UI is a native/embedded client, not a browser tab.
- **2026-08-14 (#2699)** — Host attribution for a shared-Google-content apex
  isn't just about GFE anycast IPs (the #1307/#1636 class): `ggpht.com`
  (`yt3.ggpht.com`, YouTube avatar CDN) was held out of `youtube.yml` even
  though the observed subdomain is YouTube-specific, because the bare
  `ggpht.com` apex is also used for Blogger image hosting and legacy Google
  Photos — the collateral risk is at the **apex** even when the **observed
  subdomain** looks brand-specific. When the README's Class 1 check passes at
  the subdomain level, still ask whether the apex itself is a shared Google
  content-hosting pool before adding it.
- **2026-08-14 (#2699)** — Local `mill api.test.testOnly` validation can be
  blocked by host contention severe enough (load avg 300+, seen this run)
  that a single-file compile takes an hour+ with near-zero CPU share. When
  this happens: kill the stuck run, re-verify the YAML/Scala changes by hand
  (no tabs, 2-space list indent matching sibling files, balanced quotes,
  `_index.yml` slug present, pinned test's `expected` set updated), and open
  the PR anyway rather than blocking indefinitely — CI runs on isolated
  runners and is the real gate. Note the skipped local validation explicitly
  in the PR description so the reviewer knows to lean on CI. (Also: if you
  background a `mill` invocation with a literal `cd <repo-root> && mill ...`
  inside a worktree session, double check the `cd` target is the **worktree**
  path, not the main checkout — the main checkout has none of your changes
  and the test would silently validate nothing.)
- **2026-08-03 (#2596)** — A "watch-item" flagged in a prior pass's evidence
  doc can graduate into a real gap: #2331 noted `eaglercraft.ru` at 1 hit/40
  bytes as "extend the app if it grows" — this pass it was 17.5 MB/10 hits, a
  clean confirmation. Similarly `youtubekids.com` went from "below engagement
  bar" (14.8 KB/1 hit, #2331) to a genuine multi-device pattern (16.6 MB/167
  hits across 3 of 5 kid devices) and was added to `youtube.yml`. **Always
  re-check prior passes' skipped/watch-item apexes against this run's
  traffic** — don't just scan for brand-new apexes; a below-bar apex from a
  past pass is a standing TODO, not a closed question.
- **2026-08-03 (#2596)** — `student.freckle.com` (Freckle by Renaissance, K-8
  math/ELA practice) surfaced at only 2.9 MB/7 hits — thin by byte volume, but
  the subdomain spread (`api`/`images`/`student`/`translations`/`tts`/
  `tts-assets`/`vendor-assets`) is what made it a genuine app rather than a
  beacon: a real page load pulls a dashboard + API + localized TTS audio +
  vendor assets, which a stray tracking pixel never does. When hit count is
  low, check subdomain *diversity/shape* as a substitute engagement signal.
- **2026-08-03 (#2596)** — A brand can have more than one adjacent apex where
  only one clears the bar: `freckle.com` templated, but sibling
  `renaissance.com` (parent company, 1 hit) and unrelated `readingeggspress.com`
  (different vendor, 2 hits, zero resolved subdomains) stayed watch-items. Don't
  fold a thin sibling apex into a new app's host-set just because it's
  topically adjacent — require its own evidence.
- **2026-07-27 (#2490)** — Another clean no-op: no new app, no host-set gap
  (LEGO's `thelegogroup.com` corporate-analytics exclusion reconfirmed).
  Clarified a latent trap in the gap-check method itself: a naive per-apex
  match against `_index.yml` host lists reports `apple.com` and `google.com`
  as "covered" because the aggregate apex traffic includes the templated
  sliver hosts (`ess.apple.com` for `imessage`, `play.google.com` for
  `google-play`) — but the vast majority of those multi-GB apexes is
  unrelated shared-platform traffic (App Store, Search, Drive, iCloud sync),
  not actionable. Don't read a large-byte apex matching an app slug as "fully
  covered" — check which specific host inside the app's template actually
  produced the match.
- **2026-07-27 (#2490)** — `apple.news` (only `c.apple.news`, a single
  content-delivery edge) is the same shape as `ess.apple.com`: one edge host
  for an OS-bundled Apple app, no independent branded surface. Treated as
  skip-with-note rather than templated, since iMessage's template was driven
  by an explicit operator ask (#1529), not just traffic presence — don't
  auto-template every single-edge Apple service that shows up.
- **2026-07-27 (#2490)** — `genius.com` traffic was 100% `assets`/`t2`/
  `librato-collector` (analytics/tracking subdomains), zero navigational
  lyrics-page hits — a reminder that a brand-name apex with real bytes can
  still be pure SDK/analytics collateral; check subdomain shape before
  assuming a page-view.
- **2026-07-20 (#2331)** — A mature catalog can still find a genuine new app in
  a low-byte, high-consistency cluster: `serato.com` (DJ software) was only
  8.9 MB / 106 hits, far below the multi-hundred-MB clusters that usually
  trigger a new template, but the hit *pattern* (spread across license checks,
  rewards, notifications over the full 30d window — not a single burst) is what
  made it a real app rather than a one-off page load. Byte volume alone isn't
  the bar; recurring engagement shape matters as much for small clusters.
- **2026-07-20 (#2331)** — A brand's own short-link/CDN domain (`sera.to` for
  Serato) belongs in the app's host-set alongside the main apex when it's
  confirmed first-party (web search showed `a.cdn.sera.to` serving the vendor's
  own downloads directly) — same reasoning as `plex.direct` and the
  account-scoped `eaglercraft-99f.workers.dev` entry: a brand-dedicated
  subdomain of a shared platform is fine to include; the shared platform's
  bare/generic apex is not.
- **2026-07-20 (#2331)** — Existing-app host-set gaps keep recurring even on
  mature apps: `1password.yml` was missing `agilebits.com` (1Password's legacy
  company-name domain, serves the extension's favicon/icon cache) and
  `1passwordusercontent.com` (encrypted vault attachments) despite being
  present on every kid device. When gap-checking a top-byte apex that maps to
  an existing app, also check whether *sibling* apexes tied to the same vendor
  (old company names, `usercontent`/`cache`/`cdn` variants) are traffic-visible
  but unlisted — don't stop at confirming the primary apex is covered.
- **2026-07-08 (#2129)** — A pass can be a clean no-op: not only ZERO new apps
  but ZERO host-set gaps either (unlike #2058, which found an existing-app
  mirror gap). Every apex with real kid traffic mapped to an existing app or
  `games.yml`, and the coverage sweep against per-app host-sets found nothing
  missing. When the traffic surfaces no cluster AND no gap, that IS the outcome
  — file the pass issue, ship the evidence doc + this Step-6 entry as a tiny
  skill-only PR, and don't force a marginal app.
- **2026-07-08 (#2129)** — `unity3d.com` is a trap: it surfaced at 1.6 MB but
  every observed subdomain was `*.mediation.unity3d.com` / `*-adq.` / `*.isx.` —
  Unity **Ads** RTB/mediation, not the game engine. Reinforces the #1922
  "classify by subdomain shape, not apex name" rule: `mediation`/`adq`/`isx`/
  `sync`/`prebid`/`rtb`/`exchange` = ad-tech, skip.
- **2026-07-08 (#2129)** — `media.tenor.com` (Google's embedded-GIF CDN,
  giphy-adjacent) and `api.elevenlabs.io` are collateral, not apps: a single
  `media.`/`api.`/CDN host with no branded web surface the kid navigates to is
  skip-with-note even if giphy/an-app exists for the same *category*. Tenor is a
  watch-item — template it alongside `giphy` only if real navigational traffic
  (not just embedded media) appears. Also: music-gear retail (`sweetwater.com`,
  `reverb.com`) is adult shopping, never a kid app.
- **2026-07-08 (#2129)** — LEGO sub-experience scoping (#1815) held up under a
  fresh 1 GB / 1089-hit sample: all observed building subdomains
  (`api.prod.{cobuild,dbix}.i.lego.com`, `*.services.lego.com`,
  `buggy.apps.lego.com`) suffix-match the 4 scoped entries; the uncovered
  `www`/`avatar`/`identity`/`consent`/`analytics` hosts are the correctly-
  excluded shop side. A scoped app needs no extension just because new
  subdomains appear — check whether they fall under an existing entry first.
- **2026-06-29 (#2058)** — A mature catalog means the typical pass yields ZERO
  new apps: every >1 MB uncovered apex was shared infra/CDN, ad-tech/RTB,
  shared corporate (Adobe/Autodesk), or analytics/support. The valuable finding
  was an **existing**-app host-set gap — a *mirror domain* of an already-templated
  game (`eaglercraft.com` vs the templated `eaglercraft.dev`) the kids hit but
  that was unattributed. Always run the coverage sweep against `_index.yml` slugs
  AND the per-app host-sets, not just slugs: a covered slug can still be missing
  observed brand domains. Extending an app's host-set is a fully valid pass outcome.
- **2026-06-29 (#2058)** — Distinguish a "game host" from an "unblocked-games
  proxy portal" before routing. A single-game mirror that serves the game
  directly (eaglercraft.com/play) extends the app; only multi-proxy / filter-bypass
  hubs (TitaniumNetwork stack, now.gg, duckmath) go to `games.yml`-only. When a
  brand the operator already chose to template as an app (#1705) shows a new mirror
  apex, keep it in the app for consistency — don't reclassify it to a blocklist.
- **2026-06-29 (#2058)** — YouTube-to-MP3 rippers (`ytmp3.gg`) surface as
  high-byte / very-low-hit (3.5 MB, 1 hit = one download). No clean piracy
  category list exists; treat as below-bar incidental and skip-with-note rather
  than forcing it into games/ads.
- **2026-06-23 (#1922)** — #1796 IPv6-attribution gap is FIXED (#1807/#1802
  merged); sample is no longer IPv4-biased. Step 0 caveat updated. A site #1815
  skipped as "below bar / IPv4-biased" (mathplayground.com, 181 kB → now 894 kB
  visible) became a legit app this pass — re-evaluate prior-skipped educational
  apexes now that v6 lands.
- **2026-06-23 (#1922)** — Watch for "game"-NAMED ad-tech: `games-to-run123.com`
  (`trk2-assets.`), `geektalesgames.com` (`tracker.`), `grandgamestech.com`
  (`api.` RTB) are tracker/RTB endpoints, NOT game sites — skip. Classify by the
  subdomain shape (trk/tracker/sync/prebid/rtb/exchange = ad-tech), not the
  apex's name.
- **2026-06-23 (#1922)** — A vendor-API backend hit ONLY at its `api.` host with
  no branded web app the kid navigates to (e.g. `api.elevenlabs.io` at ~50 MB) is
  shared-API collateral — skip, don't template. Bytes alone don't make an app.
- **2026-06-23 (#1922)** — "Unblocked games" framing extends past proxy stacks to
  single-game hosts: `emolingo.games` (Rainbow Obby) markets "works in restrictive
  school networks" and serves rotating numbered subdomains (`rainbowobbyN.`) — the
  evasion pattern. → `games.yml` apex block (suffix-matches all N), NOT an app.
- **2026-06-21 (#1815)** — Host entries can be subdomains; enforcement AND
  attribution both suffix-match the entry's own subtree (`HostMatch.matchesApex`),
  so you can scope an app to a sub-experience (LEGO Builder → `*.i.lego.com` +
  `services`/`apps.lego.com`) and exclude the brand's shop. Verified verbatim
  host flow through `Hostname.parse` → `ProfileAppDispositions` → `render.lua`
  `nftset=/<host>/`.
- **2026-06-21 (#1815)** — `recent-apexes?windowDays=&limit=` is the right traffic
  source: pre-grouped by apex with a `subdomains[]` list. Aggregate across kid
  devices by bytes with the awk one-liner in Step 0.
- **2026-06-21 (#1815)** — "Unblocked games" / filter-bypass / web-proxy portals
  (duckmath.org, holyunblocker.org, invisiproxy.com, titaniumnetwork.org, now.gg)
  go in `blocklists/games.yml` ONLY — they are block targets, NOT apps. Don't
  give a filter-evasion tool a daily time budget (operator decision). Harvest the
  proxy ecosystem a portal embeds (TitaniumNetwork: Holy Unblocker, InvisiProxy,
  Rammerhead, Ultraviolet/Scramjet) into the same list.
- **2026-06-21 (#1815)** — Prod v6 host attribution is broken (#1796); the byte
  sample is IPv4-biased. Always web-cross-check candidates; never infer "no
  traffic" from a quiet apex.
