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

## Finding 1 — lego.yml host-set gap (shipped: kids.lego.com only)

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

- `kids.lego.com` → redirects to `/en-us`, title "LEGO.com for kids" — the
  LEGO Kids portal, a distinct kid-facing site from the shop/marketing apex
  this template already excludes. **Shipped.**
- `assets.lego.com` → `AmazonS3`/`CloudFront`, blank body ("hello there"),
  no listing at the root — looked like a generic static-asset bucket, and the
  first draft of this PR shipped it alongside `kids.lego.com` reasoning that a
  differently-CDN'd `www.lego.com` (Cloudflare, `104.18.{8,9}.208`) meant the
  shop didn't use it.

  **That reasoning was wrong, caught by independent PR review.** A live fetch
  of `https://www.lego.com/en-us/themes` and
  `https://www.lego.com/en-us/categories/new-sets-and-products` on 2026-12-21
  found hundreds of `assets.lego.com` references on the SHOP's own pages —
  637 image, 154 thumbnail, 102 logo and 91 icon references on `/themes`
  alone, 281 icon references on `/categories/new-sets-and-products`, and the
  shop's `/minifigure-factory` page also loads from it heavily. `kids.lego.com`
  itself only uses `assets.lego.com` for a handful of icons.

  The CDN-provider comparison was the wrong test: enforcement matches on the
  HOSTNAME a device resolves, not on which CDN that hostname happens to sit
  on. The shop's own HTML references `assets.lego.com` directly — that's what
  the browser looks up regardless of what CDN fronts `www.lego.com` itself.
  So the 2026-12-19 day (`assets.lego.com`'s largest, 413s, with NO
  `kids.lego.com` traffic at all that day) lines up with Finding 3 below (the
  Minifigure Factory hit the same day) rather than with kids-portal browsing —
  consistent with the shop-collateral explanation, not against it.

  **NOT shipped.** Documented in `lego.yml`'s "Considered and left OUT"
  section as a real, recurring, but shop-shared host.

Shipped: added `kids.lego.com` only to `api/resources/app_templates/lego.yml`.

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
the other 6 days in the window — is **consistent with** (not confirmed as)
Minecraft Bedrock's own "Featured Servers" tab pinging its partner list for
live player counts (background UI population when the Play/Servers screen is
opened). That's a hypothesis explaining the shape, not something independently
verified (no packet capture, no vendor doc confirming the client behaves this
way) — but it's enough uncertainty that this pass is NOT treating "all seven
in one burst" as confirmed gameplay either. This is the opposite shape from
the #2699 Eaglercraft-relay precedent (which showed matched-pattern byte pairs
across **all available relays on every connection attempt**, confirmed as the
client's own relay-selection logic) — here, a genuine play session on one
server would be expected to look different from the other six, not identical
to them, whatever the actual mechanism turns out to be.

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
- `assets.lego.com` — real recurring hits this week, but excluded as shop
  collateral; see Finding 1 above.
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
