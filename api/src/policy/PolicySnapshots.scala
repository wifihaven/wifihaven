package wifihaven.api.policy

import wifihaven.shared.{PolicySnapshot, Router}

/**
 * #3050: the snapshots one household build produces, one per router variant. A router whose
 * `dailyLimitsApply` is false (e.g. a car travel router) is served [[withoutDailyLimits]]: the same
 * policy with every profile's daily limit lifted, so nobody is whole-MAC blocked for `TimeLimit` on
 * it. Every other router is served [[standard]].
 *
 * Server-side only. Both variants have the ordinary wire shape, so the router stays a dumb applier
 * and never learns which one it got or why (AGENTS.md architectural model §2).
 *
 * Both are built in the SAME pass from the SAME reads ([[PolicyServiceLive]]), so they cannot
 * disagree about anything except the daily-limit lane.
 */
final case class PolicySnapshots(standard: PolicySnapshot, withoutDailyLimits: PolicySnapshot) {

  def forRouter(dailyLimitsApply: Boolean): PolicySnapshot =
    if dailyLimitsApply then standard else withoutDailyLimits

  def forRouter(router: Router): PolicySnapshot = forRouter(router.dailyLimitsApply)
}

object PolicySnapshots {

  /** A household whose two variants coincide (e.g. the permissive snapshot). */
  def same(snap: PolicySnapshot): PolicySnapshots = PolicySnapshots(snap, snap)
}
