package wifihaven.api.policy

import wifihaven.shared.{PolicySnapshot, Router}

/**
 * #3050/#3064: the per-router settings that pick which snapshot variant a router is served.
 *
 *   - `dailyLimitsApply = false` (e.g. a car travel router): every profile's daily limit is lifted,
 *     so nobody is whole-MAC blocked for `TimeLimit` on it (#3050).
 *   - `allowUnassignedDevices = true` (a newly enrolled router): a device with no profile is not
 *     blocked as `Unmanaged` on it (#3064).
 *
 * Server-side only. Every variant has the ordinary wire shape, so the router stays a dumb applier
 * and never learns which one it got or why (AGENTS.md architectural model §2).
 */
final case class RouterVariant(dailyLimitsApply: Boolean, allowUnassignedDevices: Boolean)

object RouterVariant {

  /** What a router with default settings is served. */
  val Standard: RouterVariant =
    RouterVariant(dailyLimitsApply = true, allowUnassignedDevices = false)

  def of(router: Router): RouterVariant =
    RouterVariant(router.dailyLimitsApply, router.allowUnassignedDevices)
}

/**
 * #3050/#3064: the snapshots one household build produces, one per [[RouterVariant]]. All four are
 * built in the SAME pass from the SAME reads ([[PolicyServiceLive]]), so they cannot disagree about
 * anything except the daily-limit lane and the `Unmanaged` device lane.
 */
final case class PolicySnapshots(
    standard: PolicySnapshot,
    withoutDailyLimits: PolicySnapshot,
    allowingUnassigned: PolicySnapshot,
    withoutDailyLimitsAllowingUnassigned: PolicySnapshot,
) {

  def forVariant(v: RouterVariant): PolicySnapshot =
    (v.dailyLimitsApply, v.allowUnassignedDevices) match {
      case (true, false)  => standard
      case (false, false) => withoutDailyLimits
      case (true, true)   => allowingUnassigned
      case (false, true)  => withoutDailyLimitsAllowingUnassigned
    }

  def forRouter(router: Router): PolicySnapshot = forVariant(RouterVariant.of(router))
}

object PolicySnapshots {

  /** A household whose variants coincide (e.g. the permissive snapshot). */
  def same(snap: PolicySnapshot): PolicySnapshots = PolicySnapshots(snap, snap, snap, snap)

  /**
   * #3050: just the two daily-limit variants, for households (and tests) with no unmanaged lane.
   */
  def apply(standard: PolicySnapshot, withoutDailyLimits: PolicySnapshot): PolicySnapshots =
    PolicySnapshots(standard, withoutDailyLimits, standard, withoutDailyLimits)
}
