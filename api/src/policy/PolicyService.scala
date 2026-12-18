package wifihaven.api.policy

import wifihaven.api.AppConfig
import wifihaven.api.db.*
import wifihaven.api.metrics.AppMetrics
import wifihaven.api.observability.LogContext
import wifihaven.shared.{Schedule as DbSchedule, *}
import wifihaven.shared.types.*
import zio.{Clock as _, *}
import zio.json.*

import java.security.MessageDigest
import java.time.{DayOfWeek, Instant, LocalDate}
import java.util.concurrent.atomic.AtomicReference

/**
 * #2652: carries everything [[PolicyService.decideDetailed]] resolved on its way to a per-host
 * verdict, so a caller that needs more than the wire response does not have to read it all a second
 * time.
 *
 * `decide` already resolves the device against the household, loads its profile, reads the
 * household settings and computes the profile's canonical [[ProfileDayState]] — all of which the
 * block page ([[wifihaven.api.routes.BlockedRoutes]]) also wants. It used to re-read every one of
 * them after calling `decide`, which is both a §single-source-of-truth violation (two readers of
 * the same quantity, free to disagree) and the reason `GET /api/blocked` took 12-16s in prod: the
 * day-state computation is the expensive part and it ran twice per block-page load.
 *
 *   - `response` — the unchanged per-host verdict. `decide` is exactly
 *     `decideDetailed(…).response`.
 *   - `profile` — the device's profile row, `None` when the MAC is unknown to this household, has
 *     no profile assignment, or its profile row is missing.
 *   - `dayState` — the profile's canonical day state, from the SAME `TimeStatusService.todaysState`
 *     call the verdict was derived from. `None` whenever `profile` is `None` — there is nothing to
 *     compute a day state for. Note this is by convention, not by construction: the profile row and
 *     the day state are two separate `profileRepo.findById` reads, so a profile deleted between
 *     them yields `profile = Some, dayState = None`. Harmless for the one consumer (the block page
 *     just omits the minute counts), but do not code against the pairing as an invariant.
 */
final case class PolicyDecision(
    response: RouterDecisionResponse,
    profile: Option[Profile],
    dayState: Option[ProfileDayState],
    // #2933 (design §8): the budget behind an `app_time_limit` verdict, for the block page.
    budget: Option[ExhaustedBudget] = None,
)

/** #2933 (design §7.1): which kind of budget is exhausted. */
enum BudgetKind(val wire: String) {
  case App   extends BudgetKind("app")
  case Group extends BudgetKind("group")
}

/** #2933: which window of a budget is exhausted. */
enum BudgetWindow(val wire: String) {
  case Day  extends BudgetWindow("day")
  case Week extends BudgetWindow("week")
}

/**
 * #2933 (design §7.1): one exhausted budget. `label` is the block-reason label (`app:<slug>` or
 * `group:<id>`), `weekResetsAt` the end of the exhausted week (set for the Week window).
 */
final case class ExhaustedBudget(
    kind: BudgetKind,
    label: String,
    name: String,
    window: BudgetWindow,
    weekResetsAt: Option[java.time.Instant],
)

trait PolicyService {

  /**
   * The current policy snapshot. When the computed-snapshot cache is enabled (#1849, production
   * wiring) this returns the cached snapshot on a hit (no rebuild — the #1512 win for the REST poll
   * path) and only rebuilds on a cold/invalidated cache. With the cache disabled (the default for
   * the `PolicyServiceLive.apply` test factory) it always rebuilds, so the existing snapshot specs
   * that mutate the DB directly and re-read see fresh bytes.
   */
  // #2107 (multi-tenant, epic #622): the three router-facing reads take the household resolved from
  // the router token (via `RouterAuth.authenticate` → `Router.householdId`, #2106) and read ONLY that
  // household's rows. WIRE UNCHANGED — `household_id` never appears on the returned `PolicySnapshot`
  // / `DevicePolicy` / decision / blocklist payloads (design invariant 3). For a single-household
  // install (every row in `HouseholdId.Default`) the scoped snapshot is byte-identical to the old
  // global one. The blocklist CATALOG stays global (design §0.2); the household only scopes which
  // rows drive the snapshot, not the shared category content.
  def snapshots(household: HouseholdId): Task[PolicySnapshots]

  /** The standard snapshot — what every router whose daily limits apply is served. */
  final def snapshot(household: HouseholdId): Task[PolicySnapshot] =
    snapshots(household).map(_.standard)

  /**
   * #3050: the snapshot `router` is served — [[PolicySnapshots.withoutDailyLimits]] when its daily
   * limits are switched off, else the standard one. Every router-facing read (REST poll, ws push)
   * goes through here or [[PolicySnapshots.forRouter]].
   */
  final def snapshotFor(router: Router): Task[PolicySnapshot] =
    snapshots(router.householdId).map(_.forRouter(router))

  def renderBlocklist(household: HouseholdId, id: BlocklistId): Task[Option[(ETag, String)]]

  /**
   * #2652: the per-host verdict PLUS what was resolved to reach it — see [[PolicyDecision]]. This
   * is the primitive; [[decide]] is a projection of it. A caller that wants the profile or the day
   * state alongside the verdict MUST take them from here rather than re-reading them, or the two
   * readings can disagree (and the second reading is not cheap: it is a whole-day presence
   * aggregation).
   */
  def decideDetailed(
      household: HouseholdId,
      mac: String,
      hostname: String,
      variant: RouterVariant,
  ): Task[PolicyDecision]

  /** The wire verdict alone — the router-facing projection of [[decideDetailed]]. */
  final def decide(
      household: HouseholdId,
      mac: String,
      hostname: String,
  ): Task[RouterDecisionResponse] =
    decideDetailed(household, mac, hostname, RouterVariant.Standard).map(_.response)

  /** #3050/#3064: the router's own `/decision` verdict, honouring its per-router settings. */
  final def decideFor(router: Router, mac: String, hostname: String): Task[RouterDecisionResponse] =
    decideDetailed(router.householdId, mac, hostname, RouterVariant.of(router)).map(_.response)

  // #2107: convenience overloads defaulting to `HouseholdId.Default` (the single backfill
  // household). These are for the paths with no router token / no household context yet — the
  // unauthenticated block page, the admin debug snapshot, and the ~150 single-household feature
  // specs — NOT for enforcement paths. Every `/api/router/*` handler passes `router.householdId`
  // explicitly (that is the whole point of tenant isolation); nothing on the router enforcement path
  // should call these no-arg forms. Concrete (not abstract) so all implementations inherit them and
  // arity resolution routes `.snapshot`/`.decide(mac,host)`/`.renderBlocklist(id)` here.
  final def snapshot: Task[PolicySnapshot] = snapshot(HouseholdId.Default)
  final def decide(mac: String, hostname: String): Task[RouterDecisionResponse] =
    decide(HouseholdId.Default, mac, hostname)
  final def renderBlocklist(id: BlocklistId): Task[Option[(ETag, String)]]      =
    renderBlocklist(HouseholdId.Default, id)

  /**
   * #1849: stale `household`'s cached snapshot so its next [[snapshot]] rebuilds, and reconcile it
   * in the background. Called by policy-mutating routes (pause/unpause, manual block/allow,
   * profile/device/schedule/blocklist edits, time-extension grants) so an admin change propagates
   * immediately rather than waiting for the reconcile ticker. A no-op when the cache is disabled.
   *
   * #2635: takes the household the mutation TOUCHED, and rebuilds only that one. Before this it
   * took no argument and forked the full [[reevaluate]] sweep, so one household's SPA edit rebuilt
   * a snapshot for every OTHER household with a connected router — none of which the edit changed.
   * The argument is never guessed at a call site: every mutating route already holds the
   * authenticated household (`claims.hh`) and already scopes its own repo write to it, so passing a
   * different one here would mean the write itself was cross-tenant.
   */
  final def invalidate(household: HouseholdId): UIO[Unit] = invalidateMany(household :: Nil)

  /**
   * #2635: [[invalidate]] for a SET of households, for the one caller that flips several at once
   * (`FlipService`, at the beta→paid window end). It is a distinct method rather than a loop over
   * `invalidate` because `invalidate` returns as soon as it forks: looping it would put N rebuilds
   * in flight SIMULTANEOUSLY against the shared Hikari pool, which is a worse burst than the
   * sequential sweep this change is removing. Here the versions are all bumped synchronously (so
   * read-after-write holds for every one of them the instant this returns) and the reconciles run
   * sequentially inside a SINGLE forked fiber, matching [[reevaluate]]'s shape.
   */
  def invalidateMany(households: Iterable[HouseholdId]): UIO[Unit]

  /**
   * #1849: rebuild EVERY reachable household's snapshot once and, for each whose ETag moved since
   * that household's last push, store it and push it to the configured [[PolicySnapshotPublisher]].
   * This is the reconcile TICKER's entry point (`Main`, every `snapshotCacheRefreshInterval`).
   *
   * #2635: the sweep stays a sweep. Its whole job is catching time-dependent transitions that have
   * NO DB write behind them — a schedule edge opening or closing, a daily limit running out, a
   * pause expiring — which move a household's ETag with no [[invalidate]] to announce them.
   * Narrowing it to "recently mutated households" would silently stop pushing schedule edges, so
   * the mutation-path narrowing in [[invalidate]] deliberately does not touch it.
   *
   * A no-op when the cache is disabled.
   */
  def reevaluate: UIO[Unit]

  /**
   * #1849: install the sink that [[reevaluate]] pushes changed snapshots to. Wired once at startup
   * (the websocket registry is constructed after the policy layer); until then the publisher is
   * [[PolicySnapshotPublisher.noop]].
   */
  def setPublisher(publisher: PolicySnapshotPublisher): UIO[Unit]
}

object PolicyServiceLive {

  /**
   * #2843: a drift check that repairs nothing, for test constructions whose fixtures never write
   * `devices.profile_id` outside `DeviceAssignment.assign`. Production wires
   * `DeviceAssignmentRepo.repairDrift` in [[PolicyService.layer]].
   */
  val NoDriftCheck: (HouseholdId, Instant) => Task[Int] = (_, _) => ZIO.succeed(0)

  /**
   * #2849: a shared-device auto-checkout that releases nothing, for test constructions that do not
   * exercise it. Production wires `SharedDeviceCheckoutJob.run` in [[PolicyService.layer]].
   */
  val NoAutoCheckout: HouseholdId => Task[Int] = _ => ZIO.succeed(0)

  /**
   * #1104: test-friendly factory that wires a default `TimeStatusServiceLive` over the same repos.
   * Lets the existing PolicySnapshot* specs and Router* specs continue passing the old positional
   * args; production wiring still goes through `PolicyService.layer`, which injects an explicit
   * `TimeStatusService` (so a per-deployment instance can be swapped in).
   */
  def apply(
      profileRepo: ProfileRepo,
      householdSettingsRepo: HouseholdSettingsRepo,
      timeLimitRepo: TimeLimitRepo,
      appTimeLimitRepo: AppTimeLimitRepo,
      deviceRepo: DeviceRepo,
      blocklistRepo: BlocklistRepo,
      trafficRepo: TrafficReportRepo,
      extRepo: TimeExtensionRepo,
      appRepo: AppRepo,
      clock: Clock,
      uiAllowedHosts: List[Hostname] = Nil,
      // #1482: schedule downtime is read from the named-schedule model, so specs that assert
      // schedule blocking pass the real repo here; it threads into both the snapshot
      // (TimeStatusService) and the per-host /decision path. Defaults to the noop so the many specs
      // that don't exercise schedules keep their positional constructions unchanged.
      namedScheduleRepo: NamedScheduleRepo = NoopNamedScheduleRepo,
      // #1849: caching is opt-in. Defaulted OFF here so the ~40 direct test constructions (which
      // mutate repos and re-read `snapshot` expecting fresh bytes) keep building every call; the
      // production layer turns it on so the REST poll path reads the cache (#1512).
      cacheEnabled: Boolean = false,
      // #2137: the billing-status gate. Defaulted to "always active" so the many positional test
      // constructions build the normal enforcing snapshot; the flip lifecycle spec passes a
      // repo-backed reader to exercise the lapsed→permissive path.
      billingStatusOf: HouseholdId => Task[Option[String]] = _ => ZIO.succeed(Some("active")),
      // #2382: the escape-hatch reader; see the class-level doc. Defaulted to "never disabled".
      enforcementDisabledOf: HouseholdId => Task[Boolean] = _ => ZIO.succeed(false),
      // #2849: the auto-checkout to run on each per-household reevaluate (only reached with
      // `cacheEnabled`). Specs that drive it pass `SharedDeviceCheckoutJob.run`.
      autoCheckout: HouseholdId => Task[Int] = NoAutoCheckout,
  ): PolicyServiceLive = {
    val tss = new TimeStatusServiceLive(
      profileRepo,
      timeLimitRepo,
      appTimeLimitRepo,
      deviceRepo,
      trafficRepo,
      extRepo,
      // Snapshot specs only exercise today; today is always live. A real rollup repo would be
      // ignored on this path, so wire a noop and avoid threading the repo through every test.
      NoopTimeUsedRollupRepo,
      namedScheduleRepo,
    )
    new PolicyServiceLive(
      profileRepo,
      householdSettingsRepo,
      timeLimitRepo,
      appTimeLimitRepo,
      deviceRepo,
      blocklistRepo,
      trafficRepo,
      extRepo,
      appRepo,
      tss,
      clock,
      uiAllowedHosts,
      namedScheduleRepo,
      cacheEnabled,
      billingStatusOf = billingStatusOf,
      enforcementDisabledOf = enforcementDisabledOf,
      repairAssignmentDrift = NoDriftCheck,
      autoCheckout = autoCheckout,
    )
  }
}

class PolicyServiceLive(
    profileRepo: ProfileRepo,
    householdSettingsRepo: HouseholdSettingsRepo,
    // #1544: the per-host /decision aggregation now reads `TimeStatusService.todaysState` (the same
    // ProfileDayState the snapshot consumes) instead of re-folding from these repos directly. They
    // remain injected to feed the companion `apply` factory's TimeStatusServiceLive and to keep the
    // constructor arity ~40 test constructions depend on; the class body no longer reads them.
    @scala.annotation.unused timeLimitRepo: TimeLimitRepo,
    // #1630: post-collapse this repo IS read by `snapshot` and `decide` — it now returns rows for
    // every mode (`mode=Allowed`, `Blocked`, `TimeLimited`) so the [[ProfileAppDispositions]]
    // single fold drives both the per-app enforcement (extraAllowed/extraBlocked) and the
    // structural projections (exempt host-set / active-app host-set / cap groups) without a
    // separate read off `appRepo.listAssignmentsForProfile`.
    appTimeLimitRepo: AppTimeLimitRepo,
    deviceRepo: DeviceRepo,
    blocklistRepo: BlocklistRepo,
    @scala.annotation.unused trafficRepo: TrafficReportRepo,
    @scala.annotation.unused extRepo: TimeExtensionRepo,
    appRepo: AppRepo,
    timeStatusService: TimeStatusService,
    clock: Clock,
    uiAllowedHosts: List[Hostname] = Nil,
    // #1069: defaulted to the noop so the many direct test constructions keep their arity. The
    // snapshot path gets named schedules via TimeStatusService; PolicyServiceLive needs this repo
    // directly only for the per-host /decision fallback, where the production layer wires the real
    // one.
    namedScheduleRepo: NamedScheduleRepo = NoopNamedScheduleRepo,
    // #1849: when true, `snapshot` reads/writes the computed-snapshot cache and `reevaluate` is
    // active; when false (test default) every `snapshot` rebuilds and `invalidate`/`reevaluate` are
    // no-ops. See the trait docs.
    cacheEnabled: Boolean = false,
    // #1954: test-only barrier run at the END of every `buildSnapshot` (after the DB read, before the
    // result is returned to the caller that installs it in the cache). Defaults to a no-op for
    // production and the ~40 existing specs; PolicySnapshotCacheSpec wires a gate here to suspend an
    // in-flight build deterministically and prove a stale build cannot clobber a fresher cache entry.
    // #2635: takes the household being built, so a test can assert WHICH households a rebuild
    // touched rather than only how many builds ran — the whole claim of #2635 is about which.
    buildBarrier: HouseholdId => UIO[Unit] = _ => ZIO.unit,
    // #2635: test-only hook run at the END of the fiber `invalidateMany` forks, after every
    // named household has been reconciled. It is the FENCE that makes the central claim of
    // #2635 testable: `invalidate` reconciles in a detached daemon, so "household B was NOT
    // rebuilt" is a statement about a fiber the test does not own — without a completion
    // signal the only ways to assert it are a wall-clock timeout (the #2042 flake class) or a
    // bet on `Set` iteration order. With this, a test awaits the reconcile's completion and
    // then reads the exact set of households built. A no-op for production and every other spec.
    reconcileBarrier: UIO[Unit] = ZIO.unit,
    // #2137 (multi-tenant P5-6): the billing-status gate. A `lapsed` household gets a PERMISSIVE
    // snapshot — enforcement STOPS (design §5.3, never brick the network) — built through the
    // existing wire fields (no new field, no wire change; the router stays a dumb applier and never
    // learns why). The router-wire routes are NEVER gated on this; the permissive snapshot always
    // serves. Defaulted to "always active" so the ~40 direct test constructions and single-tenant
    // installs (only household 1, seeded `active`) build the normal enforcing snapshot unchanged;
    // the production layer wires the real `HouseholdBillingRepo` read.
    billingStatusOf: HouseholdId => Task[Option[String]] = _ => ZIO.succeed(Some("active")),
    // #2382: the server-level per-household "disable enforcement" escape hatch. When this reads
    // `true` for a household, `buildSnapshot` serves the SAME permissive (allow-all) snapshot a
    // `lapsed` household gets (no new wire field, no router change — the router stays a dumb applier
    // and never learns why). Defaulted to "never disabled" so the ~40 direct test constructions and
    // single-tenant installs build the normal enforcing snapshot unchanged; the production layer
    // wires the real `HouseholdSettingsRepo.enforcementDisabled` read (behavioral setting). Fails
    // toward enforcing on a read blip (false) so a transient DB hiccup never flips the fleet permissive.
    enforcementDisabledOf: HouseholdId => Task[Boolean] = _ => ZIO.succeed(false),
    // #2843: the standing device-assignment drift check (design `docs/design/shared-devices.md`
    // §5.3), run at the start of every per-household reevaluate. It repairs any device whose
    // `devices.profile_id` disagrees with its open history row and returns how many it repaired.
    // Deliberately NOT defaulted (no-dark-by-default): every construction names its drift check.
    // The production layer wires `DeviceAssignmentRepo.repairDrift`; the `apply` test factory and
    // specs that construct directly pass [[PolicyServiceLive.NoDriftCheck]] by name.
    repairAssignmentDrift: (HouseholdId, Instant) => Task[Int],
    // #2849: the shared-device auto-checkout (design `docs/design/shared-devices.md` §7.3), run on
    // every per-household reevaluate after the drift check and before the build; returns how many
    // check-ins it released. Not defaulted, for the same reason as the drift check: production
    // wires `SharedDeviceCheckoutJob.run`, test constructions name
    // [[PolicyServiceLive.NoAutoCheckout]].
    autoCheckout: HouseholdId => Task[Int],
) extends PolicyService {

  // #1849: the cached snapshot. Process-local `AtomicReference` (matching the existing
  // `lastSnapshotEtags` style in this class) so the `apply` factory stays a pure constructor.
  // Refreshed by `reevaluate`.
  //
  // #2107 (multi-tenant, epic #622): the cache is keyed BY HOUSEHOLD so one household can never
  // serve another's cached snapshot. Each household's snapshot is scoped to that household's rows, so
  // a shared single slot would let household A's poll read household B's bytes (or vice versa) on a
  // cache hit. For a single-household install the map has exactly one entry (`HouseholdId.Default`),
  // so behavior is identical to the old single-slot cache.
  //
  // #1954: each entry is STAMPED with the household's `mutationVersions` value observed at the
  // START of its build (the
  // leading `Long` of the tuple — the `gen` captured in `buildVersioned`/`reevaluate`). A reader
  // trusts a cached entry only when its stamp is still the
  // current version; a stamp older than the current version means a mutation landed since the build
  // began, so the entry may predate that mutation and is treated as a miss (rebuild). This is what
  // closes the stale-read race that the old "clear-on-invalidate" alone could not: a `buildSnapshot`
  // that began reading the DB BEFORE a mutation could complete AFTER `invalidate` cleared the slot
  // and repopulate it with pre-mutation bytes, so the very next read got a cache HIT on stale data
  // (Gate-1: a just-created profile missing from `/api/router/policy`). With the version stamp, that
  // late write lands tagged with the old version and every reader rejects it — the next read rebuilds
  // synchronously and serves fresh bytes. See #1954.
  // #3050: the cached value is BOTH router variants of the household's build ([[PolicySnapshots]]).
  private val snapshotCache: AtomicReference[Map[HouseholdId, (Long, PolicySnapshots)]] =
    new AtomicReference(Map.empty[HouseholdId, (Long, PolicySnapshots)])

  // #1954: monotonic counter bumped once per policy mutation (every `invalidate`). A build stamps the
  // value it reads here BEFORE it touches the DB; a reader compares a cached stamp against the
  // current value. Because the bump happens-after the mutation's DB commit (routes call `invalidate`
  // after the write), any cached entry whose stamp equals the current version is guaranteed to
  // reflect every committed mutation.
  //
  // #2635: keyed BY HOUSEHOLD, for the same reason `snapshotCache` (#2107) and `lastPublishedEtag`
  // (#2630) are. A single JVM-global counter made every household's cached entry stale-stamped on
  // ANY household's mutation, so an edit in one household forced every other household's next REST
  // poll to rebuild synchronously on the request path — the same amplification #2635 removes from
  // the fork, just landing on the poll instead of the ticker. The #1954 race it closes is
  // per-household by construction: only a mutation in household H can make an in-flight build of H
  // stale, so a per-household counter is the precise version of the same guarantee, not a weaker
  // one. Missing key = 0, so a household that has never been mutated reads a stable version.
  private val mutationVersions: AtomicReference[Map[HouseholdId, Long]] =
    new AtomicReference(Map.empty[HouseholdId, Long])

  private def versionOf(household: HouseholdId): Long =
    mutationVersions.get.getOrElse(household, 0L)

  // #3070: each category's content version, stamped with the `blocklistRepo.contentGeneration` read
  // BEFORE the catalog was. The catalog is global and changes only when `blocklist_domains` is
  // written, but every build used to re-read every domain of every category (and sort and hash each
  // list twice) just to produce these versions: over half of a staging build.
  private val catalogVersions
      : AtomicReference[Option[(Long, List[(BlocklistId, BlocklistVersion)])]] =
    new AtomicReference(None)

  // Serve the cached versions while the generation still equals their stamp; otherwise re-read and
  // install under the generation read before the re-read. A write that commits during the re-read
  // bumps the generation past that stamp, so the next call re-reads again instead of keeping a
  // version computed from the old rows. Two concurrent re-reads may both install; whichever lands
  // last is at worst stale-stamped and re-read on the next call — never served as current.
  private def blocklistCatalog: Task[List[(BlocklistId, BlocklistVersion)]] =
    blocklistRepo.contentGeneration.flatMap { gen =>
      catalogVersions.get match {
        case Some((stamp, versions)) if stamp == gen => ZIO.succeed(versions)
        case _                                       =>
          for {
            cats     <- blocklistRepo.listCategories
            versions <- ZIO.foreach(cats)(c =>
              blocklistRepo
                .loadCategory(c)
                .map(ds =>
                  c -> BlocklistVersion
                    .unsafe(PolicyService.blocklistContentVersion(ds.map(_.value))),
                ),
            )
            _        <- ZIO.succeed(catalogVersions.set(Some(gen -> versions)))
          } yield versions
      }
    }

  // CAS loop rather than a per-household AtomicLong so the map itself never needs locking — the
  // same shape as `installSnapshot` / `swapPublishedEtag`.
  private def bumpVersion(household: HouseholdId): Unit = {
    var swapped = false
    while (!swapped) {
      val cur = mutationVersions.get
      swapped = mutationVersions.compareAndSet(
        cur,
        cur.updated(household, cur.getOrElse(household, 0L) + 1L),
      )
    }
  }

  // #1849: the push sink, installed at startup via `setPublisher`. Defaults to noop so a snapshot
  // rebuilt before the registry exists (or in a test) is simply not pushed.
  private val publisher: AtomicReference[PolicySnapshotPublisher] =
    new AtomicReference(PolicySnapshotPublisher.noop)

  // #1849: the last ETag we PUSHED, tracked separately from `snapshotCache` so the push-on-change
  // decision is independent of the REST cache slot. This is what makes `invalidate` safe to clear
  // the cache for immediate REST freshness: even if a racing REST poll rebuilds and repopulates
  // `snapshotCache` with the new ETag before `reevaluate`'s compare runs, `reevaluate` still sees
  // `lastPublishedEtag` at the OLD value and fires the push exactly once. The ticker then dedups
  // against this same value so an unchanged tick never re-pushes.
  //
  // #2630: keyed BY HOUSEHOLD, for the same reason `snapshotCache` is (#2107). A single slot was
  // correct only while `reevaluate` rebuilt one household and broadcast it; now that it rebuilds
  // per household, a shared slot would let household A's ETag suppress household B's push (and
  // vice versa) — two tenants alternating changes would starve each other of policy entirely.
  //
  // #3050: the slot holds the ETags of BOTH router variants, so a move in either one pushes.
  private val lastPublishedEtag: AtomicReference[Map[HouseholdId, (ETag, ETag)]] =
    new AtomicReference(Map.empty[HouseholdId, (ETag, ETag)])

  // Swap in `etag` for `household` in a per-household ETag map and return what was there before —
  // the per-household equivalent of the old `getAndSet`, as a CAS loop so two households
  // reevaluating concurrently cannot lose each other's write (`installSnapshot` uses the same
  // shape). #2653: shared by both per-household ETag slots (`lastPublishedEtag`, the push-dedupe,
  // and `lastSnapshotEtags`, the log-dedupe) rather than copied — one swap primitive, one place to
  // get the CAS right.
  private def swapEtag[K](
      slots: AtomicReference[Map[HouseholdId, K]],
      household: HouseholdId,
      etag: K,
  ): Option[K] = {
    var prev: Option[K] = None
    var swapped         = false
    while (!swapped) {
      val cur = slots.get
      prev = cur.get(household)
      swapped = slots.compareAndSet(cur, cur.updated(household, etag))
    }
    prev
  }

  private def swapPublishedEtag(household: HouseholdId, etags: (ETag, ETag)): Option[(ETag, ETag)] =
    swapEtag(lastPublishedEtag, household, etags)

  // #1318: the WifiHaven UI / block-page hosts are fleet-wide always-reachable
  // hosts, so they live in `global.extraAllowed` (carving out every block at the
  // router) rather than being copied into every profile's `extraAllowed`. (#1321
  // moved the curated `infraAllowHosts` onto the same global path, retiring its
  // per-profile copy.) #1775: the legacy DB-backed `global_allow` / `global_blocks`
  // / `global_blocklists` reader was deleted as a no-op (prod tables verified
  // empty 2026-06-16); the curated UI + infra hosts continue to fill
  // `global.extraAllowed` so the wire shape is unchanged.
  private val uiGlobalAllow: List[Hostname] = uiAllowedHosts

  // #1641: process-local last-seen-etag for snapshot-change INFO logging. On every `snapshot`
  // call we atomically compare-and-set the latest etag here; only the winner of the swap emits
  // the `event=snapshot_changed` INFO log carrying the full snapshot JSON. One line per ETag
  // transition (NOT per poll) so volume is bounded by how often policy actually changes.
  // Render retains stdout for ~7 days, giving roughly a week of snapshot history for free —
  // long enough to investigate most incidents (the #1640 motivation). Not a metric (cardinality
  // fence; snapshot JSON is not metric data).
  //
  // #2653: keyed BY HOUSEHOLD, for exactly the reason `lastPublishedEtag` (#2630) and
  // `snapshotCache` (#2107) are. A single slot was correct only while `reevaluate` rebuilt ONE
  // household per tick; #2633 made it rebuild per household, and two households then alternate
  // through the shared slot, each evicting the other's etag, so `changed` is true on EVERY
  // rebuild. That falsified the guarantee in this comment — prod measured 120 lines in 20
  // minutes across two distinct etags, each dumping that household's full device inventory
  // (names + MAC addresses) into Loki. Per household, the #1641 bound holds again.
  private val lastSnapshotEtags: AtomicReference[Map[HouseholdId, ETag]] =
    new AtomicReference(Map.empty[HouseholdId, ETag])

  // #2933 (design §11): the exhausted-budget counts of each household's LAST build, keyed
  // (kind, window). A build only RECORDS here; `reevaluate` sums the swept households' entries and
  // sets the `app_budget_exhausted` gauge once per tick, because builds run per household and a
  // gauge written by each would overwrite the others'.
  private val budgetCounts: AtomicReference[Map[HouseholdId, Map[(String, String), Int]]] =
    new AtomicReference(Map.empty)

  // #2980 (design §17.7): each household's group attachments by mode, from its LAST build, summed
  // into the `app_group_attachments` gauge once per tick for the same reason as `budgetCounts`.
  private val attachmentCounts: AtomicReference[Map[HouseholdId, Map[AppMode, Int]]] =
    new AtomicReference(Map.empty)

  // #3004 (design §18.6): each household's attachments carrying a rule, by rule mode, from its
  // LAST build, summed into `app_group_rule_attachments` once per tick like `attachmentCounts`.
  private val ruleAttachmentCounts: AtomicReference[Map[HouseholdId, Map[AppScheduleMode, Int]]] =
    new AtomicReference(Map.empty)

  // #1069/#1482: per-host /decision fallback must see the same schedule downtime as the snapshot —
  // the windows of every block-mode named schedule attached to the profile (as synthetic
  // DbSchedules so `scheduleActiveAt` applies unchanged). Named schedules are the sole source.
  private def schedulesFor(pid: ProfileId): Task[List[DbSchedule]] =
    namedScheduleRepo
      .windowsForProfile(pid)
      .map(
        _.map(w =>
          DbSchedule(ScheduleId(0L), pid, "named-schedule", w.days, w.startLocal, w.endLocal, w.tz),
        ),
      )

  // #1849: cache-aware entry point. On a hit, return the cached snapshot and meter `cache_hit` — no
  // rebuild, which is the #1512 win for both ws and (un-migrated) REST poll agents. On a cold,
  // invalidated, or STALE-stamped cache, rebuild once, store, and serve it. With the cache disabled,
  // always rebuild.
  //
  // #1954: a cached entry is a hit only when its stamp is still the current `mutationVersion` — an
  // older stamp means a mutation landed after the build began, so the entry may be stale and we
  // rebuild. `buildVersioned` captures the version BEFORE reading the DB and stores the entry under
  // that stamp, so a build racing a concurrent mutation can never install bytes the next reader will
  // trust as current.
  def snapshots(household: HouseholdId): Task[PolicySnapshots] =
    if (!cacheEnabled) buildSnapshot(household)
    else
      ZIO.succeed(snapshotCache.get.get(household)).flatMap {
        case Some((builtAt, snaps)) if builtAt == versionOf(household) =>
          AppMetrics.recordSnapshotBuild("cache_hit").as(snaps)
        case _                                                         => buildVersioned(household)
      }

  def invalidateMany(households: Iterable[HouseholdId]): UIO[Unit] =
    if (!cacheEnabled) ZIO.unit
    else {
      // Bump the named households' versions so their cache entries built before this mutation are
      // now stale-stamped and their next REST poll rebuilds immediately (fresh bytes), then
      // reconcile in the background so any connected ws router is pushed the change without
      // blocking the mutating request on a build. Bumping (rather than clearing) is what makes this
      // race-safe: an in-flight build that began before this call and completes after it lands
      // stamped with the OLD version, so readers reject it instead of getting a cache HIT on stale
      // bytes (#1954). The push still fires exactly once — the reconcile keys its push decision off
      // `lastPublishedEtag`, not the cache slot. The reconcile ticker is a backstop on the same
      // bound.
      //
      // #2635: both halves are scoped to the NAMED households. A mutation cannot change another
      // household's snapshot — every mutating route's own write is already
      // `WHERE household_id = claims.hh` — so rebuilding the others was work whose result was
      // identical to the cache entry it replaced. The ticker, NOT this path, is what covers the
      // time-dependent transitions that have no mutation behind them; see `reevaluate`.
      //
      // ONE fiber, reconciling sequentially: a fork per household would put every build in
      // flight at once on the shared Hikari pool.
      val hs = households.toList.distinct
      ZIO.succeed(hs.foreach(bumpVersion)) *>
        (ZIO.foreachDiscard(hs)(reevaluateHousehold) *> reconcileBarrier).forkDaemon.unit
    }

  // #1954: rebuild and install under the version observed BEFORE the DB read. The install is a CAS
  // loop that only replaces an entry whose stamp is <= ours, so a slower build (older stamp) can
  // never overwrite a fresher one (newer stamp) — last-writer-wins is replaced by newest-version-
  // wins. Returns the freshly built snapshot to the caller regardless (it reflects every mutation
  // committed before our DB read began).
  private def buildVersioned(household: HouseholdId): Task[PolicySnapshots] =
    ZIO.succeed(versionOf(household)).flatMap { gen =>
      buildSnapshot(household).tap(snap => ZIO.succeed(installSnapshot(household, gen, snap)))
    }

  // #2107: install under this household's slot in the per-household cache map. The CAS loop is
  // unchanged from the single-slot version (#1954) except it swaps the household's entry only:
  // a slower build (older stamp) can never overwrite a fresher one for the SAME household.
  private def installSnapshot(household: HouseholdId, gen: Long, snap: PolicySnapshots): Unit = {
    var swapped = false
    while (!swapped) {
      val cur = snapshotCache.get
      cur.get(household) match {
        case Some((builtAt, _)) if builtAt > gen =>
          swapped = true // a newer-version entry is already present — don't clobber it
        case _                                   =>
          swapped = snapshotCache.compareAndSet(cur, cur.updated(household, (gen, snap)))
      }
    }
  }

  def reevaluate: UIO[Unit] =
    if (!cacheEnabled) ZIO.unit
    else
      // #2630: rebuild and push ONCE PER HOUSEHOLD instead of rebuilding household 1 and
      // broadcasting it. Until now `reevaluate` built `HouseholdId.Default`'s snapshot and handed
      // it to the publisher, which fanned it to every connected router whatever household it
      // belonged to — so a second tenant's router received, persisted and ENFORCED the default
      // household's device names, MACs and blocked hosts (#2630, observed on prod hardware), and
      // never received its own policy on change at all.
      //
      // The target set is the households with a live recipient (the ws registry's connected
      // routers) plus Default. Default is always included so this keeps doing what it did before
      // for the single-household install and for the SPA change-bus sink, which has no household
      // dimension and needs the tick to fire at all; the union with connected households is what is
      // new.
      //
      // #2635: this is the TICKER's sweep and it stays a full sweep. The mutation path no longer
      // comes through here — `invalidate` reconciles only the household it was given — so what is
      // left is exactly the work that has no mutation to name it: a schedule window opening or
      // closing, a daily limit running out, a pause expiring. Those move a household's ETag with no
      // DB write at all, so any narrowing keyed off "recently mutated" would stop pushing schedule
      // edges without a single failing test to say so.
      //
      // The bound is the connected fleet, not the households table. The per-build cost is
      // `policy_snapshot_build_seconds` (#2635) — read the metric, not a comment. This file and
      // `Main.scala` used to carry two different unmeasured figures for it (~2.5 s and ~500 ms);
      // both are gone rather than replaced with a third number that would go stale the same way.
      // The measurement behind the histogram's bucket choice is on #2635.
      //
      // TODO(#1936) is the remaining lever on THIS half: a boundary-scheduled refresh that sleeps
      // until the next real transition instant instead of ticking, so the sweep runs at edges
      // rather than every `snapshotCacheRefreshInterval`.
      publisher.get.targetHouseholds
        .map(_ + HouseholdId.Default)
        .flatMap { hs =>
          ZIO.foreachDiscard(hs)(reevaluateHousehold) *> publishBudgetsExhausted(hs)
        }

  // #2635: the single-household unit of work — rebuild ONE household's snapshot and push it iff
  // that household's ETag moved. Both callers are in this class ([[reevaluate]]'s sweep and the
  // fiber [[invalidateMany]] forks) and both apply the `cacheEnabled` guard upstream, so this stays
  // private: a public overload would be trait surface every implementor has to stub for no caller.
  private def reevaluateHousehold(household: HouseholdId): UIO[Unit] =
    repairDrift(household) *> releaseSharedDevices(household) *>
      ZIO.succeed(versionOf(household)).flatMap { gen =>
        // `foldCauseZIO`, not `foldZIO`: a DEFECT (not just a typed failure) in one household's build
        // would otherwise escape the `foreachDiscard` above and kill the reconcile ticker fiber
        // outright — `Main` runs it as `.repeat(...).forkScoped` with nothing to restart it, so the
        // whole fleet would then sit on stale policy until a redeploy, with the REST poll dormant on
        // a healthy ws link (#2037). Same reasoning AND the same shape as the stamp sink in
        // `RouterWsRegistry`: `suspendSucceed` so a build that throws while its effect is being
        // BUILT is caught by this fold too, rather than escaping into the loop before there is an
        // effect to fold over.
        ZIO
          .suspendSucceed(buildSnapshot(household))
          .foldCauseZIO(
            cause =>
              // Keep the last good cache on a transient build failure (e.g. a DB blip) so the REST poll
              // keeps serving the previous snapshot rather than a cold rebuild storm; the next tick
              // retries. Per household, so one household's blip cannot skip another's push.
              ZIO.logWarningCause(
                s"policy reevaluate: snapshot rebuild failed for household=$household, keeping cache",
                cause,
              ),
            snap => {
              installSnapshot(household, gen, snap)
              // Push only when the ETag actually moved since the last PUSH FOR THIS HOUSEHOLD — the
              // same "change is exactly an ETag move" semantics the REST 200-vs-304 path uses (design
              // §6.2), so we never fan out a frame the routers would treat as unchanged. Keyed off
              // `lastPublishedEtag` (not the cache slot) so a racing REST poll repopulating the cache
              // can't suppress the push.
              //
              // The snapshot goes out WRAPPED in its household (#2630): the publisher cannot read it
              // without naming a recipient, so a sink physically cannot deliver it to another
              // household's router. That is the guard — not this comment, and not a filter downstream
              // that someone can forget to write.
              // #3050: keyed on BOTH variants' ETags, so a move in either pushes. The registry sends
              // each router its own variant; a router whose variant did not move gets its unchanged
              // snapshot again, which the agent applies as a no-op (same content, no dnsmasq
              // restart).
              val etags         = (snap.standard.etag, snap.withoutDailyLimits.etag)
              val prevPublished = swapPublishedEtag(household, etags)
              ZIO
                .when(!prevPublished.contains(etags))(
                  publisher.get.publish(HouseholdScoped(household, snap)),
                )
                .unit
            },
          )
      }

  // #2933: sum the swept households' exhausted-budget counts and set the gauge, once per tick.
  private def publishBudgetsExhausted(households: Set[HouseholdId]): UIO[Unit] =
    ZIO.suspendSucceed {
      val byHousehold = budgetCounts.get()
      val summed      = households.toList
        .flatMap(h => byHousehold.getOrElse(h, Map.empty).toList)
        .groupMapReduce(_._1)(_._2)(_ + _)
      val attached    = attachmentCounts.get()
      val byMode      = households.toList
        .flatMap(h => attached.getOrElse(h, Map.empty).toList)
        .groupMapReduce(_._1)(_._2)(_ + _)
      val ruled       = ruleAttachmentCounts.get()
      val byRuleMode  = households.toList
        .flatMap(h => ruled.getOrElse(h, Map.empty).toList)
        .groupMapReduce(_._1)(_._2)(_ + _)
      AppMetrics.setBudgetsExhausted(summed) *> AppMetrics.setGroupAttachments(byMode) *>
        AppMetrics.setGroupRuleAttachments(byRuleMode)
    }

  // #2843: repair device-assignment drift BEFORE the build, so a repair that changes
  // `devices.profile_id` (a shared device cleared or restored from its check-in) is in this tick's
  // snapshot rather than the next. A failure is logged at ERROR and never blocks the build: the
  // snapshot only reads `devices.profile_id`, which is unchanged by a failed repair, and the next
  // tick retries.
  private def repairDrift(household: HouseholdId): UIO[Unit] =
    clock.instant
      .flatMap(at => ZIO.suspend(repairAssignmentDrift(household, at)))
      .unit
      .catchAllCause(cause =>
        ZIO.logErrorCause(
          s"device assignment drift check failed for household=${household.value}",
          cause,
        ),
      )

  // #2849: release due shared-device check-ins BEFORE the build, so the release is in this tick's
  // snapshot. A release is a policy mutation like any route's, so it bumps the household's version
  // (as `invalidate` does), which stale-stamps any build that read the DB before the write; the
  // build below is this household's reconcile, so nothing is forked. A failure is logged and never
  // blocks the build: a held device already enforces its holder's rules, and the next tick retries.
  private def releaseSharedDevices(household: HouseholdId): UIO[Unit] =
    ZIO
      .suspend(autoCheckout(household))
      .flatMap(n => ZIO.when(n > 0)(ZIO.succeed(bumpVersion(household))))
      .unit
      .catchAllCause(cause =>
        ZIO.logErrorCause(
          s"shared-device auto-checkout failed for household=${household.value}",
          cause,
        ),
      )

  def setPublisher(p: PolicySnapshotPublisher): UIO[Unit] =
    ZIO.succeed(publisher.set(p))

  private def buildSnapshot(household: HouseholdId): Task[PolicySnapshots] =
    // A household gets a PERMISSIVE snapshot — enforcement stops — for either of two reasons, both
    // resolved ENTIRELY server-side and collapsed into the same allow-all wire shape (no new field;
    // the router stays a dumb applier and never learns why):
    //   - #2137: the billing status is `lapsed` (beta→paid flip stop-enforcement, §5.3 "never brick
    //     the network").
    //   - #2382: the operator flipped the server-level per-household "disable enforcement" escape
    //     hatch (`household_settings.enforcement_disabled`).
    // These are the ONLY branches in the enforcement path that short-circuit to permissive; the
    // router wire is never gated, the permissive snapshot serves through the existing fields exactly
    // like a household with no policy. `enforcementDisabled` takes precedence for the metric reason
    // (an explicit operator override is the more actionable signal than an incidental lapse).
    timedBuild {
      for {
        status   <- billingStatusOf(household)
        disabled <- enforcementDisabledOf(household)
        snap     <-
          if (disabled) permissiveBuild(household, "enforcement_disabled")
          else if (status.contains("lapsed")) permissiveBuild(household, "lapsed")
          else buildEnforcingSnapshot(household)
      } yield snap
    }.zipLeft(
      // #1954: test-only suspension point (no-op in production), run at the END of every build
      // whichever branch produced it and BEFORE the caller installs the result in the cache — see
      // `buildBarrier`. #2635: carries the household so a test can name which builds ran, and it is
      // deliberately OUTSIDE the timed window: timing a parked fiber would report it as slow.
      buildBarrier(household),
    )

  /**
   * #2635: time one build and meter it, on success AND on failure. `onExit` rather than a
   * straight-line `nanoTime` pair because the outcome this panel exists to catch — a build creeping
   * toward the tick period — is the one most likely to END in a pool-acquisition timeout, and a
   * success-only sample would drop exactly those. A failure also records
   * `policy_snapshot_build_total{failed}`, so a build that threw is never invisible in both series
   * at once.
   *
   * INTERRUPTION IS NOT A BUILD OUTCOME and is deliberately not sampled at all. `Exit.isFailure` is
   * true for an interrupt, and interruption here is routine rather than exotic: the reconcile
   * ticker is `forkScoped` precisely so it is interrupted before the Hikari pool closes on shutdown
   * (`Main.scala`), and the fiber `invalidateMany` forks is torn down the same way — so counting it
   * would give `result=failed` a nonzero baseline on every single deploy, and would feed the
   * histogram a TRUNCATED duration for a build that was cut short rather than one that ran long.
   * Both would corrupt exactly the signal the new panel exists to read. `onExit`'s finalizer runs
   * uninterruptibly, so these samples would definitely land if we took them.
   *
   * Two limits of that, stated so nobody has to rediscover them:
   *   - An interrupt is excluded HERE, but `recordSnapshotBuild("computed")` fires INSIDE the build
   *     (`buildEnforcingSnapshot` / `permissiveBuild`) and is plainly interruptible, so a build
   *     interrupted after that point is already counted `computed` while contributing no duration
   *     and no `failed`. The window is a couple of continuation boundaries wide; it is not zero.
   *   - A build that ran long and was THEN interrupted contributes no duration sample at all. That
   *     matters more than it looks: `snapshot` builds synchronously on the request fiber via
   *     `buildVersioned`, so a REST poll that disconnects BECAUSE the build was slow is invisible
   *     here. The trade is still right — the alternative makes every ordinary deploy look like a
   *     failure — but neither series is a complete census of builds STARTED.
   *
   * `zio.Clock.nanoTime`, matching every other duration metric in this codebase (`DbMetrics.timed`,
   * the two ws registries).
   */
  private def timedBuild(build: Task[PolicySnapshots]): Task[PolicySnapshots] =
    zio.Clock.nanoTime.flatMap { startedNanos =>
      build.onExit {
        case Exit.Failure(cause) if cause.isInterruptedOnly => ZIO.unit
        case exit                                           =>
          zio.Clock.nanoTime.flatMap { endedNanos =>
            AppMetrics.recordSnapshotBuildDuration((endedNanos - startedNanos) / 1e9) *>
              ZIO.when(exit.isFailure)(AppMetrics.recordSnapshotBuild("failed")).unit
          }
      }
    }

  // #2137/#2382: build (and meter) the shared permissive snapshot. `reason` ∈
  // {lapsed, enforcement_disabled} labels `policy_permissive_snapshot_total`. Still records the
  // normal `recordSnapshotBuild("computed")` + global-policy gauge so the cache-hit ratio and the
  // global-policy gauge stay coherent (a permissive snapshot has an empty global section).
  // #2653: takes the household purely so the snapshot-changed log dedupes per tenant. Every
  // permissive snapshot SHARES ONE ETAG — `permissiveSnapshot` hashes an all-empty `SnapshotCore`
  // and `generatedAt` is not part of the hash — so a shared slot would have let the first lapsed
  // household's line suppress every other's. The same eviction bug, in the other direction, and the
  // one path where two tenants ALWAYS collide on an ETag — `computeEtag` hashes logical content, so
  // two enforcing households can collide too, just not unconditionally. Hence the `household`
  // annotation on the log line: the ETag alone cannot always tell two tenants' lines apart.
  private def permissiveBuild(household: HouseholdId, reason: String): Task[PolicySnapshots] =
    clock.instant.flatMap { now =>
      val snap = PolicyService.permissiveSnapshot(now)
      // No policy is enforced, so no budget is.
      budgetCounts.updateAndGet(_.updated(household, Map.empty))
      attachmentCounts.updateAndGet(_.updated(household, Map.empty))
      ruleAttachmentCounts.updateAndGet(_.updated(household, Map.empty))
      AppMetrics
        .setGlobalPolicy(snap.global.extraAllowed.size, 0)
        .zipRight(logSnapshotChanged(household, snap))
        .zipRight(AppMetrics.recordSnapshotBuild("computed"))
        .zipRight(AppMetrics.recordPermissiveSnapshot(reason))
        .as(PolicySnapshots.same(snap))
    }

  private def buildEnforcingSnapshot(household: HouseholdId): Task[PolicySnapshots] =
    (for {
      // #2107: read only this household's settings/profiles/devices. The blocklist CATALOG
      // (`listCategories` / `loadCategory`) stays global — content is shared across households
      // (design §0.2); only which category ids ship is scoped, and that follows automatically from
      // the scoped profile set via `referencedBlocklistIds` below.
      settings <- householdSettingsRepo.getForHousehold(household)
      now      <- clock.instant
      today = PolicyService.householdLocalDate(now, settings)
      // #1104: today's cap/block state for every profile in one batched read. Same call the
      // /api/time/status/... endpoints use — keeps the snapshot and the UI in lockstep.
      dayStates   <- timeStatusService.dayStateAll(household, now, today, settings)
      _           <- ZIO.succeed(
        budgetCounts.updateAndGet(
          _.updated(household, PolicyService.exhaustedCounts(dayStates.values)),
        ),
      )
      // #1771: snapshot assembly needs the global sentinel too, so it can union the sentinel's
      // resolved extraAllowed/extraBlocked/blocklistIds into every other profile. `listAll`
      // is the user-facing listing and deliberately hides the sentinel.
      allProfiles <- profileRepo.listAllIncludingGlobalForHousehold(household)
      globalProfileOpt = allProfiles.find(_.isGlobal)
      profiles         = allProfiles.filterNot(_.isGlobal)
      devices            <- deviceRepo.listAllForHousehold(household)
      // #3070: the catalog's per-list versions, re-read only after a write to it.
      catalog            <- blocklistCatalog
      // #1630: every profile's per-app assignments — across all modes — as (assignment × host)
      // rows. Replaces the prior `apps + appHostsRaw + appAssigns` fan-out: that path went
      // through `appRepo.listAssignmentsForProfile` (all modes) AND `appTimeLimitRepo` (filtered
      // to time_limited), so the two readers saw different rows and the projections drifted.
      // Now both the per-app enforcement (extraAllowed/extraBlocked) and the structural
      // projections downstream of `TimeStatusService` read the SAME rows through the same fold.
      appLimitsByProfile <- ZIO.foreach(allProfiles)(p =>
        appTimeLimitRepo.listForProfile(p.id).map(p.id -> _),
      )
      // #1379: per-app schedule rules, resolved to (mode, window) pairs per assignment.
      // Folded into the per-app effective disposition below, before app-mode bucketing.
      appSched           <- ZIO.foreach(allProfiles)(p =>
        appRepo.appScheduleWindowsForProfile(p.id).map(p.id -> _),
      )
      // #3004 (design §18.3): each attached group's rules, folded by the same `enforcement`.
      groupSched         <- ZIO.foreach(allProfiles)(p =>
        appRepo.groupScheduleWindowsForProfile(p.id).map(p.id -> _),
      )
      appLimitsMap = appLimitsByProfile.toMap
      appSchedMap   = appSched.toMap
      groupSchedMap = groupSched.toMap
      _ <- ZIO.succeed(
        ruleAttachmentCounts.updateAndGet(
          _.updated(household, PolicyService.ruleAttachmentsByMode(groupSchedMap.values)),
        ),
      )
      _ <- ZIO.succeed(
        attachmentCounts.updateAndGet(
          _.updated(household, PolicyService.attachmentsByMode(appLimitsMap.values.flatten)),
        ),
      )
    } yield {
      // #1771: resolve the global sentinel's rules via the SAME [[computeBlockRules]] path the
      // per-profile policies use (AGENTS.md §single-source-of-truth — no parallel global-rule
      // computation). The sentinel cannot meaningfully contribute `blocked`/schedules/time-limit/
      // paused/defaultDeny — those are write-rejected at the route layer; we additionally zero
      // them out defensively when reading so a dirty row (e.g. a manual SQL toggle) cannot leak a
      // household-wide block.
      def computeRulesFor(p: Profile, dailyLimitsApply: Boolean): BlockRules = {
        val rawState        = dayStates.getOrElse(
          p.id,
          ProfileDayState(p.id, today, None, 0, 0, None, blocked = false, None, Nil),
        )
        // #3050: the router variant with daily limits off sees the day state with the daily limit
        // lifted — the one transform `decideDetailed` applies too.
        val state           =
          if dailyLimitsApply then rawState else PolicyService.withoutDailyLimit(rawState)
        val dispositions    = ProfileAppDispositions.from(appLimitsMap.getOrElse(p.id, Nil))
        val isScheduleBlock = state.blockReason.contains(MacBlockReason.Schedule)
        val (appAllowedHosts, appBlockedHosts) = dispositions.enforcement(
          schedWindows = appSchedMap.getOrElse(p.id, Map.empty),
          capExhausted = PolicyService.dailyCapExhausted(state),
          now = now,
          isScheduleBlock = isScheduleBlock,
          overBudget = PolicyService.appsOverBudget(state).keySet,
          groupWindows = groupSchedMap.getOrElse(p.id, Map.empty),
        )
        PolicyService.computeBlockRules(
          profile = p,
          state = state,
          appExtraAllowed = appAllowedHosts,
          appExtraBlocked = appBlockedHosts,
          blockedNow = dispositions.blockedAppsAt(
            appSchedMap.getOrElse(p.id, Map.empty),
            now,
            groupSchedMap.getOrElse(p.id, Map.empty),
          ),
        )
      }

      // #1771: the sentinel's contribution to every profile — just the carve-out / blocklist
      // fields. `blocked` / `blockReason` are deliberately not folded: the global cannot impose a
      // whole-MAC drop on the household (that is what the architecture's per-profile pause /
      // schedule / time-limit lanes are for; #1769).
      //
      // #3050: everything from here to the snapshot is assembled once per router variant, from the
      // reads above, so the two variants differ ONLY in the daily-limit lane.
      // #3064: each daily-limit variant yields two snapshots — `Unmanaged` devices blocked, and
      // allowed — sharing the same profile rules, so those differ ONLY in the device lane.
      def assemble(dailyLimitsApply: Boolean): (PolicySnapshot, PolicySnapshot) = {
        val globalRulesResolved: BlockRules =
          globalProfileOpt.map(computeRulesFor(_, dailyLimitsApply)) match {
            case Some(r) =>
              r.copy(blocked = false, blockReason = None)
            case None    => BlockRules.allowAll
          }

        val profilePolicies: Map[ProfileId, ProfilePolicy] = profiles.iterator.map { p =>
          // #1104: cap/block state comes from TimeStatusService — the same value the UI reads.
          // Computed before app bucketing because the #1379 carve gate keys off the raw daily-cap
          // condition (used/limit/extensions), independent of the collapsed blockReason.
          // #763/#764/#1379/#1630: collapse this profile's app assignments into the per-MAC
          // BlockRules buckets via the SINGLE fold `ProfileAppDispositions.enforcement`. Schedule
          // windows fold over base mode (an active window overrides the base); the AllowedDuring
          // carve is gated by the daily cap unless the app is exemptFromDaily (design §4.1, §5).
          // `mode=TimeLimited` apps contribute nothing here — they surface via the per-app cap
          // path (`appCapExhaustedHosts` reads `state.perApp`).
          val ownRules = computeRulesFor(p, dailyLimitsApply)

          // #1771: union the global sentinel's resolved extraAllowed / extraBlocked / blocklistIds
          // into every (non-global) profile's rules. Set semantics via `.distinct` after concat —
          // the router's existing extraAllowed-beats-extraBlocked precedence
          // (`feedback_extraallowed_beats_blocked`) means a host that ends up in both lanes via
          // the union still resolves to allow, matching the prior global_* semantics.
          // Under `defaultDeny` the profile's own extraBlocked / blocklistIds are intentionally
          // empty (redundant under block-all per `computeBlockRules`); skip the global union on
          // those two lanes so the wire payload stays consistent with the design intent. The
          // router's whole-MAC drop dominates regardless, so behavior is unchanged either way.
          val rules = ownRules.copy(
            extraAllowed = (ownRules.extraAllowed ++ globalRulesResolved.extraAllowed).distinct,
            extraBlocked =
              if (p.defaultDeny) ownRules.extraBlocked
              else (ownRules.extraBlocked ++ globalRulesResolved.extraBlocked).distinct,
            blocklistIds =
              if (p.defaultDeny) ownRules.blocklistIds
              else (ownRules.blocklistIds ++ globalRulesResolved.blocklistIds).distinct,
          )

          p.id -> ProfilePolicy(name = p.name, rules = rules, failureMode = p.failureMode)
        }.toMap

        // #961/#2847: a profileless device's inline rules (unmanaged or checked-out shared) come
        // from `effectiveDeviceRules`, the same function `decideDetailed` reads.
        // #3064: `allowUnassigned` is the router variant's `allowUnassignedDevices`.
        def devicePoliciesFor(allowUnassigned: Boolean): Map[MacAddress, DevicePolicy] =
          devices.iterator.map { d =>
            val rules = PolicyService.effectiveDeviceRules(d, settings, allowUnassigned)
            d.mac -> DevicePolicy(profileId = d.profileId, name = d.name, rules = rules)
          }.toMap

        val pBlocklistsAll: Map[BlocklistId, Blocklist] = catalog.map { (c, version) =>
          c -> Blocklist(
            version = version,
            url = BlocklistUrl.unsafe(s"/api/blocklists/${c.value}"),
          )
        }.toMap

        // #1318/#1321: assemble the fleet-wide always-reachable host set from the
        // two in-code sources:
        //   - `uiGlobalAllow` — the per-deployment UI / block-page hosts (#1318).
        //   - `infraAllowHosts` — the curated connectivity-check / OCSP / PKI /
        //     captive-portal / gvt2 device-level deps (#1307), which #1321 stops
        //     copying into every profile's `extraAllowed` and ships here ONCE.
        // The router applies `global.extraAllowed` as the top of the precedence
        // ladder (@global_allow, #1319), carving every drop out for every MAC — so
        // these hosts beat every block path identically to the old per-(MAC) ea_
        // copies, with no per-profile duplication and a single ETag-moving source.
        // #1775: the prior DB-backed `global_allow` / `global_blocks` /
        // `global_blocklists` reader was removed (prod tables verified empty
        // 2026-06-16); only the in-code allow set survives. The sentinel-profile
        // path lands in #1771.
        // #1771: the wire `global.extraAllowed` is the union of the sentinel profile's resolved
        // extraAllowed plus the in-code UI + infra host sets. `extraBlocked` and `blocklistIds`
        // additionally carry the sentinel's contribution so a household-wide block list takes
        // effect on every device. `blocked` / `blockReason` stay zeroed — the global section
        // never imposes a whole-MAC drop (the architecture's per-profile lanes do that).
        val globalRules = BlockRules.allowAll.copy(
          extraAllowed =
            (globalRulesResolved.extraAllowed ++ uiGlobalAllow ++ PolicyService.infraAllowHosts).distinct,
          extraBlocked = globalRulesResolved.extraBlocked.distinct,
          blocklistIds = globalRulesResolved.blocklistIds.distinct,
        )

        def finish(devicePolicies: Map[MacAddress, DevicePolicy]): PolicySnapshot = {
          // #1784: scope `blocklists` to only those referenced by some profile (or by the global
          // section / unmanaged-MAC rules). The router fetches and renders every id in this map, so
          // shipping unreferenced lists is wasted work — on prod the difference is hundreds of
          // thousands of directives vs hundreds (see #1412 investigation). Additive-safe on the wire:
          // the agent already iterates whatever ids appear here.
          // The per-device override lane (`devicePolicies → rules → blocklistIds`) is wired in for
          // future-proofing — today the only writer of `DevicePolicy.rules` is the unmanaged-MAC path
          // (above), which sets `blocklistIds = Nil`, so this branch currently contributes nothing.
          val referencedBlocklistIds: Set[BlocklistId] =
            (globalRules.blocklistIds.iterator ++
              profilePolicies.valuesIterator.flatMap(_.rules.blocklistIds) ++
              devicePolicies.valuesIterator.flatMap(_.rules.iterator.flatMap(_.blocklistIds))).toSet
          val pBlocklists: Map[BlocklistId, Blocklist] =
            pBlocklistsAll.view.filterKeys(referencedBlocklistIds).toMap

          val core =
            SnapshotCore(
              globalRules,
              devicePolicies,
              profilePolicies,
              pBlocklists,
              settings.blockEncryptedDns,
            )
          val etag = PolicyService.computeEtag(core)
          val snap = PolicySnapshot(
            etag = etag,
            generatedAt = now.toString,
            global = globalRules,
            devices = devicePolicies,
            profiles = profilePolicies,
            blocklists = pBlocklists,
            // #1912 / #1909: network-wide bypass-disable flag, straight from the
            // household setting. Curated host/IP lists are baked in the agent.
            blockEncryptedDns = settings.blockEncryptedDns,
          )
          snap
        }

        (finish(devicePoliciesFor(false)), finish(devicePoliciesFor(true)))
      }
      val (standard, allowingUnassigned)                                        = assemble(true)
      val (withoutDailyLimits, withoutDailyLimitsAllowingUnassigned)            = assemble(false)
      (
        PolicySnapshots(
          standard = standard,
          withoutDailyLimits = withoutDailyLimits,
          allowingUnassigned = allowingUnassigned,
          withoutDailyLimitsAllowingUnassigned = withoutDailyLimitsAllowingUnassigned,
        ),
        profiles.count(_.defaultDeny),
      )
    }).flatMap { case (snaps, defaultDenyProfiles) =>
      // #3050: metered and logged on the STANDARD variant only. The other differs only in the
      // daily-limit lane, and logging both through the one per-household log slot would make them
      // evict each other and log on every build (the #2653 failure mode).
      val snap = snaps.standard
      // #1318: surface the global-section size + default-deny profile count for operators.
      // #1849: every actual build is a `computed` sample of `policy_snapshot_build_total` — the
      // cache-hit counterpart is metered in `snapshot`. The computed:cache_hit ratio is what proves
      // the cache is doing its job (cache_hit should dominate once the ticker keeps it warm).
      AppMetrics
        .setGlobalPolicy(snap.global.extraAllowed.size, defaultDenyProfiles)
        .zipRight(logSnapshotChanged(household, snap))
        .zipRight(AppMetrics.recordSnapshotBuild("computed"))
        .as(snaps)
    }

  /**
   * #1641: emit an INFO log line carrying the full snapshot JSON the first time we see a given ETag
   * FOR THIS HOUSEHOLD in this process. The swap is the same per-household CAS loop the push-dedupe
   * uses (`swapEtag`) — only the caller whose swap displaced a different etag logs, so concurrent
   * pollers cannot duplicate the line. One line per ETag transition per household (not per poll),
   * bounded by how often that household's policy actually changes.
   *
   * #2653: `household` is threaded in because the dedupe slot is per household — a shared slot let
   * two tenants alternate through it and log on every single rebuild.
   */
  private def logSnapshotChanged(household: HouseholdId, snap: PolicySnapshot): UIO[Unit] =
    ZIO.suspendSucceed {
      val prev = swapEtag(lastSnapshotEtags, household, snap.etag)
      if (prev.contains(snap.etag)) ZIO.unit
      else {
        val json = snap.toJson
        // #602: structured context — etag/op as annotations so ops can filter the
        // snapshot_changed stream without parsing the message. #2653: `household` too, so a line
        // is attributable to its tenant without parsing the JSON body.
        LogContext.annotateAll(
          LogContext.Op        -> "snapshot_changed",
          LogContext.Etag      -> snap.etag.value,
          LogContext.Household -> household.value.toString,
        ) {
          ZIO.logInfo(
            s"event=snapshot_changed household=${household.value} etag=${snap.etag.value} " +
              s"prevEtag=${prev.map(_.value).getOrElse("none")} " +
              s"bytes=${json.length} snapshot=$json",
          )
        }
      }
    }

  // #2107: the household *authorizes* access to a shared category list — the list CONTENT is a
  // global, non-tenant resource (`blocklist_domains` has no `household_id`; the same curated ad/
  // tracker domains are served to every household, design §0.2). So the household is threaded for
  // API symmetry with `snapshot`/`decide` and to make the shared-catalog decision explicit and
  // test-pinnable (pin 5: two households fetch the same category and get byte-identical content),
  // but it deliberately does NOT filter the bytes — there is nothing household-private to scope. The
  // WHICH-lists-ship scoping already happens on the snapshot via the household's `referencedBlocklistIds`;
  // the router only ever fetches ids it saw there.
  def renderBlocklist(
      @scala.annotation.unused household: HouseholdId,
      id: BlocklistId,
  ): Task[Option[(ETag, String)]] =
    for {
      domains <- blocklistRepo.loadCategory(id)
    } yield
      if domains.isEmpty then None
      else {
        val sorted  = domains.toList.map(_.value).sorted
        val version = PolicyService.blocklistContentVersion(sorted)
        val sb      = new StringBuilder
        sb.append(s"# version: $version\n")
        sorted.foreach(d => sb.append(s"$d\n"))
        val body    = sb.toString
        val etag    = ETag.unsafe(s"\"${PolicyService.sha256Hex(body).take(16)}\"")
        Some((etag, body))
      }

  /**
   * Per-host fallback decision. Reads DB rows directly rather than going through the snapshot,
   * since the snapshot's collapsed BlockRules no longer carries the raw schedule / site-limit /
   * category state needed to make a per-host decision. Precedence: allowed-app > paused > schedule
   * > blocked-app > site_time_limit > time_limit > category > allow.
   *
   * #1413/#421: allowed-app (extraAllowed) is checked FIRST so it beats every whole-MAC block path
   * — including Paused and Schedule — exactly as the snapshot/router `@blocked_macs` carve-out does
   * (`ip daddr != @ea_<m>_<a>`). Keeping this endpoint's verdict consistent with what nftables
   * actually enforces is the whole point of the invariant; otherwise an explicitly-allowed app
   * would be reported (and, on agents that consult this endpoint, enforced) as blocked while
   * paused.
   */
  def decideDetailed(
      household: HouseholdId,
      mac: String,
      hostname: String,
      variant: RouterVariant,
  ): Task[PolicyDecision] = {
    val dailyLimitsApply = variant.dailyLimitsApply
    for {
      // #2107: scope the settings + device lookup to the router's household. The device's
      // `profileId` (resolved below) is therefore already this household's profile, so the
      // downstream `profileRepo.findById(pid)` needs no separate predicate — a MAC that exists in
      // another household is simply not found here (degrades to allow-all NoProfile), never
      // resolving the other household's same-MAC row.
      settings <- householdSettingsRepo.getForHousehold(household)
      now      <- clock.instant
      today = PolicyService.householdLocalDate(now, settings)
      device <- deviceRepo
        .listAllForHousehold(household)
        .map(_.find(_.mac.value.equalsIgnoreCase(mac)))
      result <- device.flatMap(_.profileId) match {
        case None      =>
          // #2652: no profile assignment ⇒ nothing to carry. `dayState` is `None` rather than an
          // empty state so a consumer can tell "no profile" from "profile with zero minutes".
          // #2847: the verdict comes from the snapshot's own `effectiveDeviceRules`, so this
          // reports `CheckedOut` / `Unmanaged` exactly when the router drops the MAC for that
          // reason. A MAC with no device row is not in the snapshot either, so it stays allowed.
          val inline   = device.flatMap(
            PolicyService.effectiveDeviceRules(_, settings, variant.allowUnassignedDevices),
          )
          val response = inline.filter(_.blocked) match {
            case Some(r) =>
              RouterDecisionResponse(
                ConnectionDecision.Block,
                BlockReason.asWire(r.blockReason.getOrElse(BlockReason.Blocked)),
                None,
              )
            case None    =>
              RouterDecisionResponse(
                ConnectionDecision.Allow,
                BlockReason.asWire(BlockReason.NoProfile),
                None,
              )
          }
          ZIO.succeed(PolicyDecision(response, None, None))
        case Some(pid) =>
          for {
            pOpt            <- profileRepo.findById(pid)
            scheds          <- schedulesFor(pid)
            // #1544: the per-profile aggregation (used/extension minutes, the daily-cap-exhausted
            // gate, per-site usage, and the paused→schedule→time-limit precedence) is read from the
            // SAME `ProfileDayState` the snapshot consumes — `TimeStatusService.todaysState` — rather
            // than re-folded by hand here. This collapses the largest hand-maintained mirror in the
            // policy code (the old `siteGroups`/`byApp`/`exemptPats`/`perMacTot`/`totalMins`/
            // `capExhausted` re-derivation) so the block-page reason and the snapshot's nftables
            // enforcement cannot drift. Only the genuinely per-HOST matching stays below.
            state           <- timeStatusService.todaysState(household, now, settings, pid)
            // #1630: read the unified `appTimeLimitRepo` rows (all modes) so the per-host
            // /decision fallback shares the same fold as the snapshot via
            // `ProfileAppDispositions.from`. Before #1630 this path fetched `appAssigns` +
            // `appHostsByApp` and called the legacy `expandAppDispositions`, while
            // `TimeStatusService` read a `mode='time_limited'`-filtered version of the same
            // table — the divergence behind #1630.
            appLimits       <- appTimeLimitRepo.listForProfile(pid)
            // #1379: per-app schedule windows for this profile's assignments, used to fold each
            // app's effective disposition + carve gate exactly as the snapshot does.
            appSchedWindows <- appRepo.appScheduleWindowsForProfile(pid)
            // #3004: the group rules, so this path folds exactly as the snapshot does.
            groupWindows    <- appRepo.groupScheduleWindowsForProfile(pid)
            res             <- pOpt match {
              case None    =>
                ZIO.succeed(
                  RouterDecisionResponse(
                    ConnectionDecision.Allow,
                    BlockReason.asWire(BlockReason.NoProfile),
                    None,
                  ),
                )
              case Some(p) =>
                val h = hostname.toLowerCase.stripSuffix(".")

                // #1544: the canonical day state for this profile (same source as the snapshot).
                // `todaysState` returns `Some` for any existing profile; default defensively to an
                // empty state so a race that deletes the profile mid-decision degrades to allow-all
                // rather than failing.
                val rawDayState = state.getOrElse(
                  ProfileDayState(pid, today, None, 0, 0, None, blocked = false, None, Nil),
                )
                // #3050: the same daily-limit lift the snapshot's router variant applies.
                val dayState    =
                  if dailyLimitsApply then rawDayState
                  else PolicyService.withoutDailyLimit(rawDayState)

                // #1379: the daily-cap-exhausted condition the AllowedDuring carve gate keys off —
                // read off the shared state (`dailyCapExhausted`) instead of re-folding the per-MAC
                // totals, so it agrees with the snapshot's gate by construction.
                val capExhausted = PolicyService.dailyCapExhausted(dayState)

                // #1379/#1630: fold each app's effective disposition (schedule windows over base
                // mode) + the carve gate via the SINGLE fold `ProfileAppDispositions.enforcement`
                // — exactly as the snapshot does. A non-exempt allowed_during app whose cap is
                // exhausted is NOT carved, so it correctly falls through to the time_limit block
                // below; an exempt one (or one under cap) is carved and beats it.
                // #1679/#1742: read the carve gate off the precedence-collapsed `dayState.blockReason`
                // — the SAME source the snapshot's own `isScheduleBlock` reads (via
                // `state.blockReason.contains(Schedule)`). This collapses the prior drift where this path re-derived schedule
                // activity from raw schedules (`scheduleBlock(scheds, now).nonEmpty`) and disagreed
                // with the snapshot on a Paused+schedule-active profile (Paused outranks Schedule in
                // the documented precedence — AGENTS.md §Architectural model — so the toggle must
                // NOT fire there; #1679 is schedule-scope only). `scheduleBlock(scheds, now)` is
                // still consulted below for the actual whole-MAC schedule short-circuit (after the
                // pause check, so its semantics match the precedence by construction).
                val isScheduleBlock          =
                  dayState.blockReason.contains(MacBlockReason.Schedule)
                val dispositions             = ProfileAppDispositions.from(appLimits)
                // #3004: the snapshot's `blockedNow`, from the same resolver.
                val blockedNow               =
                  dispositions.blockedAppsAt(appSchedWindows, now, groupWindows)
                val (appAllowed, appBlocked) =
                  dispositions
                    .enforcement(
                      appSchedWindows,
                      capExhausted,
                      now,
                      isScheduleBlock,
                      PolicyService.appsOverBudget(dayState).keySet,
                      groupWindows,
                    )

                // #1515: the per-profile carve set the snapshot puts in `extraAllowed`, reproduced
                // here so /decision agrees with what nftables enforces. It is the allowed/allowed_during
                // app hosts PLUS the whole host-set of every exempt-from-daily app still under its own
                // per-app cap (`exemptUnderCapHosts`) — the latter is the #1513 fix at the /decision
                // layer: an exempt app under cap must beat a whole-MAC pause/schedule block, so it has
                // to be checked BEFORE the pause/schedule short-circuits below. Under a HARD pause the
                // snapshot empties the per-profile `extraAllowed` (only `global` survives), so we drop
                // the carve here too — keeping the two readings identical (#1532).
                val isHardPause    =
                  p.pauseMode == PauseMode.Hard &&
                    dayState.blockReason.contains(MacBlockReason.Paused)
                val profileAllowed =
                  if isHardPause then Nil
                  else
                    (appAllowed ++ PolicyService.exemptUnderCapHosts(dayState, blockedNow)).distinct

                // #1413/#421: extraAllowed beats EVERY whole-MAC block — incl.
                // Paused/Schedule — so check the allowed-app list first, before
                // the pause/schedule short-circuits. This matches the snapshot/
                // router `ip daddr != @ea_<m>_<a>` carve-out.
                if matchesAny(h, profileAllowed) then
                  ZIO.succeed(
                    RouterDecisionResponse(
                      ConnectionDecision.Allow,
                      BlockReason.asWire(BlockReason.ExtraAllowed),
                      None,
                    ),
                  )
                else if p.paused then
                  ZIO.succeed(
                    RouterDecisionResponse(
                      ConnectionDecision.Block,
                      BlockReason.asWire(MacBlockReason.Paused),
                      None,
                    ),
                  )
                else
                  scheduleBlock(scheds, now) match {
                    case Some(r) => ZIO.succeed(r)
                    case None    =>
                      if matchesAny(h, appBlocked) then
                        ZIO.succeed(
                          RouterDecisionResponse(
                            ConnectionDecision.Block,
                            BlockReason.asWire(BlockReason.ExtraBlocked),
                            None,
                          ),
                        )
                      else
                        timeLimitBlockFromState(h, now, settings, dayState) match {
                          case Some(r) => ZIO.succeed(r)
                          // #1980: a TimeLimited app host still within its own budget beats a
                          // category-blocklist drop. Checked AFTER pause / schedule / blocked-app /
                          // time_limit (so it stays subordinate to every whole-MAC and per-app cap
                          // block — the ordering is the /decision analogue of the snapshot's
                          // `!state.blocked` gate) but BEFORE `categoryBlock`, mirroring the
                          // snapshot's `extraAllowed`-beats-`bl_` precedence. Shares the single
                          // `timeLimitedUnderCapHosts` definition with the snapshot (#1532).
                          case None
                              if matchesAny(
                                h,
                                PolicyService.timeLimitedUnderCapHosts(dayState, blockedNow),
                              ) =>
                            ZIO.succeed(
                              RouterDecisionResponse(
                                ConnectionDecision.Allow,
                                BlockReason.asWire(BlockReason.ExtraAllowed),
                                None,
                              ),
                            )
                          case None    =>
                            categoryBlock(p.blockedCategories, h).map {
                              case Some(cat) =>
                                RouterDecisionResponse(
                                  ConnectionDecision.Block,
                                  BlockReason.asWire(BlockReason.Category(cat)),
                                  None,
                                )
                              case None      =>
                                // #1545: BlockReason.Allow's canonical asWire is "allow"; this
                                // allow-path has historically emitted the "allowed" alias on the
                                // wire and the back-compat rules forbid changing it (fromWire
                                // accepts both → Allow), so this single case stays a literal.
                                RouterDecisionResponse(ConnectionDecision.Allow, "allowed", None)
                            }
                        }
                  }
            }
            // #2652: hand back the profile row and the day state this verdict was derived from, so
            // the block page renders `profileName` / `usedMinutes` off the SAME reading rather than
            // recomputing them (a second whole-day presence aggregation, and a second chance to
            // disagree). `state` is `TimeStatusService.todaysState`'s own Option — `None` for a
            // profile row that vanished mid-decision, which is also when `pOpt` is `None`.
          } yield PolicyDecision(res, pOpt, state, budgetOf(res, state))
      }
    } yield result
  }

  /**
   * #2933 (design §8): the budget behind an `app_time_limit` verdict, looked up by the verdict's
   * own label in the state it was derived from, so the block page names exactly the budget (and
   * window) that blocked. `None` for every other verdict.
   */
  private def budgetOf(
      res: RouterDecisionResponse,
      state: Option[ProfileDayState],
  ): Option[ExhaustedBudget] =
    BlockReason.fromWire(res.reason) match {
      case BlockReason.AppTimeLimit(label) =>
        state.flatMap(st => PolicyService.exhaustedBudgets(st).find(_.label == label))
      case _                               => None
    }

  private def scheduleBlock(
      schedules: List[DbSchedule],
      now: Instant,
  ): Option[RouterDecisionResponse] = {
    schedules.find(s => PolicyService.scheduleActiveAt(s, now)).map { s =>
      // expiresAt for an active schedule = the next instant the window's `endLocal`
      // occurs in the schedule's tz. For overnight windows where we're past startLocal
      // it's tomorrow's endLocal; otherwise it's today's endLocal (which may be in the
      // past for the "tail" of a previous day's overnight window — handled below).
      val expiresAt = PolicyService.scheduleEndInstantAfter(s, now)
      RouterDecisionResponse(
        ConnectionDecision.Block,
        BlockReason.asWire(MacBlockReason.Schedule),
        Some(expiresAt.toString),
      )
    }
  }

  /**
   * #1544: the per-host site-limit / daily-limit verdict, read off the shared [[ProfileDayState]]
   * (`state.perApp` for per-app usage + limits, `state.usedMinutes`/`dailyLimitMinutes`/
   * `extensionMinutes` for the daily cap) rather than re-aggregating from raw rows. The per-HOST
   * part — matching `hostname` against an app's host-set — stays here; the AGGREGATION comes from
   * `TimeStatusService`, so this path can no longer drift from the snapshot's
   * `appLimitExtraBlocked` / `assemble` cap evaluation. `state.perApp` carries one entry per app,
   * with `usedMinutes` aggregated across the whole host-set and `dailyLimitMinutes` the app's site
   * cap — exactly the `sd.usedMinutes >= sd.dailyLimitMinutes` test the snapshot uses to fill
   * `extraBlocked`.
   */
  private def timeLimitBlockFromState(
      hostname: String,
      now: Instant,
      settings: HouseholdSettings,
      state: ProfileDayState,
  ): Option[RouterDecisionResponse] = {
    // Time-limit blocks expire at the next household daily-reset Instant.
    val resetAt     = PolicyService.nextDailyResetAfter(settings, now)
    // #2933 (design §7.1, §8): the same `appsOverBudget` the snapshot's `extraBlocked` reads, so the
    // two cannot diverge (#1532). The first exhausted budget containing the host labels the block
    // (`app:<slug>` or `group:<id>`), and its `resetAt` is the end of the exhausted window: the next
    // daily reset, or the next week start.
    val over        = PolicyService.appsOverBudget(state)
    val appLimitHit = state.perApp.collectFirst {
      // #1899 (shared-hosts S4): match only the app's DISTINCTIVE hosts — a shared backend is never
      // app-cap-blocked, so the /decision fallback agrees with the snapshot's `appCapExhaustedHosts`
      // (which also reads `distinctiveHosts`). Keeps the two paths from diverging (#1532).
      case sd
          if over.contains(sd.appId) &&
            sd.distinctiveHosts.exists(hp => HostMatch.matchesPattern(hostname, hp)) =>
        over(sd.appId)
    }
    appLimitHit
      .map(b =>
        RouterDecisionResponse(
          ConnectionDecision.Block,
          BlockReason.asWire(BlockReason.AppTimeLimit(b.label)),
          Some(b.window match {
            case BudgetWindow.Day  => resetAt.toString
            case BudgetWindow.Week => b.weekResetsAt.getOrElse(resetAt).toString
          }),
        ),
      )
      .orElse {
        // #1515: no exempt-app guard is needed here anymore. An exempt-from-daily app still under
        // its own cap is carved into `profileAllowed` and allowed upstream (before this runs), and
        // one over its cap is caught by `appLimitHit` above — so by the time we reach the daily cap
        // the host is never daily-exempt. The daily-cap predicate is the shared
        // [[dailyCapExhausted]] (the same one the snapshot's `state.blocked` / TimeLimit reason
        // folds), so the per-host /decision and the snapshot can't fold the daily cap differently
        // (#1532).
        Option.when(PolicyService.dailyCapExhausted(state))(
          RouterDecisionResponse(
            ConnectionDecision.Block,
            BlockReason.asWire(MacBlockReason.TimeLimit),
            Some(resetAt.toString),
          ),
        )
      }
  }

  private def categoryBlock(
      cats: List[BlocklistId],
      hostname: String,
  ): Task[Option[BlocklistId]] =
    blocklistRepo.loadAll.map { allLists =>
      cats.find { cat =>
        val list = allLists.getOrElse(cat, Set.empty)
        matchesDomainOrParent(hostname, list.map(_.value))
      }
    }

  private def matchesAny(domain: String, patterns: List[Hostname]): Boolean =
    patterns.exists(p => HostMatch.matchesPattern(domain, p.value))

  // Pattern matching is FQDN-only by design (#391). The decision endpoint
  // receives `RouterDecisionRequest.hostname: Hostname`, which the type system
  // already constrains to FQDN-shape (Hostname.parse rejects IPv4 literals),
  // so an IP literal can't even reach this matcher. Shared with Presence and
  // UsageTraffic via HostMatch (#1085).
  private def matchesDomainOrParent(domain: String, list: Set[String]): Boolean =
    HostMatch.hasApexMatch(domain, list)

}

private case class SnapshotCore(
    global: BlockRules,
    devices: Map[MacAddress, DevicePolicy],
    profiles: Map[ProfileId, ProfilePolicy],
    blocklists: Map[BlocklistId, Blocklist],
    blockEncryptedDns: Boolean,
)

object PolicyService {

  /**
   * #961/#2847: the inline per-MAC `rules` a device ships with, or `None` when it takes its
   * profile's rules (or, with no profile, is allowed). The single source for both the snapshot's
   * device mapping and `decideDetailed`'s no-profile branch, so `GET /api/blocked` names the reason
   * the router drops for.
   *
   *   - shared, no holder: blocked as `CheckedOut`, whatever the unmanaged-device policy is
   *     (docs/design/shared-devices.md §7.1). A shared device with a holder has `profileId` set and
   *     takes the holder's rules unchanged.
   *   - not shared, no profile, policy "block": blocked as `Unmanaged` — unless `allowUnassigned`
   *     (#3064: the router variant's `allowUnassignedDevices`, set on a newly enrolled router).
   *   - otherwise `None`.
   *
   * No hosts are carved out here. The UI / block-page / infra hosts live in `global.extraAllowed`
   * (#1318/#1321), which the router applies ahead of every drop, so the block page and the SPA
   * still load. The router enforces both shapes through its existing per-MAC override path.
   */
  def effectiveDeviceRules(
      device: Device,
      settings: HouseholdSettings,
      allowUnassigned: Boolean,
  ): Option[BlockRules] =
    if device.profileId.nonEmpty then None
    else if device.shared then Some(wholeMacBlock(MacBlockReason.CheckedOut))
    else if settings.unmanagedMacPolicy.policy == "block" && !allowUnassigned then
      Some(wholeMacBlock(MacBlockReason.Unmanaged))
    else None

  private def wholeMacBlock(reason: MacBlockReason): BlockRules =
    BlockRules(
      blocked = true,
      blockReason = Some(reason),
      extraBlocked = Nil,
      extraAllowed = Nil,
      blocklistIds = Nil,
      blockIpOnly = false,
    )

  val layer: ZLayer[
    AppConfig & ProfileRepo & NamedScheduleRepo & HouseholdSettingsRepo & TimeLimitRepo &
      AppTimeLimitRepo & DeviceRepo & BlocklistRepo & TrafficReportRepo & TimeExtensionRepo &
      AppRepo & TimeStatusService & Clock & wifihaven.api.db.HouseholdBillingRepo &
      DeviceAssignmentRepo & SharedDeviceCheckoutJob,
    Nothing,
    PolicyService,
  ] = ZLayer.fromFunction {
    (
        cfg: AppConfig,
        pr: ProfileRepo,
        nsr: NamedScheduleRepo,
        hsr: HouseholdSettingsRepo,
        tlr: TimeLimitRepo,
        atlr: AppTimeLimitRepo,
        dr: DeviceRepo,
        blr: BlocklistRepo,
        trr: TrafficReportRepo,
        er: TimeExtensionRepo,
        ar: AppRepo,
        tss: TimeStatusService,
        clk: Clock,
        hbr: wifihaven.api.db.HouseholdBillingRepo,
        dar: DeviceAssignmentRepo,
        job: SharedDeviceCheckoutJob,
    ) =>
      new PolicyServiceLive(
        pr,
        hsr,
        tlr,
        atlr,
        dr,
        blr,
        trr,
        er,
        ar,
        tss,
        clk,
        cfg.policy.uiAllowedHostsParsed,
        nsr,
        // #1849: production turns the computed-snapshot cache ON. The REST poll path then reads the
        // cache (#1512), and the reconcile ticker (Main) + `invalidate` (mutating routes) keep it
        // fresh and drive the push-on-change to connected ws routers.
        cacheEnabled = true,
        // #2137: the billing-status gate reads the household's status from HouseholdBillingRepo. A
        // read blip fails toward enforcing (None ⇒ not lapsed ⇒ normal snapshot) so a transient DB
        // hiccup never flips the whole fleet permissive.
        billingStatusOf = hid =>
          hbr
            .findByHousehold(hid)
            .map(_.map(_.status))
            .catchAll { e =>
              ZIO
                .logWarning(
                  s"policy: billing-status read failed for household ${hid.value}: ${e.getMessage}",
                )
                .as(None)
            },
        // #2382: the escape-hatch reader — the flag is a behavioral setting, read straight off the
        // household's own `household_settings` row (leak-safe per-household via #2386). Like the
        // billing read it fails toward ENFORCING (false) on a DB blip so a transient hiccup never
        // flips a household permissive.
        enforcementDisabledOf = hid =>
          hsr
            .enforcementDisabled(hid)
            .catchAll { e =>
              ZIO
                .logWarning(
                  s"policy: enforcement-disabled read failed for household ${hid.value}: ${e.getMessage}",
                )
                .as(false)
            },
        // #2843: the standing drift check on every per-household reevaluate tick.
        repairAssignmentDrift = dar.repairDrift,
        // #2849: release due shared-device check-ins on the same tick.
        autoCheckout = job.run,
      )
  }

  /**
   * #1307: curated infrastructure hosts that every device needs reachable for an allowed-mode app
   * to actually work — connectivity-check probes, CA OCSP/CRL responders, and the Apple/Google edge
   * CDNs that serve those. The whole-MAC `@blocked_macs` drop (paused / schedule / daily-limit)
   * only spares each profile's explicit `extraAllowed` hosts, so without these an allowed app's
   * apex host resolves while its transitive dependencies are dropped and the app *appears* blocked.
   *
   * #1321: these ship ONCE via `global.extraAllowed` (unioned in by `PolicyServiceLive.snapshot`),
   * not copied into every profile. The router applies the global section as the top of its
   * precedence ladder (@global_allow, #1319), carving every drop out for every MAC — so they still
   * beat the block exactly as the old per-(MAC) ea_ copies did, now from a single fleet-wide source
   * with no per-profile duplication. This stays deliberately functional, not a new snapshot field —
   * the router needs the hosts, not the reason they're allowed (#1311).
   *
   * #1503: the host list itself is now derived from the single canonical [[InfraHosts.canonical]]
   * list, shared with the `Presence` suppression set — "infra we must always allow" and "infra that
   * must not count as engagement" are the same device-level set, and maintaining two hand-curated
   * copies let them drift (the #1499 over-count leak). The device-infra-only boundary (no rotating
   * per-app CDN hosts such as `*.akamai.net` / `*.fastly.net`, which attribute to the app via its
   * branded domains) and the per-app-CDN rationale now live on [[InfraHosts]] and are unchanged.
   */
  val infraAllowHosts: List[Hostname] = InfraHosts.canonical.map(Hostname.unsafe)

  /** Content-derived version: first 16 hex chars of SHA-256 over sorted domain list. */
  def blocklistContentVersion(domains: Iterable[String]): String = {
    val body = domains.toList.sorted.mkString("\n")
    sha256Hex(body).take(16)
  }

  def sha256Hex(s: String): String = {
    val md = MessageDigest.getInstance("SHA-256")
    md.digest(s.getBytes("UTF-8")).map("%02x".format(_)).mkString
  }

  def hashToken(raw: String): Sha256Hex = Sha256Hex.unsafe(sha256Hex(raw))

  /**
   * #2137: the permissive (allow-all) snapshot served for a `lapsed` household — enforcement stops
   * (design §5.3). Empty everything (global inert, no devices/profiles/blocklists, encrypted-DNS
   * block off): functionally identical to a household with no policy, i.e. as if the router had
   * been removed. Built through the existing wire fields — no new field, no wire change. The ETag
   * is computed over the same [[SnapshotCore]] path so cache/publish semantics are unchanged.
   */
  def permissiveSnapshot(now: java.time.Instant): PolicySnapshot = {
    val core = SnapshotCore(
      global = BlockRules.allowAll,
      devices = Map.empty,
      profiles = Map.empty,
      blocklists = Map.empty,
      blockEncryptedDns = false,
    )
    PolicySnapshot(
      etag = computeEtag(core),
      generatedAt = now.toString,
      global = BlockRules.allowAll,
      devices = Map.empty,
      profiles = Map.empty,
      blocklists = Map.empty,
      blockEncryptedDns = false,
    )
  }

  /** Deterministic ETag over snapshot logical content. */
  private[policy] def computeEtag(core: SnapshotCore): ETag = {
    val parts = scala.collection.mutable.ArrayBuffer.empty[String]
    // #1318: the global section is part of the snapshot's logical content, so a change to it must
    // move the ETag (and re-poll the fleet) even when no device/profile changed.
    parts += s"global:${blockRulesSig(core.global)}"
    core.devices.toList.sortBy(_._1.value).foreach { case (mac, d) =>
      val ruleSig = d.rules.fold("-")(blockRulesSig)
      parts += s"dev:${mac.value}|${d.profileId.map(_.value).getOrElse("-")}|${d.name}|$ruleSig"
    }
    core.profiles.toList.sortBy(_._1.value).foreach { case (pid, pp) =>
      parts += s"p:${pid.value}|${pp.name}|fm:${FailureMode
          .asString(pp.failureMode)}|${blockRulesSig(pp.rules)}"
    }
    core.blocklists.toList
      .sortBy(_._1.value)
      .foreach((k, v) => parts += s"bl:${k.value}=${v.version.value}")
    // #1912: the network-wide bypass-disable flag is logical snapshot content,
    // so toggling it must move the ETag and re-poll the fleet.
    parts += s"bed:${core.blockEncryptedDns}"
    ETag.unsafe("\"sha256:" + sha256Hex(parts.mkString("\n")) + "\"")
  }

  private def blockRulesSig(r: BlockRules): String = {
    val reason = r.blockReason.map(MacBlockReason.asString).getOrElse("-")
    val eb     = r.extraBlocked.map(_.value).sorted.mkString(",")
    val ea     = r.extraAllowed.map(_.value).sorted.mkString(",")
    val bl     = r.blocklistIds.map(_.value).sorted.mkString(",")
    s"b=${r.blocked}|r=$reason|eb=$eb|ea=$ea|bl=$bl|ip=${r.blockIpOnly}"
  }

  /**
   * #354 / #1104: collapse a profile's `ProfileDayState` plus its app & site-limit context into the
   * effective `BlockRules` served in the snapshot. `state` carries the canonical `blocked` and
   * `blockReason` already evaluated by `TimeStatusService.fold` (same precedence Paused > Schedule
   * > TimeLimit). This function only adds the app/site-limit wiring around it.
   *
   * #1318: two changes.
   *   1. The UI / block-page hosts are NO LONGER unioned here — they moved to `global.extraAllowed`
   *      (see `PolicyServiceLive.uiGlobalAllow`), which carves out every block fleet-wide. 2.
   *      Default-deny (`profile.defaultDeny`): collapse to block-all (`blocked = true` +
   *      `DefaultDeny` reason, unless a stronger Paused/Schedule/TimeLimit reason already applies)
   *      with only the profile/device allow list reachable. `extraBlocked` / `blocklistIds` are
   *      omitted because they are redundant under block-all (design §4). `blockIpOnly` still
   *      applies — default-deny + `blockIpOnly` is the strictest combination.
   */
  private[policy] def computeBlockRules(
      profile: Profile,
      state: ProfileDayState,
      appExtraAllowed: List[Hostname] = Nil,
      appExtraBlocked: List[Hostname] = Nil,
      // #3004: [[ProfileAppDispositions.blockedAppsAt]] for the under-budget carves below.
      blockedNow: Set[AppId] = Set.empty,
  ): BlockRules = {
    // #1505/#1515: per-app cap exhaustion blocks the app's WHOLE host-set together — `state.perApp`
    // carries one entry per app with usage aggregated (gap-bridged) across the whole host-set, so
    // when that aggregate hits the limit ALL of the app's hosts go to extraBlocked, not just the one
    // whose traffic crossed. Shared with the /decision fallback via `appCapExhaustedHosts` so the
    // two cannot diverge (#1532).
    val appLimitExtraBlocked: List[Hostname] = appCapExhaustedHosts(state)

    // #1105/#1515: time_limited app hosts with exemptFromDaily=true carve around the MAC-level
    // @blocked_macs drop while the app's aggregate is still under its own cap — for the WHOLE
    // host-set. The exempt flag's original role was just to exclude the app from the daily tally;
    // without this carve-out, hitting the profile cap silently dropped the exempt app too, violating
    // the "Khan doesn't count" contract (#1513). Naturally transitions allow → block as the app's
    // aggregate exhausts (appLimitExtraBlocked above takes over and extraAllowed-beats-extraBlocked
    // at the router; see feedback_extraallowed_beats_blocked). Shared with /decision via
    // `exemptUnderCapHosts` (#1532).
    val appExemptAllowedHosts: List[Hostname] = exemptUnderCapHosts(state, blockedNow)

    // #1418: hard pause is a true off-switch. When this profile is paused AND
    // its pause_mode is `hard`, drop even the app/exempt/infra carve-outs — only
    // the deployment's UI hosts survive so the kid still sees the block page and
    // the admin SPA loads on the household LAN. We gate on the *effective* block
    // reason being Paused (not merely the flag) so the hard mode only bites when
    // the profile is actually paused; a hard-mode profile blocked for some other
    // reason (schedule, time limit) keeps the normal soft carve-outs. The router
    // stays oblivious: an empty `extraAllowed` simply means no `ea_` carve-out,
    // so the @blocked_macs drop is unconditional — no "hard vs soft" on the wire.
    val isHardPause =
      profile.pauseMode == PauseMode.Hard && state.blockReason.contains(MacBlockReason.Paused)

    // #763: app expansion is additive. A host in both an allowed-mode app and
    // a blocked-mode app will appear in both lists; the router's
    // extraAllowed-beats-extraBlocked precedence then makes "allow wins" — same
    // semantics it already applies to the per-profile own lists (see
    // feedback_extraallowed_beats_blocked).
    //
    // #1321: the curated infra allowlist (connectivity-check / OCSP / CDN deps
    // of an allowed app) is NO LONGER copied per-profile. It moved to
    // `global.extraAllowed` (see `PolicyServiceLive.snapshot`), which the router
    // carves out of every drop for every MAC (@global_allow, #1319) — so infra
    // hosts still beat every block path, now from a single fleet-wide source
    // instead of duplicated into each profile's `extraAllowed`. The deployment UI
    // hosts moved to the global section earlier (#1318) for the same reason.
    //
    // #1418: under a hard pause, drop even the app/exempt carve-outs — per-profile
    // `extraAllowed` goes empty so the router drops the MAC unconditionally (no
    // `ip daddr != @ea_…`). The always-reachable global hosts (UI / block page +
    // admin SPA, and now the infra allowlist) still survive because they live in
    // `global.extraAllowed`, the top of the router's precedence ladder (#1319) —
    // so a hard pause remains a true off-switch for every per-profile carve-out,
    // sparing only the fleet-wide always-reachable set.
    // #1980: a TimeLimited app still within its own per-app budget carves its FULL host-set (main +
    // shared) into extraAllowed so it beats category-blocklist membership at the router (#421). Gated
    // on the profile NOT being whole-MAC blocked: unlike the exempt carve above (which beats
    // pause/schedule/daily-limit), this allow only outranks the per-host blocklist drop and stays
    // subordinate to the whole-MAC block paths — the time budget governs *when* the host is
    // reachable, the blocklist never *whether*. When the app's own cap exhausts it drops out of
    // `timeLimitedUnderCapHosts` and `appLimitExtraBlocked` takes over (the redundant blocklist drop
    // is fine).
    val timeLimitedUnderCap =
      if (state.blocked) Nil else timeLimitedUnderCapHosts(state, blockedNow)

    val profileExtraAllowed =
      if (isHardPause) Nil
      else (appExtraAllowed ++ appExemptAllowedHosts ++ timeLimitedUnderCap).distinct

    if (profile.defaultDeny)
      // #1318: default-deny baseline. Block-all with only the profile/device
      // allow list reachable; `global.extraAllowed` carves out separately at the
      // router. `DefaultDeny` is the lowest-precedence reason, so a concurrent
      // Paused/Schedule/TimeLimit (already folded into `state`) wins the
      // block-page copy. extraBlocked/blocklistIds omitted — redundant under
      // block-all.
      BlockRules(
        blocked = true,
        blockReason = state.blockReason.orElse(Some(MacBlockReason.DefaultDeny)),
        extraBlocked = Nil,
        extraAllowed = profileExtraAllowed,
        blocklistIds = Nil,
        blockIpOnly = profile.blockIpOnly,
      )
    else
      BlockRules(
        blocked = state.blocked,
        blockReason = state.blockReason,
        extraBlocked = (appExtraBlocked ++ appLimitExtraBlocked).distinct,
        extraAllowed = profileExtraAllowed,
        blocklistIds = profile.blockedCategories,
        blockIpOnly = profile.blockIpOnly,
      )
  }

  // ── #1379: per-app schedules ──────────────────────────────────────────────

  /**
   * #3050: `state` as a router with daily limits switched off sees it — the profile's daily limit
   * lifted, exactly as if none were configured (`dailyLimitMinutes = None`, never exhausted,
   * #1627). A whole-MAC `TimeLimit` block is lifted with it. Pause and schedule blocks outrank
   * `TimeLimit` (`TimeStatusService.assemble`), so a state blocked for either keeps its block, and
   * the lower-precedence `DefaultDeny` is re-applied downstream by [[computeBlockRules]] as usual.
   * Usage is untouched: minutes on such a router still count toward the profile's daily total.
   * Per-app and group budgets are untouched too (`perApp` / `perGroup`).
   *
   * The ONE definition of "daily limits off" — the snapshot variant and `decideDetailed` both call
   * it (AGENTS.md#single-source-of-truth).
   */
  def withoutDailyLimit(state: ProfileDayState): ProfileDayState = {
    val lifted = state.blockReason.contains(MacBlockReason.TimeLimit)
    state.copy(
      dailyLimitMinutes = None,
      remainingMinutes = None,
      blocked = if lifted then false else state.blocked,
      blockReason = if lifted then None else state.blockReason,
    )
  }

  /**
   * The daily-cap-exhausted condition the AllowedDuring carve gate (§4.1, §5) keys off — computed
   * directly from `ProfileDayState` (used / limit / extensions), independent of the collapsed
   * `blockReason`. This matters because when schedule downtime and cap exhaustion coincide,
   * `blockReason` reports `Schedule` (higher precedence) yet the budget is still exhausted, so the
   * gate must read the raw cap condition, not the reason.
   */
  def dailyCapExhausted(state: ProfileDayState): Boolean =
    state.dailyLimitMinutes.exists(lim => state.usedMinutes >= lim + state.extensionMinutes)

  /**
   * #2933 (design §7.1): every exhausted budget on a profile-day, in a stable order: each app's own
   * budget (its daily window, then its weekly), then each attached group's (daily, then weekly). A
   * budget is exhausted when, for a window with a limit set, used minutes >= the limit. Per-app and
   * group budgets take no extension (D8): those raise the profile daily total only
   * ([[dailyCapExhausted]]). `dailyLimit = None` / `weeklyLimit = None` mean "no limit configured",
   * never exhausted (#1627).
   *
   * The ONE definition of "exhausted": [[appsOverBudget]] (and so every carve and block the
   * snapshot and `decideDetailed` derive) and the `app_budget_exhausted` gauge are folds over this
   * list.
   */
  def exhaustedBudgets(state: ProfileDayState): List[ExhaustedBudget] = {
    def windows(
        kind: BudgetKind,
        label: String,
        name: String,
        daily: Option[Int],
        usedToday: Int,
        weekly: Option[Int],
        week: Option[WeekUsage],
    ): List[ExhaustedBudget] =
      Option
        .when(daily.exists(usedToday >= _))(
          ExhaustedBudget(kind, label, name, BudgetWindow.Day, None),
        )
        .toList ++
        Option
          .when(weekly.exists(lim => week.exists(_.usedMinutes >= lim)))(
            ExhaustedBudget(kind, label, name, BudgetWindow.Week, week.map(_.resetsAt)),
          )
          .toList

    state.perApp.flatMap(sd =>
      windows(
        BudgetKind.App,
        sd.label,
        sd.appName,
        sd.dailyLimitMinutes,
        sd.usedMinutes,
        sd.weeklyLimitMinutes,
        sd.week,
      ),
    ) ++
      state.perGroup.flatMap(g =>
        windows(
          BudgetKind.Group,
          g.label,
          g.name,
          g.dailyLimitMinutes,
          g.usedMinutes,
          g.weeklyLimitMinutes,
          g.week,
        ),
      )
  }

  /**
   * #2980 (design §17.7): profile attachments of a group, counted by mode, from the coverage the
   * `AppTimeLimitRepo` rows carry. Each attachment is counted once however many member rows it
   * covers; an attachment whose group has no member app with hosts produces no row, so it is not
   * counted.
   */
  def attachmentsByMode(rows: Iterable[AppTimeLimit]): Map[AppMode, Int] =
    rows
      .flatMap(r => r.coverage.map(c => (r.profileId, c.groupId, c.mode)))
      .toSet
      .groupMapReduce(_._3)(_ => 1)(_ + _)

  /**
   * #3004 (design §18.6): attachments carrying at least one rule of each mode, from the per-profile
   * [[AppRepo.groupScheduleWindowsForProfile]] maps of one build. Each map is one profile's, so an
   * attachment is a (map, group) pair; several rules (or windows) of one mode count it once.
   */
  def ruleAttachmentsByMode(
      perProfile: Iterable[Map[AppGroupId, List[(AppScheduleMode, ScheduleWindow)]]],
  ): Map[AppScheduleMode, Int] =
    perProfile.toList
      .flatMap(_.values.flatMap(_.map(_._1).distinct))
      .groupMapReduce(identity)(_ => 1)(_ + _)

  /** #2933: [[exhaustedBudgets]] of several profile-days, counted by (kind, window) wire name. */
  def exhaustedCounts(states: Iterable[ProfileDayState]): Map[(String, String), Int] =
    states.toList
      .flatMap(exhaustedBudgets)
      .groupMapReduce(b => (b.kind.wire, b.window.wire))(_ => 1)(_ + _)

  /**
   * #2933 (design §7.1): the apps blocked by ANY budget that contains them, each with the first
   * exhausted one (its own, then its group's). Shared by the snapshot ([[computeBlockRules]],
   * [[ProfileAppDispositions.enforcement]]) and the per-host /decision fallback, so the two cannot
   * diverge (#1532): `appCapExhaustedHosts`, `exemptUnderCapHosts`, `timeLimitedUnderCapHosts`, the
   * `AllowedDuring` carve and `timeLimitBlockFromState` all read this and nothing else.
   */
  def appsOverBudget(state: ProfileDayState): Map[AppId, ExhaustedBudget] = {
    val exhausted = exhaustedBudgets(state)
    val byLabel   = exhausted.groupBy(_.label).view.mapValues(_.head).toMap
    state.perApp.flatMap { sd =>
      byLabel
        .get(sd.label)
        .orElse(sd.groupId.flatMap(gid => byLabel.get(CapBudget.groupLabel(gid))))
        .map(sd.appId -> _)
    }.toMap
  }

  /**
   * #1515: the DISTINCTIVE host-set of every app in [[appsOverBudget]] (its own cap or its group's
   * is exhausted). These hosts go to `extraBlocked` together so the router drops the WHOLE app, not
   * just the one host whose traffic crossed. Per-app and group budgets take no extensions — those
   * are profile-level and apply to the daily total ([[dailyCapExhausted]]). #1899 (shared-hosts
   * S4): only DISTINCTIVE hosts are block-eligible. A shared backend is NEVER dropped on exhaustion
   * — dropping it because THIS app hit a limit would drop it for every OTHER app on the device (the
   * #1636 collateral failure).
   */
  private[policy] def appCapExhaustedHosts(state: ProfileDayState): List[Hostname] = {
    val over = appsOverBudget(state)
    state.perApp.collect {
      case sd if over.contains(sd.appId) => sd.distinctiveHosts.map(Hostname.unsafe)
    }.flatten
  }

  /**
   * #1515: the whole host-set of every exempt-from-daily app still UNDER its own per-app cap — the
   * complement of [[appCapExhaustedHosts]] for exempt apps. Carved into `extraAllowed` so it beats
   * every whole-MAC block (paused / schedule / daily-limit) at the router (#421). Shared by the
   * snapshot and the /decision fallback so the exempt carve cannot diverge (#1532, #1513).
   */
  private[policy] def exemptUnderCapHosts(
      state: ProfileDayState,
      // #3004 (the #3007 review): [[ProfileAppDispositions.blockedAppsAt]]. An app a rule or a mode
      // blocks at `now` gets no carve, or `extraAllowed` would beat its `extraBlocked` (#421).
      blockedNow: Set[AppId],
  ): List[Hostname] = {
    // #1627: an exempt app with no cap is always under, so it always carves around whole-MAC blocks
    // (Paused / Schedule / TimeLimit). #2933 (D16): "under" means under EVERY budget that contains it
    // ([[appsOverBudget]]), so a group's or a weekly limit takes the carve away; its reach (soft
    // Pause, Schedule, the daily total) is unchanged.
    val over = appsOverBudget(state)
    state.perApp.collect {
      case sd if sd.exemptFromDaily && !over.contains(sd.appId) && !blockedNow.contains(sd.appId) =>
        sd.hosts.map(Hostname.unsafe)
    }.flatten
  }

  /**
   * #1980: the full host-set (main + shared) of every TimeLimited app still UNDER its own per-app
   * cap — the allow-side complement of [[appCapExhaustedHosts]] across the same `state.perApp` (the
   * TimeLimited-only subset; see [[TimeStatusService.budgetDayStates]]). Carved into `extraAllowed`
   * so a within-budget app host beats category-blocklist membership (`bl_`) at the router (#421,
   * `feedback_extraallowed_beats_blocked`), which is the #1980 fix: a TimeLimited app contributes
   * nothing to `extraAllowed` on its own, so without this an app host that is also a blocklist
   * member (e.g. `gimkit.com` in the `games` list) is dropped during the app's allowed window.
   *
   * Unlike [[exemptUnderCapHosts]] (which carves UNCONDITIONALLY so an exempt app beats whole-MAC
   * blocks), this carve is gated by the caller on the profile NOT being whole-MAC blocked
   * (`!state.blocked` in [[computeBlockRules]]; the precedence ordering in `decide`). So it beats
   * the per-host blocklist drop but stays subordinate to paused / schedule / profile-daily-limit
   * blocks — the time budget governs *when* the host is reachable, the blocklist never *whether*
   * (the app assignment is an explicit, authoritative allow). The full host-set is used (not just
   * distinctive) because a shared backend belonging to an allowed app must stay reachable too, and
   * over-allowing a shared host is safe — `extraAllowed` beats every drop. Shared by the snapshot
   * and the /decision fallback so the two cannot diverge (#1532).
   */
  private[policy] def timeLimitedUnderCapHosts(
      state: ProfileDayState,
      // #3004 (the #3007 review): as for [[exemptUnderCapHosts]].
      blockedNow: Set[AppId],
  ): List[Hostname] = {
    // #2933: "under" is [[appsOverBudget]], so an app under its own cap but in an exhausted group, or
    // over its weekly limit, is never put on the allow list.
    val over = appsOverBudget(state)
    state.perApp.collect {
      case sd if !over.contains(sd.appId) && !blockedNow.contains(sd.appId) =>
        sd.hosts.map(Hostname.unsafe)
    }.flatten
  }

  /** True iff `w` (a #1069 named-schedule window) is active at `now`, via [[scheduleActiveAt]]. */
  def windowActiveAt(w: ScheduleWindow, now: Instant): Boolean =
    scheduleActiveAt(
      DbSchedule(
        ScheduleId(0L),
        ProfileId(0L),
        "app-window",
        w.days,
        w.startLocal,
        w.endLocal,
        w.tz,
      ),
      now,
    )

  // ── #334: timezone-aware time math ────────────────────────────────────────
  //
  // Schedules + daily-reset carry an IANA zone with the data. All evaluation
  // projects `Instant.now()` into that zone and compares wall-clock components.
  // DST is handled transparently by ZonedDateTime: the same wall-clock time
  // reliably resolves "9pm every day" regardless of standard/daylight time.

  /**
   * True iff `instant`, projected into `s.tz`, falls in the schedule's window. Same-day window:
   * `[startLocal, endLocal)` on a day in `s.days`. Cross-midnight (overnight) window when
   * `startLocal > endLocal`: `[startLocal, 24:00)` on a day in `s.days`, OR `[00:00, endLocal)` on
   * the day *after* a day in `s.days` (the tail).
   *
   * `startLocal == endLocal` is treated as a never-active empty window.
   */
  def scheduleActiveAt(s: DbSchedule, instant: Instant): Boolean = {
    if s.startLocal == s.endLocal then false
    else {
      val zdt         = instant.atZone(s.tz)
      val today       = zdt.toLocalDate
      val now         = zdt.toLocalTime
      val isOvernight = s.startLocal.isAfter(s.endLocal)
      if !isOvernight then
        s.days.contains(dowShort(today.getDayOfWeek)) &&
        !now.isBefore(s.startLocal) && now.isBefore(s.endLocal)
      else {
        val todayName = dowShort(today.getDayOfWeek)
        val prevName  = dowShort(today.minusDays(1).getDayOfWeek)
        (s.days.contains(todayName) && !now.isBefore(s.startLocal)) ||
        (s.days.contains(prevName) && now.isBefore(s.endLocal))
      }
    }
  }

  /**
   * The Instant at which the currently-active window for `s` ends. Caller must have established
   * that `scheduleActiveAt(s, now)` is true.
   */
  def scheduleEndInstantAfter(s: DbSchedule, now: Instant): Instant = {
    val zdt         = now.atZone(s.tz)
    val today       = zdt.toLocalDate
    val isOvernight = s.startLocal.isAfter(s.endLocal)
    val endDate     =
      if isOvernight && !zdt.toLocalTime.isBefore(s.startLocal) then today.plusDays(1)
      else today
    endDate.atTime(s.endLocal).atZone(s.tz).toInstant
  }

  /**
   * #1010: the "logical day" bucket for `instant` under the household's daily-reset configuration.
   * Projects into `dailyResetTz`; if the wall-clock time is before `dailyResetTime`, the bucket is
   * the previous calendar date (the prior day's reset is still in force). For the default
   * `daily_reset_time = '00:00'` this collapses to plain calendar date in the household zone.
   *
   * This is the canonical "what date does this Instant belong to" function — used both to write
   * `time_usage.date` and to read today's cap/usage on the policy snapshot path.
   */
  /**
   * #2932 (design `docs/design/weekly-limits-and-app-groups.md` §5.1): THE definition of a
   * household week. The week containing `instant` starts on the household-local date of `instant`
   * moved back to the most recent `weekStartDay` (ISO 1 = Monday ... 7 = Sunday). Its instant
   * window is `AttributionScope.rangeWindow(start, start + 6)`: seven household days, each
   * DST-correct, so a week across a DST change is 167 or 169 hours long.
   */
  def householdWeekStart(instant: Instant, settings: HouseholdSettings): LocalDate =
    weekStartOf(householdLocalDate(instant, settings), settings)

  /** #2932: the start of the household week containing household-local `date` (see above). */
  def weekStartOf(date: LocalDate, settings: HouseholdSettings): LocalDate = {
    val back = Math.floorMod(date.getDayOfWeek.getValue - settings.weekStartDay, 7)
    date.minusDays(back.toLong)
  }

  def householdLocalDate(instant: Instant, settings: HouseholdSettings): LocalDate = {
    val zdt = instant.atZone(settings.dailyResetTz)
    if (zdt.toLocalTime.isBefore(settings.dailyResetTime)) zdt.toLocalDate.minusDays(1)
    else zdt.toLocalDate
  }

  /**
   * The next Instant strictly after `now` at which the household's daily-reset wall-clock time
   * occurs in its zone. Used to populate `expiresAt` on time-limit blocks served to the router.
   */
  def nextDailyResetAfter(settings: HouseholdSettings, now: Instant): Instant = {
    val zdt       = now.atZone(settings.dailyResetTz)
    val candidate =
      zdt.toLocalDate.atTime(settings.dailyResetTime).atZone(settings.dailyResetTz).toInstant
    if candidate.isAfter(now) then candidate
    else
      zdt.toLocalDate
        .plusDays(1)
        .atTime(settings.dailyResetTime)
        .atZone(settings.dailyResetTz)
        .toInstant
  }

  private def dowShort(d: DayOfWeek): String = d match {
    case DayOfWeek.MONDAY    => "mon"
    case DayOfWeek.TUESDAY   => "tue"
    case DayOfWeek.WEDNESDAY => "wed"
    case DayOfWeek.THURSDAY  => "thu"
    case DayOfWeek.FRIDAY    => "fri"
    case DayOfWeek.SATURDAY  => "sat"
    case DayOfWeek.SUNDAY    => "sun"
  }
}
