package wifihaven.api.cache

import wifihaven.shared.*
import wifihaven.shared.types.*
import zio.*

import java.time.LocalDate
import java.time.Duration as JDuration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.LongAdder

import com.github.benmanes.caffeine.cache.{Cache, Caffeine}

/**
 * In-process cache for the rendered `/api/time/status` payloads (#802).
 *
 * The cache is keyed per (profile, range) so the SPA's hot refresh loop doesn't re-execute the
 * underlying presence rollups for every poll. TTL is short (today-mode) or long (past-mode) — past
 * data is logically immutable, today's data accepts a small staleness window in exchange for
 * cutting query load by O(N) where N is the SPA's refresh frequency.
 *
 * Trait-not-class so a future external/distributed implementation (#803-style) can swap in.
 */
trait TimeStatusCache {

  /**
   * Look up a daily ProfileTimeStatus by (profileId, date); on miss, compute via `load` and store.
   */
  def getOrLoadDaily(
      profileId: ProfileId,
      date: LocalDate,
      today: LocalDate,
  )(load: => Task[wifihaven.shared.ProfileTimeStatus]): Task[wifihaven.shared.ProfileTimeStatus]

  /**
   * Look up a weekly ProfileTimeStatusWeek by (profileId, from, to, bucketOffsetMin); on miss,
   * compute via `load`. `bucketOffsetMin` participates in the key because the per-day bucket grid
   * (#794) shifts with it — different offsets must not collide.
   */
  def getOrLoadWeekly(
      profileId: ProfileId,
      from: LocalDate,
      to: LocalDate,
      bucketOffsetMin: Int,
      today: LocalDate,
  )(
      load: => Task[wifihaven.shared.ProfileTimeStatusWeek],
  ): Task[wifihaven.shared.ProfileTimeStatusWeek]

  /** Drop everything — exposed for tests and the debug endpoint. */
  def invalidateAll: UIO[Unit]

  /**
   * Drop every cached entry for this profile across both daily and weekly sub-caches (#946). Called
   * by mutating endpoints (`POST /api/time/extend`) so the next read reflects the write within the
   * same tick rather than waiting up to `todayTtl` for the entry to expire.
   */
  def invalidateProfile(profileId: ProfileId): UIO[Unit]

  def snapshot: UIO[TimeStatusCache.StatsSnapshot]
}

object TimeStatusCache {

  final case class StatsSnapshot(
      hits: Long,
      misses: Long,
      todaySize: Long,
      pastSize: Long,
  ) {
    def total: Long     = hits + misses
    def hitRate: Double = if total == 0 then 0.0 else hits.toDouble / total.toDouble
  }

  /**
   * Two underlying Caffeine caches keep TTL config simple — each cache has a single
   * `expireAfterWrite` rather than a per-entry `Expiry`. The "today" vs "past" decision happens at
   * the call site (which has the current date in hand).
   *
   *   - todayTtl defaults to 30s: a fresh insert into `traffic_reports` becomes visible within that
   *     window, which is the contract from the issue body.
   *   - pastTtl defaults to 1h: past data is logically immutable, but a bounded TTL keeps memory
   *     predictable and lets backfills/corrections eventually appear without an explicit
   *     invalidate.
   *   - maxSize defaults to 1000 entries per sub-cache: household scale is ~7 profiles × 90 days =
   *     630 daily entries; weekly entries are ~7 × number-of-anchor-dates-the-SPA-asks-about.
   */
  def live(
      todayTtl: zio.Duration = 30.seconds,
      pastTtl: zio.Duration = 1.hour,
      maxSize: Long = 1000L,
  ): ULayer[TimeStatusCache] =
    ZLayer.fromZIO(make(todayTtl, pastTtl, maxSize))

  def make(
      todayTtl: zio.Duration = 30.seconds,
      pastTtl: zio.Duration = 1.hour,
      maxSize: Long = 1000L,
  ): UIO[TimeStatusCache] =
    ZIO.succeed(new Live(todayTtl, pastTtl, maxSize))

  /**
   * Synchronous constructor — used for tests and as a default argument so existing call sites
   * (which don't care about caching) don't have to thread the dependency through.
   */
  def makeUnsafe(
      todayTtl: zio.Duration = 30.seconds,
      pastTtl: zio.Duration = 1.hour,
      maxSize: Long = 1000L,
  ): TimeStatusCache =
    new Live(todayTtl, pastTtl, maxSize)

  private sealed trait Key
  private final case class DailyKey(profileId: ProfileId, date: LocalDate) extends Key
  private final case class WeeklyKey(
      profileId: ProfileId,
      from: LocalDate,
      to: LocalDate,
      bucketOffsetMin: Int,
  ) extends Key

  private final class Live(
      todayTtl: zio.Duration,
      pastTtl: zio.Duration,
      maxSize: Long,
  ) extends TimeStatusCache {

    private val todayCache: Cache[Key, AnyRef] =
      Caffeine
        .newBuilder()
        .maximumSize(maxSize)
        .expireAfterWrite(JDuration.ofNanos(todayTtl.toNanos))
        .build[Key, AnyRef]()

    private val pastCache: Cache[Key, AnyRef] =
      Caffeine
        .newBuilder()
        .maximumSize(maxSize)
        .expireAfterWrite(JDuration.ofNanos(pastTtl.toNanos))
        .build[Key, AnyRef]()

    private val hits   = new LongAdder
    private val misses = new LongAdder

    // #2012: per-key single-flight. Without it, concurrent missers for the SAME (profileId, date)
    // each independently run the O(N-profile) `load` and stampede the small DB pool — which timed
    // out `/api/time/status` when CD Gate 1 + Gate 3b hit a freshly-deployed, cold-cache staging
    // in parallel (reproduced: 1 cold call ~5s, 3 concurrent ~13s, 10 concurrent >30s). With it,
    // the caller that wins `putIfAbsent` runs `load`; every other concurrent caller awaits that one
    // in-flight Promise and does no DB work. The slot is always freed on completion (success,
    // failure, OR interrupt) so a failed load never wedges followers or caches a bad value —
    // followers just see the same failure and the next caller re-loads. Interrupting a caller
    // does not interrupt the load it started (#3077, see `getOrLoad`).
    private val inFlight = new ConcurrentHashMap[Key, Promise[Throwable, AnyRef]]()

    def getOrLoadDaily(
        profileId: ProfileId,
        date: LocalDate,
        today: LocalDate,
    )(load: => Task[wifihaven.shared.ProfileTimeStatus]): Task[wifihaven.shared.ProfileTimeStatus] =
      getOrLoad(DailyKey(profileId, date), isTodayMode = !date.isBefore(today), load)

    def getOrLoadWeekly(
        profileId: ProfileId,
        from: LocalDate,
        to: LocalDate,
        bucketOffsetMin: Int,
        today: LocalDate,
    )(
        load: => Task[wifihaven.shared.ProfileTimeStatusWeek],
    ): Task[wifihaven.shared.ProfileTimeStatusWeek] =
      // A weekly window includes today (and so needs the short TTL) iff `to` is today or later.
      // Anything strictly in the past is immutable.
      getOrLoad(
        WeeklyKey(profileId, from, to, bucketOffsetMin),
        isTodayMode = !to.isBefore(today),
        load,
      )

    private def getOrLoad[V <: AnyRef](
        key: Key,
        isTodayMode: Boolean,
        load: => Task[V],
    ): Task[V] = {
      val cache = if isTodayMode then todayCache else pastCache
      ZIO.succeed(Option(cache.getIfPresent(key))).flatMap {
        case Some(v) =>
          ZIO.succeed(hits.increment()).as(v.asInstanceOf[V])
        case None    =>
          // #2012 single-flight: register an in-flight Promise for this key. The caller that wins
          // `putIfAbsent` owns the load; concurrent missers await its result instead of stampeding
          // the DB pool with N redundant builds.
          //
          // #3077: the load runs on its own daemon fiber, which completes the promise and frees
          // the slot; every caller, the one that registered the slot included, only awaits the
          // promise. Interrupting a caller (its client disconnected, say) then stops only that
          // caller's wait. When the registering caller ran the load itself, its interruption
          // became the promise's result and failed every follower with it, though nothing had
          // interrupted them. Registering the slot and forking the load happen in one
          // uninterruptible step, so a slot never exists without the fiber that will free it.
          Promise.make[Throwable, AnyRef].flatMap { mine =>
            ZIO
              .uninterruptibleMask { restore =>
                ZIO.succeed(Option(inFlight.putIfAbsent(key, mine))).flatMap {
                  case Some(existing) =>
                    // Served off the in-flight load — no DB work — so it counts as a hit, keeping
                    // the periodic hit-rate stats representative of how much load the cache saved.
                    ZIO.succeed(hits.increment()).as(existing)
                  case None           =>
                    restore(loadOwned(key, cache, load)).exit
                      .flatMap(exit => ZIO.succeed(inFlight.remove(key, mine)) *> mine.done(exit))
                      .forkDaemon
                      .as(mine)
                }
              }
              .flatMap(_.await.map(_.asInstanceOf[V]))
          }
      }
    }

    // The load for a slot this caller registered. Its fiber frees the slot and publishes the
    // outcome to followers once this ends — on success, failure or interrupt — so the in-flight
    // entry can never wedge waiters or leak, whichever path (re-check hit vs. load) ran.
    private def loadOwned[V <: AnyRef](
        key: Key,
        cache: Cache[Key, AnyRef],
        load: => Task[V],
    ): Task[AnyRef] =
      // #2012 race: we missed the cache, then won `putIfAbsent` — but a *prior* winner for this
      // key may have completed in the window between our miss and our win. That winner's load does
      // `cache.put` BEFORE its fiber frees the slot, so if the slot was free for us to win, any
      // value it produced is already in the cache. Re-check before loading: on a hit we skip the
      // redundant build entirely (our fiber then publishes the cached value to any follower that
      // grabbed our promise). This closes the window where a late follower would otherwise launch
      // a second `load` (`count == 2`). A prior winner that *failed* leaves the cache empty, so we
      // correctly fall through and re-load.
      ZIO
        .succeed(Option(cache.getIfPresent(key)))
        .flatMap {
          case Some(v) => ZIO.succeed(hits.increment()).as(v)
          case None    =>
            ZIO.succeed(misses.increment()) *> load.tap(v => ZIO.succeed(cache.put(key, v)))
        }

    def invalidateAll: UIO[Unit] = ZIO.succeed {
      todayCache.invalidateAll()
      pastCache.invalidateAll()
      hits.reset()
      misses.reset()
    }

    def invalidateProfile(profileId: ProfileId): UIO[Unit] = ZIO.succeed {
      def matches(k: Key): Boolean = k match {
        case DailyKey(pid, _)        => pid == profileId
        case WeeklyKey(pid, _, _, _) => pid == profileId
      }
      val _                        = todayCache.asMap().keySet().removeIf(matches(_))
      val _                        = pastCache.asMap().keySet().removeIf(matches(_))
    }

    def snapshot: UIO[StatsSnapshot] = ZIO.succeed {
      StatsSnapshot(
        hits = hits.sum(),
        misses = misses.sum(),
        todaySize = todayCache.estimatedSize(),
        pastSize = pastCache.estimatedSize(),
      )
    }
  }
}
