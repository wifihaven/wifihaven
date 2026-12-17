package wifihaven.api.routes

import wifihaven.api.auth.RateLimiter
import wifihaven.api.db.*
import wifihaven.api.policy.*
import wifihaven.shared.*
import wifihaven.shared.types.*
import zio.{Clock as _, *}
import zio.http.*
import zio.json.*

/**
 * #959: kid-side block-page support endpoint. Unauthenticated by design — the router redirects
 * blocked clients here (DNAT to the SPA), the SPA reads `mac` + `host` from the query string and
 * calls this endpoint to render a kid-friendly reason.
 *
 * Resolution reuses [[PolicyService.decideDetailed]] so the reason matches what the router enforced
 * — and, since #2652, so do the profile name and the screen-time numbers, which come off that same
 * call rather than a second set of reads. The response is intentionally narrow per the #952 design
 * doc Q4 decision:
 *   - `reasonClass`: one of "paused" | "schedule" | "time_limit" | "app_time_limit" | "category"
 * \| "extra_blocked".
 *   - `categoryName`: only populated for the "category" class (so kids see what kind of site is
 *     blocked).
 *   - `profileName`: included so the page can say e.g. "for Octavius" — already visible to anyone
 *     on the household LAN via the router itself; no new info-leak risk.
 *
 * #2569: "anyone on the household LAN" was doing a lot of work in that last line — the route is
 * reachable from anywhere that can reach the API, and it used to resolve everything against
 * [[HouseholdId.Default]], so a MAC sweep read household 1's profile names and live screen-time.
 * The household now comes from the router-bound block-page token on the redirect
 * ([[BlockPageHousehold]]), and the route is rate-limited by two buckets over the same
 * `RateLimiterLive` primitive `POST /api/access-requests` has used since #2081 — per source IP (the
 * MAC-enumeration bound, which is what caps the residual disclosure on the token-absent fallback
 * path) and per (source IP, MAC) (so one device cannot exhaust a NATed household's budget).
 * Separate instances with their own budgets, NOT the #2081 limiter itself.
 *
 * Granular details that the design doc explicitly excludes (schedule end time, per-site label,
 * daily-cap minute counts) are NOT returned. The response shape is identical for an unknown MAC and
 * an unblocked-but-known MAC: `{blocked: false, ...}` so the endpoint doesn't double as a
 * MAC-enrollment oracle.
 */
object BlockedRoutes {
  def routes(
      policy: PolicyService,
      blocklistRepo: BlocklistRepo,
      // #2569: the household derivation seam, shared with POST /api/access-requests.
      blockPageHousehold: BlockPageHousehold,
      // #2569: TWO buckets over the same RateLimiterLive primitive POST /api/access-requests uses
      // (#2081) — separate instances with their own budgets, not that limiter. The route is
      // unauthenticated and answers per-MAC questions, so an unlimited one is a MAC-enumeration
      // oracle.
      //
      //   - perSource, keyed by IP alone, IS the enumeration bound: a sweep varies the MAC by
      //     definition, so a per-device bucket hands it a fresh budget per MAC and bounds nothing.
      //     This route's `Unauthenticated` census verdict rests on this bucket existing.
      //   - perDevice, keyed (IP, MAC), bounds one device's share so a household — which NATs
      //     behind ONE address — cannot have one busy device 429 the rest off their block page.
      //
      // Both are acquired for every request; budgets and their derivation live at the construction
      // site (HttpRoutes), so there is one place to change them.
      //
      // Over the limit we answer 429, NOT the `blocked=false` body. Both are "no information",
      // but `blocked=false` renders as "This page is not blocked for this device" — a confident
      // wrong answer on a page the kid reached precisely BECAUSE it was blocked, which is the
      // confusing dead-end the block page exists to prevent. A 429 lands in the SPA's existing
      // error branch, which renders the neutral "Access blocked." copy.
      perDeviceLimiter: RateLimiter,
      perSourceLimiter: RateLimiter,
  ): Routes[Any, Response] = {
    val notBlocked = BlockedInfoResponse(blocked = false, None, None, None)

    Routes(
      Method.GET / "api" / "blocked" ->
        handler { (req: Request) =>
          val macRaw  = req.url.queryParam("mac").getOrElse("")
          val hostRaw = req.url.queryParam("host").getOrElse("")
          val bpt     = req.url.queryParam("bpt")
          val parsed  = for {
            mac  <- MacAddress.parse(macRaw)
            host <- Hostname.parse(hostRaw)
          } yield (mac, host)

          parsed match {
            case Left(_)            =>
              ZIO.succeed(Response.json(notBlocked.toJson))
            case Right((mac, host)) =>
              // Acquire BOTH, unconditionally. Written as a for-comprehension rather than
              // `a && b` so neither acquire is short-circuited: every request must be counted
              // against both buckets, or a caller could sit under one by exhausting the other.
              (for {
                sourceOk <- perSourceLimiter.tryAcquire(s"blocked:${clientIp(req)}")
                deviceOk <- perDeviceLimiter.tryAcquire(s"blocked:${clientIp(req)}:${mac.value}")
              } yield sourceOk && deviceOk)
                .flatMap {
                  case false =>
                    ZIO.succeed(
                      ErrorMapper.errorToResponse(
                        ApiError.RateLimited("Too many requests; try again later"),
                      ),
                    )
                  case true  =>
                    blockPageHousehold
                      .resolve(bpt)
                      // #2569: unlike the access-request intake, HouseholdId.Default IS this route's
                      // pre-change behaviour on the fallback path — it resolved every read against
                      // Default unconditionally — so taking `.household` here preserves it exactly.
                      // #3050: and the named router's daily-limits flag, so the page explains the
                      // block with the variant that router enforces.
                      .flatMap { res =>
                        resolve(
                          policy,
                          blocklistRepo,
                          res.household,
                          res.routerDailyLimitsApply,
                          mac,
                          host,
                        )
                      }
                      .map(r => Response.json(r.toJson))
                      .catchAll(_ => ZIO.succeed(Response.json(notBlocked.toJson)))
                }
          }
        },
    )
  }

  /**
   * #2652: ONE call to [[PolicyService.decideDetailed]] answers the whole page.
   *
   * This used to call `policy.decide` and then separately re-read the device, its profile, the
   * household settings row and the profile's day state — every one of which `decide` had already
   * resolved internally on its way to the verdict. Two of those (the settings read and, above all,
   * `TimeStatusService.todaysState`) are not cheap: `todaysState` aggregates the profile's presence
   * rows for the day, so a busy profile paid for a whole-day `traffic_reports` aggregation TWICE
   * per block-page load. Measured on prod 2026-08-08, that is the entire 12-16s the child-facing
   * page spent showing a loading placeholder: latency tracked the profile's row count almost
   * exactly (0 rows → 0.35s; 371 → 0.9s; 136k → 9s; 191k → 15s).
   *
   * It is also the §single-source-of-truth fix: `blocked`/`reasonClass` and
   * `profileName`/`usedMinutes` now come from ONE reading of the policy state instead of two taken
   * moments apart, so the page can no longer render a reason and a minute count that disagree about
   * what the policy was.
   *
   * The route deliberately no longer holds `deviceRepo` / `profileRepo` / `timeStatusService` /
   * `householdSettingsRepo` / `Clock` at all — the duplicate reads are removed by construction
   * (TYPE-ENFORCE, not a comment asking future code not to re-read).
   */
  private def resolve(
      policy: PolicyService,
      blocklistRepo: BlocklistRepo,
      // #2569: derived once by the caller from the redirect's block-page token, then threaded
      // through EVERY read below. One household for the whole answer — a mixed derivation is how
      // household 1's profile name ended up next to household N's decision.
      household: HouseholdId,
      dailyLimitsApply: Boolean,
      mac: MacAddress,
      host: Hostname,
  ): Task[BlockedInfoResponse] =
    for {
      // #2312/#2313/#2533/#2569: the device resolution, the profile load, the settings row and the
      // day state all happen INSIDE decideDetailed, against this same `household` — so the scoping
      // guarantees those issues established are unchanged; there is simply one reader now.
      decided <- policy.decideDetailed(household, mac.value, host.value, dailyLimitsApply)
      // #335: today's usage for the device's profile, sourced from the canonical TimeStatusService
      // — same primitive that drives the snapshot's TimeLimit decision and the admin
      // /api/time/status UI. `None` when there's no profile.
      dayStateOpt = decided.dayState
      profileOpt  = decided.profile
      reasonPair <-
        if decided.response.decision != ConnectionDecision.Block then ZIO.succeed(None)
        else mapReason(decided.response.reason, blocklistRepo).map(Some(_))
    } yield BlockedInfoResponse(
      blocked = reasonPair.isDefined,
      reasonClass = reasonPair.map(_._1),
      categoryName = reasonPair.flatMap(_._2),
      profileName = profileOpt.map(_.name),
      usedMinutes = dayStateOpt.map(_.usedMinutes),
      dailyLimitMinutes = dayStateOpt.flatMap(_.dailyLimitMinutes),
      extensionMinutes = dayStateOpt.map(_.extensionMinutes),
      remainingMinutes = dayStateOpt.flatMap(_.remainingMinutes),
      // #2933 (design §8): the same budget `decideDetailed` blocked on, window included. Only set
      // for an `app_time_limit` block.
      budget = decided.budget.map(b => BudgetBlockInfo(b.kind.wire, b.name, b.window.wire)),
    )

  /**
   * Map the router decision wire-reason to a (reasonClass, categoryName?) pair.
   *
   * #1545: the wire-reason is parsed once through the canonical [[BlockReason.fromWire]] and the
   * sealed result is matched exhaustively, so this re-parser can no longer drift from the strings
   * [[PolicyService.decide]] emits (which now also go through [[BlockReason.asWire]]) — the
   * compiler fails the build if a new `BlockReason` case is added without a mapping here.
   *
   * The old `case _ => ("extra_blocked", None)` fallthrough silently relabeled ANY unrecognized
   * reason as "a specific site", so a future `decide()` reason an older block-page build hadn't
   * learned would render the wrong copy. Now `Unknown(raw)` — and every reason that isn't one of
   * the specific block classes the kid page distinguishes — maps to the generic `"blocked"` class
   * (the SPA's `copyFor` default → "Access blocked."), never to `extra_blocked`.
   */
  private def mapReason(
      reason: String,
      blocklistRepo: BlocklistRepo,
  ): Task[(String, Option[String])] = BlockReason.fromWire(reason) match {
    // #1532: reasonClass strings are sourced from each case's `wireKind` rather
    // than hand-written parallel literals. The block page's reason taxonomy and
    // the BlockReason wire taxonomy are intentionally aligned; reading the value
    // from `wireKind` keeps them aligned through future renames instead of
    // leaving it to a "must mirror" comment.
    case r @ MacBlockReason.Paused     => ZIO.succeed((r.wireKind, None))
    case r @ MacBlockReason.Schedule   => ZIO.succeed((r.wireKind, None))
    case r @ MacBlockReason.TimeLimit  => ZIO.succeed((r.wireKind, None))
    // #2847: a shared device nobody has checked in; the SPA renders shared-device copy.
    case r @ MacBlockReason.CheckedOut => ZIO.succeed((r.wireKind, None))
    case r @ BlockReason.ExtraBlocked  => ZIO.succeed((r.wireKind, None))
    case BlockReason.ExtraBlockedBy(_) =>
      // #1645: a per-flow host block from another path still renders as the
      // generic "extra_blocked" class — the block page does not distinguish
      // ExtraBlocked vs ExtraBlockedBy(host).
      ZIO.succeed((BlockReason.ExtraBlocked.wireKind, None))
    case r: BlockReason.AppTimeLimit   =>
      // #1518 rename (`site_time_limit` → `app_time_limit`); `r.wireKind` is the
      // SPA-API surface string, updated atomically with the SPA in the same PR.
      ZIO.succeed((r.wireKind, None))
    case r @ BlockReason.Category(id)  =>
      blocklistRepo
        .findMeta(id)
        .map(meta => (r.wireKind, meta.map(_.name)))
        .catchAll(_ => ZIO.succeed((r.wireKind, None)))
    // Generic / unrecognized blocks. `decide()` only reaches mapReason on a Block decision, so the
    // allow-side cases (Allow/ExtraAllowed/NoProfile) are defensive; Manual/Unmanaged/DefaultDeny/
    // AppBlocked and any Unknown(raw) wire string render the neutral block copy rather than being
    // mislabeled as a specific-site block.
    case BlockReason.Allow | BlockReason.Blocked | BlockReason.ExtraAllowed |
        BlockReason.NoProfile | BlockReason.AppBlocked(_) | BlockReason.Unknown(_) |
        MacBlockReason.Manual | MacBlockReason.Unmanaged | MacBlockReason.DefaultDeny =>
      ZIO.succeed(("blocked", None))
  }
}
