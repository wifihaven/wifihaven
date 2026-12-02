# #3019 — weekly app-catalog pass (2026-11-30)

## Method

Pulled `GET /api/devices/<mac>/recent-apexes?windowDays=30&limit=500` sequentially
for the five kid-facing devices on prod:

| device | MAC | profile |
|---|---|---|
| Quintus Chromebook | c4:13:75:68:a1:01 | 5 (Quintus) |
| Quintus iPad | 26:74:fc:f9:4e:9e | 5 (Quintus) |
| Prima iPad | ae:2f:81:30:53:6a | 6 (Prima) |
| Octavius iPad | a6:05:9a:63:83:af | 7 (Octavius) |
| Kid Laptop | ca:ef:a1:72:6a:a3 | null (per #2998, still pulled — a device name can be a stronger signal than a lapsed profile assignment) |

Aggregated bytes/hits per apex across all five, ranked, then cross-checked the
top ~200 apexes against `_index.yml` and every `app_templates/*.yml` /
`blocklists/*.yml` host-set with `grep`.

## New app templates

| apex | bytes (30d) | hits | disposition |
|---|---|---|---|
| readingeggs.com | 16,338,965 | 8 | **templated** — kids' phonics/reading app (Reading Eggs), title-confirmed. Bare apex, Cloudflare-fronted (accepted Class 2). |
| geeksforgeeks.org | 1,513,273 | 30 | **templated** — CS-education/tutorials site, title-confirmed. Scoped to www./assets./media. (each its own CloudFront distribution name, though all three share the 13.226.251.x /24 — accepted Class 2); adapi./cdnads./utilapi. excluded — ad-serving/ops APIs on the flagged-risky 99.84.118.x CloudFront /24, no content lost. |
| sciencebuddies.org | 3,650,652 | 24 | **templated** — K-12 science-fair project site. Title check hit a Cloudflare bot challenge (inconclusive, not dead — same as #2774/#2915); brand unambiguous from domain + subdomain shape. Scoped to www./images. (share one Cloudflare anycast address pair — accepted Class 2, not dedicated); tags. excluded (AWS us-east-2, sGTM-style tracking relay). |
| codecademy.com | 1,151,093 | 16 | **templated, thin** — interactive coding lessons. Below the usual byte/hit bar on its own; kept because the page's real `<title>` is "Learn to Code - for Free \| Codecademy" (a first-pass regex check incorrectly matched inline SVG icon-pattern labels like "Grid Loose"/"Checker Dense" instead — see Step 6 learning below) and the body contains "codecademy" dozens of times. Scoped to www. only; otel-rum excluded as telemetry (no claim made about when it fires). Revisit if volume stays this thin. |

## Investigated and held out (not templated)

| apex | bytes | hits | reason |
|---|---|---|---|
| playfab.com | — | — | shared multi-game backend; already deliberately excluded by minecraft.yml's own comment. |
| forgecdn.net | 15,074,174 | 15 | CurseForge CDN (Minecraft mods). Only edge/media/mediafilez observed — no navigational "www" host, same "collateral, no branded surface" class as #2129's elevenlabs.io. |
| modrinth.com | 1,208,362 | 4 | Minecraft mod platform, same shape as forgecdn.net — CDN-only hosts observed (cdn./cdn-raw.), no navigational host, below bar. |
| mcpedl.com | 4,249,512 | 4 | Minecraft PE mod/map download site — only st2. (a CDN-looking node) observed, no "www", below bar. |
| jrustonapps.info | 8,097,899 | 3 | www. redirects to jrustonapps.com, "Home | jRustonApps" — a real indie iOS/Android developer (earthquake/aurora/tide-time utility apps per App Store aggregators). Can't identify which specific installed app is pulling this, and only 3 hits — watch-item, same ambient-utility class as icanhazip/weather if it recurs and is identified. |
| scalibur.io | 5,714,861 | 7 | www. CNAMEs to console.scalibur.io; page title is "Scalibur - Coming Soon". No identifiable product yet — watch-item. |
| bronze.systems | 3,467,735 | 11 | qt-google-cloud-cdn. subdomain serves a Google Cloud Storage XML `ListBucketResult` listing naming bucket `tutela-qt` — this is Tutela, a network-measurement/telemetry SDK, embedded background collateral rather than a kid-facing app. Skip. |
| aliexpress-media.com / aliexpress.com / aliexpress.us | 14.8M / 2.9M / 3.2M | 15 / 21 / 29 | AliExpress shopping — parent/adult commerce, not kid engagement. Skip (consistent with #2740's Scholastic Book Clubs precedent). |
| mouldkingcorp.com | — | — | Already documented in rebrickable.yml as the Shopify shared-origin precedent (#2774). Skip, no change. |
| t13.io | 5,404,295 | 32 | Confirmed via direct fetch: `s2s.t13.io` serves the Prebid Server landing page ("Prebid Server is a server-to-server proxy for Prebid.js users") — ad-tech RTB infra. Resolves to a single dedicated-looking GCP address (34.107.140.113), not a shared CDN. Not added to ads.yml in this PR — ads.yml is actively maintained by the separate weekly blocklist-pass process; flagging here for that pass to pick up. |
| ingage.tech | 5,228,306 | 35 | Confirmed via direct fetch: `sync.ingage.tech` returns a 1x1 tracking-pixel GIF — ad-tech ID-sync beacon. Resolves to Cloudflare (104.20.x/172.66.x), which ads.yml's own convention (#2823/#2918) holds out rather than pins. Not added to ads.yml in this PR — flagging here for the separate blocklist-pass process, which would also need to apply that same CDN-fronted hold-out rule to it. |
| ggpht.com | 6,952,250 | 131 | Already deliberately excluded (shared Google content-hosting apex) — documented in emoji-kitchen.yml. No change. |

## No changes to existing app host-sets

Every other high-byte apex in the ranked list (apple.com, googlevideo.com,
google.com, lego.com/thelegogroup.com/legogroup.io, arduino.cc, icloud*,
minecraft-services.net/xboxlive.com, youtube.com, khanacademy.org/
kastatic.org/kasandbox.org, mathacademy.com, savvasrealize.com, i-ready.com,
svvsd.org, codehs.com, blocksi.net, jetbrains.com, amazon.com/
ssl-images-amazon.com, duolingo.com, virtualnerd.com, 1password.com,
rebrickable.com, instructables.com, tinkercad.com, freckle.com,
follettsoftware.com/follettdestiny.com, classlink.com, plex.tv, office.com,
and the large ad-tech/analytics cluster already covered by ads-extended.yml's
StevenBlack/hosts feed) mapped cleanly onto an existing app template or
blocklist entry, or is deliberately-excluded platform/ad/CDN infra per prior
passes' comments. No host-set gaps found on re-check.

## Step 6 learning

Logged in `.claude/skills/app-catalog-pass/SKILL.md`: a naive
`grep -o '<title>[^<]*</title>'` check can silently match the wrong
`<title>` element. On codecademy.com it matched inline SVG icon-pattern
accessibility labels ("Grid Loose", "Checker Dense") instead of the page's
real `<title data-next-head="">Learn to Code - for Free | Codecademy</title>`
— the real title tag carries an attribute the naive pattern doesn't allow
for. (This was itself a mistake caught during PR review, not avoided —
see the correction in `codecademy.yml` and the skill's learnings log.)
