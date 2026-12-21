# App-catalog pass — 2026-12-21 (#3079)

## Method

- Logged into prod (`https://api.wifihaven.net`) with the admin credential from
  local memory.
- `GET /api/devices` + `GET /api/profiles`: kid profiles are 5 (Quintus), 6
  (Prima), 7 (Octavius). Kid-profile devices: Arduino Nano R4 / Arduino UNO R4
  (profile 5, IoT microcontrollers — no browser traffic), Quintus Chromebook,
  Quintus iPad (profile 5), Prima iPad (profile 6), Octavius iPad (profile 7).
  Also pulled "Kid Laptop" (profileId `null`, per the #2998 precedent that a
  null-profile device can still be a real traffic source) — its top apexes
  were all platform infra or already-templated brands (lego, arduino,
  rebrickable, youtube), nothing new.
- `recent-apexes?windowDays=30&limit=500` per device, run **sequentially**
  (no `&`, no parallel fan-out) per the #2965 incident note.
- `usage-by-app?from=<day>&to=<day>` for profiles 5/6/7, one day at a time,
  sequentially, for the last 7 days (2026-12-15 .. 2026-12-21). Checked
  `/api/health` before and during; no 502s this run.

## Finding 1 — lego.yml host-set gap (shipped)

`kids.lego.com` and `assets.lego.com` both cleared the #2915 "watch-item,
<=2 min/30d" threshold with genuine multi-day recurrence this week, both on
Octavius's profile (7):

| host | day | proportionalSeconds | presenceSeconds |
|---|---|---|---|
| assets.lego.com | 2026-12-15 | 31 | 50 |
| assets.lego.com | 2026-12-18 | 241 | 170 |
| assets.lego.com | 2026-12-19 | 413 | 480 |
| kids.lego.com | 2026-12-15 | 39 | 50 |
| kids.lego.com | 2026-12-18 | 201 | 170 |

Combined: ~15.4 proportional minutes/week across 3 of 7 days — real
recurrence, not a single burst (contrast with Finding 2 below).

- `kids.lego.com` → redirects to `/en-us`, title "LEGO.com for kids" — the
  LEGO Kids portal, a distinct kid-facing site from the shop/marketing apex
  this template already excludes.
- `assets.lego.com` → `AmazonS3`/`CloudFront`, blank body ("hello there"),
  no listing — a generic static-asset bucket. `dig +short`: `52.85.78.{68,65,14,38}`,
  the SAME CloudFront pool the already-kept `bff.kids-creations.legogroup.io`
  sits on (`52.85.78.{40,128,108,90}`) — different specific addresses, the
  already-accepted Class-2 CDN-sharing risk this template documents for its
  other hosts, no new class introduced.
- Control: `www.lego.com` (the shop apex, deliberately excluded) resolves to
  Cloudflare (`104.18.{8,9}.208`) — a completely different CDN from both
  candidates, confirming neither host pulls shop traffic in.
- `kids.lego.com` resolves to a third CloudFront pool (`3.166.181.{54,129,123,40}`),
  distinct from both of the above — new addresses but the same Class-2
  treatment as the rest of the template.

Shipped: added both hosts to `api/resources/app_templates/lego.yml`.

## Finding 2 — Minecraft Bedrock featured-servers ping cluster (watch-item, NOT shipped)

Seven hosts surfaced in this week's orphan sweep, all official Minecraft
Bedrock partner server networks, all on Prima's profile (6), **all on the
same single day** (2026-12-20), with near-identical short durations:

| host | brand (confirmed) | proportionalSeconds | presenceSeconds |
|---|---|---|---|
| play.enchanted.gg | Enchanted Games | 332 | 310 |
| mco.cubecraft.net | CubeCraft Games | 252 | 190 |
| play.megasmp.gg | InPvP Network (MegaSMP gamemode — `megasmp.gg` redirects to `inpvp.net/megasmp`) | 252 | 250 |
| play.inpvp.net | InPvP Network | 242 | 250 |
| nethernet.playhive.com | The Hive (Hive Games Limited) | 242 | 250 |
| mco.lbsg.net | Lifeboat Network | 242 | 240 |
| play.galaxite.net | Galaxite | 91 | 70 |

All seven brand identities were confirmed live (title fetch or, for
`playhive.com` which Cloudflare-challenges automated fetches, the vendor's own
published support address). All are real, legitimate, Microsoft-partnered
Minecraft Bedrock server networks — not ad-tech, not squatted domains.

**Not templated.** The shape — seven otherwise-unrelated server operators,
same single day, same single profile, each ~1–5 minutes, no repetition across
the other 6 days in the window — reads as Minecraft Bedrock's own
"Featured Servers" tab pinging its partner list for live player counts
(background UI population when the Play/Servers screen is opened), not
confirmed evidence that the kid actually played on any of them. This is the
opposite shape from the #2699 Eaglercraft-relay precedent (which showed
matched-pattern byte pairs across **all available relays on every connection
attempt**, confirmed as the client's own relay-selection logic) — here, a
genuine play session on one server would be expected to look different from
the other six, not identical to them.

Already-templated `minecraft.yml` is unaffected by this; its existing
host-set (`minecraft.net`, `mojang.com`, `minecraftservices.com`, etc.)
continues to attribute the game's own auth/title traffic. These seven are
**independent third-party businesses** (CubeCraft Games, Hive Games Limited,
Lifeboat Network, InPvP Network, Enchanted Games, Galaxite), not Mojang/
Microsoft infrastructure or support infra for an app's own client — closer
in kind to the Scratch-mods precedent (TurboWarp/PenguinMod, "other
operators' sites... each gets its own template if it ever shows traffic")
than to the Eaglercraft-relay one.

**Re-check next pass**: if any of these seven recur on a *different* day
(not the same 2026-12-20 burst), that would be real evidence of repeat
engagement and should be templated — most likely as **separate** templates
per operator (CubeCraft, Hive, Lifeboat, InPvP/MegaSMP, Enchanted, Galaxite
are unrelated companies), not folded into `minecraft.yml`.

## Finding 3 — LEGO Minifigure Factory (watch-item, NOT shipped)

`service-minifigure-factory-torso-prod.s3.eu-central-1.amazonaws.com` and
`service-minifigure-factory-public-design-prod.s3.eu-central-1.amazonaws.com`
(LEGO's digital Minifigure Factory feature) appeared once, same day
(2026-12-19), same profile (7), 11 proportional / 60 presence seconds each —
single-day, thin. Below the bar; watch for recurrence next pass before adding
to `lego.yml`.

## Reconfirmed skips (no new traffic this week)

- `testnav.com` (Pearson TestNav, #2908 skip) — zero orphan hits this week,
  skip holds.
- `readingeggspress.com` (#2596 watch-item) — zero orphan hits this week,
  still not templated.
- `identity.lego.com` / `play.lego.com` / `avatar.lego.com` (#2915
  watch-items) — zero orphan hits this week, unchanged.
- Everything else in the top-120 30d byte-ranked apex table and the top-250
  time-weighted orphan list was either platform infra (Apple/Google/
  Microsoft/Azure/Amazon), ad-tech/RTB (flashtalking, doubleclick,
  pubmatic, googlesyndication, amazon-adsystem, criteo, id5-sync, …),
  shared third-party SaaS analytics (quantummetric, adobedtm, medallia,
  newrelic, dynatrace, sentry), already-templated brands (minecraft,
  duolingo, khan-academy, codehs, geeksforgeeks, jetbrains, classlink,
  readingeggs, rebrickable, eaglercraft, arduino, instructables, emojikitchen,
  1password, zoom, savvas-realize, bricklink, onenote, google-play/etc.), or
  below-engagement-bar single-event incidentals (e.g. `k.p-n.io` at 70s/week).
