import { useState } from 'react'
import { Link } from 'react-router-dom'
import { copyToClipboard } from '@/lib/clipboard'

// #2234 — the real OpenWRT agent install one-liner shown for the operator to run on the
// router. It uses `uclient-fetch` (present on stock OpenWRT) — NOT curl, which the router
// may not have installed yet (install.sh installs curl on demand).
//
// This exact string also appears in the openwrt/install.sh header and docs/install-openwrt.md
// §2; a drift would hand users a broken command. Their equality is enforced MECHANICALLY, not
// by a "keep in sync" comment (an SSOT anti-pattern — docs/process/single-source-of-truth.md):
// openwrt/test/install_spec.sh extracts the canonical line from install.sh and asserts this
// file and the docs contain it verbatim, so any drift fails CI.
export const ROUTER_INSTALL_COMMAND =
  'sh -c "$(uclient-fetch -qO - https://raw.githubusercontent.com/wifihaven/wifihaven/main/openwrt/install.sh)"'

// #2234 / #2398 — a short, opinionated list of known-good OpenWRT hardware, coordinated with the
// in-repo hardware docs (docs/install-openwrt.md "Choosing your hardware" table). The recommended
// lineup is three GL.iNet tiers — Low (Flint), Medium (Flint 2, reference/recommended), and High
// (Flint 3, Wi-Fi 7, not yet adoptable — #2397). Deliberately NOT an exhaustive compatibility
// matrix.
//
// #2364 — EVERY router in this list must be flashed to *vanilla* OpenWRT before the agent will
// work. The GL.iNet boxes ship GL.iNet's own *forked* OpenWRT-based firmware out of the box, but
// that stock firmware is NOT a supported target: on it the agent can't install (#2363 — GL's
// 2021 opkg rejects the released package) and has no enforcement substrate (#2304 — no nft, and
// GL's dnsmasq fork lacks nftset). So "ships OpenWRT-based firmware" does NOT mean "ready to go"
// — it still needs a vanilla-OpenWRT flash, same as any mainline target. Each entry links to its
// per-router flash guide on the marketing site (web-marketing/site/install/*, which mirror
// docs/install-flint2.md et al.).
//
// #2301 — each entry links to Amazon with our Associates tag (wifihaven-20). Every `amazon`
// URL below is a VERIFIED current product listing (dp/<ASIN>) confirmed available on
// amazon.com as of 2026-07-18 (the Beryl AX's on 2026-12-16) — no fabricated ASINs. If a listing later rots, swap it for the
// rot-proof search fallback `https://www.amazon.com/s?k=<model>&tag=wifihaven-20`, which always
// resolves and still carries the tag. The Belkin RT3200 / Linksys E8450 was dropped here: it is
// no longer reliably available on Amazon (discontinued). Its replacement, the Netgear WAX206,
// is the same MediaTek MT7622 mainline-OpenWRT platform as the RT3200. #2398 — the WAX206 is an
// *alternative / advanced* target, not one of the recommended GL.iNet tiers: it prices above the
// Low-tier Flint, so it never fit the "value" slot. It stays listed (the flash knowledge is valid)
// under "other supported hardware", with its guide + affiliate link intact.
interface SuggestedRouter {
  name: string
  // #2398 — the Low/Medium/High tier label (or "Alternative" for non-tier hardware).
  tier: string
  detail: string
  note?: string
  // Verified amazon.com product URL carrying tag=wifihaven-20 (Amazon Associates).
  amazon: string
  // #2364 — per-router "flash vanilla OpenWRT" guide on the marketing site.
  guide: string
}

// #2398 — the two purchasable recommended tiers. Medium (Flint 2) is the reference hardware and
// leads the list; Low (Flint) is the value option. High (Flint 3) is designated but not yet
// adoptable (#2397), so it appears as a note, not a purchasable card.
const RECOMMENDED_ROUTERS: SuggestedRouter[] = [
  {
    name: 'GL.iNet Flint 2 (GL-MT6000)',
    tier: 'Medium — recommended',
    detail:
      'Our reference hardware and the best-tested path (~$150). Quad-core aarch64, dual-band Wi-Fi 6, 2.5G WAN — plenty of headroom for line-rate filtering and accounting at gigabit.',
    note: 'Ships GL.iNet’s forked firmware — flash vanilla OpenWRT first (guide below).',
    amazon: 'https://www.amazon.com/dp/B0CP7S3117?tag=wifihaven-20',
    guide: 'https://wifihaven.net/install/flint2',
  },
  {
    name: 'GL.iNet Flint (GL-AX1800)',
    tier: 'Low — value',
    detail:
      'The value option — the cheapest supported router (~$80). Wi-Fi 6, gigabit Ethernet; plenty for most households.',
    note: 'Ships GL.iNet’s forked firmware — flash vanilla OpenWRT first (guide below).',
    amazon: 'https://www.amazon.com/dp/B09HBW45ZJ?tag=wifihaven-20',
    guide: 'https://wifihaven.net/install/flint',
  },
]

// #2398 — hardware outside the recommended home tiers: the WAX206 (alternative / advanced,
// demoted out of the tiers) and the Beryl AX (a travel router, never a home router).
const OTHER_HARDWARE: SuggestedRouter[] = [
  {
    name: 'Netgear WAX206 (AX3200)',
    tier: 'Alternative — advanced',
    detail:
      'Not one of the recommended tiers — it prices above the Low-tier Flint (~$95–110). A solid mainline-OpenWRT target (MediaTek MT7622, Wi-Fi 6, 2.5G WAN) if you’re comfortable flashing.',
    note: 'Ships Netgear stock firmware — flash vanilla OpenWRT first (guide below).',
    amazon: 'https://www.amazon.com/dp/B098BRF91P?tag=wifihaven-20',
    guide: 'https://wifihaven.net/install/wax206',
  },
  // The Beryl AX guide (#3054) covers a second router for a car or a trip that joins the same
  // household; it is never a home router, so it isn't a tier. Listing confirmed by the operator
  // on 2026-12-16.
  {
    name: 'GL.iNet Beryl AX (GL-MT3000)',
    tier: 'Travel — second router',
    detail:
      'A second router for the car or a trip, not your home router. Pocket-sized Wi-Fi 6, powered over USB-C, and it gets its internet from your phone. It joins your household, so your profiles and schedules come with you.',
    note: 'Ships GL.iNet’s forked firmware — flash vanilla OpenWRT first (guide below).',
    amazon: 'https://www.amazon.com/dp/B0BPSGJN7T?tag=wifihaven-20',
    guide: 'https://wifihaven.net/install/beryl-ax',
  },
]

export function RouterInstallPage() {
  const [copyState, setCopyState] = useState<'idle' | 'copied' | 'failed'>('idle')

  async function copyCommand() {
    // #2234: reuse the shared helper (secure-context Clipboard API + plain-http
    // execCommand fallback) so self-hosted installs served over plain http still copy.
    setCopyState((await copyToClipboard(ROUTER_INSTALL_COMMAND)) ? 'copied' : 'failed')
    setTimeout(() => setCopyState('idle'), 2000)
  }

  return (
    <div className="space-y-8 max-w-3xl">
      <div>
        <h1 className="text-xl font-bold text-brand-ink">Set up your router</h1>
        <p className="text-sm text-brand-text mt-2">
          WifiHaven runs as a small agent on an OpenWRT router — that router becomes your
          household gateway and enforces every profile, schedule and blocklist. Three steps:
          pick hardware, run the install command on it, then paste the enrollment token you
          mint on the Routers tab.
        </p>
      </div>

      {/* Step 1 — hardware */}
      <section className="space-y-4">
        <h2 className="text-base font-semibold text-brand-ink">1. Suggested hardware</h2>
        <p className="text-sm text-brand-text">
          The recommended lineup is three GL.iNet tiers — pick one by budget. All are Wi-Fi 6 or
          better and handle line-rate filtering at gigabit.
        </p>
        <div className="bg-amber-500/10 border border-amber-500/30 text-amber-700 text-sm rounded-xl px-4 py-3">
          <strong>Prerequisite — flash vanilla OpenWRT first.</strong> Every router below must run{' '}
          <strong>vanilla OpenWRT</strong> (23.05.x with <code className="font-mono">opkg</code>, or
          24.10+/25.12.x with <code className="font-mono">apk</code>) before the agent will work.
          The GL.iNet boxes ship GL.iNet’s <em>own forked</em> firmware out of the box — that stock
          firmware is <strong>not supported</strong> (the agent can’t install on it and can’t
          enforce), so it still needs a vanilla-OpenWRT flash, just like the mainline Netgear. Use
          the per-router flash guide on each card — it walks the flash, checksum, and recovery.
        </div>
        <ul className="space-y-3">
          {RECOMMENDED_ROUTERS.map(r => (
            <RouterCard key={r.name} r={r} />
          ))}
        </ul>
        {/* #2398 — High tier (Flint 3, Wi-Fi 7) is designated but not yet adoptable (#2397); shown
            as a note, not a purchasable card, so we don't steer buyers to hardware that doesn't
            work yet. */}
        <div className="bg-brand-alt border border-brand-border text-sm text-brand-text rounded-xl px-4 py-3">
          <strong className="text-brand-ink">High tier — GL.iNet Flint 3 (GL-BE9300), Wi-Fi 7:</strong>{' '}
          the highest-end option, <strong>coming soon</strong>. Not yet adoptable — vanilla OpenWRT
          WAN + Wi-Fi are still in progress (
          <a
            href="https://github.com/wifihaven/wifihaven/issues/2397"
            target="_blank"
            rel="noopener"
            className="font-semibold text-brand-accent hover:text-brand-accent-dark"
          >
            #2397
          </a>
          ). Until it lands, the Flint 2 (Medium) is the top recommendation.
        </div>
        {/* #2398 — hardware outside the recommended home tiers (WAX206, Beryl AX travel router). */}
        <h3 className="text-sm font-semibold text-brand-ink pt-1">Other supported hardware</h3>
        <ul className="space-y-3" aria-label="Other supported hardware">
          {OTHER_HARDWARE.map(r => (
            <RouterCard key={r.name} r={r} />
          ))}
        </ul>
        {/* #2301 — Amazon Associates requires a visible affiliate disclosure near the links. */}
        <p className="text-xs text-brand-text-muted">
          We may earn a small commission from these links, at no cost to you.
        </p>
      </section>

      {/* Step 2 — install command */}
      <section className="space-y-3">
        <h2 className="text-base font-semibold text-brand-ink">2. Run the install command</h2>
        <p className="text-sm text-brand-text">
          SSH into the router as <code className="font-mono">root</code> and run:
        </p>
        {/* #2234 — copy affordance mirrors the RoutersPage token pattern (#2252): a small icon
            button in the corner of the field, swapping to a check on success / warning on failure. */}
        <div className="relative">
          <pre className="bg-brand-surface border border-brand-border-strong rounded-xl pl-4 pr-12 py-3 text-brand-accent font-mono text-xs overflow-x-auto">
            <code>{ROUTER_INSTALL_COMMAND}</code>
          </pre>
          <CopyCommandIcon state={copyState} onCopy={copyCommand} />
        </div>
        {copyState === 'failed' && (
          <p role="alert" className="text-xs text-red-700">
            Copy failed — select the command above and copy manually.
          </p>
        )}
        <p className="text-sm text-brand-text">
          The script installs the agent, then prompts for the API URL, the enrollment token,
          and your LAN prefix. Accept the defaults unless you’re self-hosting.
        </p>
      </section>

      {/* Step 3 — token */}
      <section className="space-y-3">
        <h2 className="text-base font-semibold text-brand-ink">3. Get your enrollment token</h2>
        <p className="text-sm text-brand-text">
          The install script asks for a one-time enrollment token. Create a router on the
          Routers tab to mint one, then paste it into the script when prompted.
        </p>
        {/* #2235: deep link to the open enroll dialog (?add=1) — no extra clicks to reach
            "Generate Token". */}
        <Link
          to="/routers?add=1"
          className="inline-block bg-brand-accent hover:bg-brand-accent-dark text-white text-sm font-semibold px-4 py-2 rounded-lg transition-colors"
        >
          Get an enrollment token →
        </Link>
      </section>
    </div>
  )
}

// #2398 — one hardware card: name + tier badge, blurb, flash-guide + Amazon links. Shared by the
// recommended-tier list and the "other supported hardware" list.
function RouterCard({ r }: { r: SuggestedRouter }) {
  return (
    <li className="bg-white rounded-2xl border border-brand-border px-5 py-4">
      <div className="flex items-baseline justify-between gap-3">
        <p className="font-medium text-brand-ink">{r.name}</p>
        <span className="shrink-0 text-xs font-semibold text-brand-text-muted uppercase tracking-wide">
          {r.tier}
        </span>
      </div>
      <p className="text-sm text-brand-text mt-1">{r.detail}</p>
      {r.note && <p className="text-xs text-brand-text-muted mt-1.5">{r.note}</p>}
      <div className="flex items-center gap-4 mt-2.5">
        {/* #2364 — per-router "flash vanilla OpenWRT" guide on the marketing site. The primary
            action: it's what makes the box usable. External (wifihaven.net vs the app's own host),
            so it opens in a new tab. */}
        <a
          href={r.guide}
          target="_blank"
          rel="noopener"
          className="inline-flex items-center gap-1 text-xs font-semibold text-brand-accent hover:text-brand-accent-dark"
        >
          Flash &amp; install guide
          <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
            <path d="M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6" />
            <polyline points="15 3 21 3 21 9" />
            <line x1="10" y1="14" x2="21" y2="3" />
          </svg>
        </a>
        {/* #2301 — affiliate link. rel="sponsored" flags the paid relationship (Amazon
            Associates / SEO), noopener hardens the new tab. */}
        <a
          href={r.amazon}
          target="_blank"
          rel="sponsored noopener"
          className="inline-flex items-center gap-1 text-xs font-semibold text-brand-text-muted hover:text-brand-ink"
        >
          View on Amazon
          <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
            <path d="M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6" />
            <polyline points="15 3 21 3 21 9" />
            <line x1="10" y1="14" x2="21" y2="3" />
          </svg>
        </a>
      </div>
    </li>
  )
}

// #2234 / #2252 — the inline copy icon that sits in the corner of the command block.
// A real <button> (Enter/Space work), aria-labelled, with a focus-visible ring; the icon
// swaps to a check on success and a warning on failure, and the label announces the state.
function CopyCommandIcon({
  state,
  onCopy,
}: {
  state: 'idle' | 'copied' | 'failed'
  onCopy: () => void
}) {
  const label =
    state === 'copied' ? 'Install command copied' :
    state === 'failed' ? 'Copy failed' :
    'Copy install command to clipboard'
  return (
    <button
      type="button"
      data-testid="copy-install-command"
      onClick={onCopy}
      aria-label={label}
      title={label}
      className={`absolute right-1.5 top-1.5 p-2 rounded-lg transition-colors focus:outline-none focus-visible:ring-2 focus-visible:ring-brand-accent ${
        state === 'copied'
          ? 'text-brand-accent'
          : state === 'failed'
          ? 'text-red-700'
          : 'text-brand-text-muted hover:text-brand-ink hover:bg-brand-alt'
      }`}
    >
      {state === 'copied' ? (
        <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
          <polyline points="20 6 9 17 4 12" />
        </svg>
      ) : state === 'failed' ? (
        <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
          <circle cx="12" cy="12" r="10" />
          <line x1="12" y1="8" x2="12" y2="12" />
          <line x1="12" y1="16" x2="12.01" y2="16" />
        </svg>
      ) : (
        <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
          <rect x="9" y="9" width="13" height="13" rx="2" ry="2" />
          <path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1" />
        </svg>
      )}
    </button>
  )
}
