package wifihaven.api.feature

import wifihaven.api.db.*
import wifihaven.api.policy.*
import wifihaven.shared.*
import wifihaven.shared.Clock.TestClock
import wifihaven.shared.types.*
import wifihaven.testinfra.*
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import zio.{Clock as _, *}
import zio.test.*

import java.util.concurrent.atomic.AtomicInteger

/**
 * #3070: the blocklist catalog is global and changes only when `blocklist_domains` is written, so a
 * snapshot build must not re-read every domain of every category just to recompute each list's
 * `version`. It must still ship a fresh version after any write, and the version must match the one
 * `renderBlocklist` serves, or a router would never re-fetch a changed list.
 */
object PolicySnapshotBlocklistCatalogSpec
    extends ZIOSpec[TestDatabase.AllRepos & EmbeddedPostgres & Clock] {

  override val bootstrap =
    TestDatabase.layer ++ TestLayers.withClock(TestClock.schoolDayAfternoon)

  private val cleanDb = TestDatabase.cleanAndMigrate

  private val ads = BlocklistId.unsafe("ads")

  /**
   * Delegates every call to the real repo (embedded Postgres, nothing stubbed) and counts the reads
   * that load the catalog. `onLoad` runs after a real `loadCategory` returns, so a test can hold a
   * build at the point where it has read the old rows. `contentGeneration` is the real repo's, so a
   * write made straight through `underlying` is seen exactly as in production.
   */
  final class CountingBlocklistRepo(
      underlying: BlocklistRepo,
      onLoad: BlocklistId => UIO[Unit] = _ => ZIO.unit,
  ) extends BlocklistRepo {
    private val reads     = new AtomicInteger(0)
    def catalogReads: Int = reads.get

    def insertBatch(domains: List[(String, String)])         = underlying.insertBatch(domains)
    def clearCategory(cat: BlocklistId)                      = underlying.clearCategory(cat)
    def listCategories                                       =
      ZIO.succeed(reads.incrementAndGet()) *> underlying.listCategories
    def countByCategory                                      = underlying.countByCategory
    def loadCategory(cat: BlocklistId)                       =
      ZIO.succeed(reads.incrementAndGet()) *> underlying.loadCategory(cat).zipLeft(onLoad(cat))
    def deleteHosts(cat: BlocklistId, hosts: List[Hostname]) = underlying.deleteHosts(cat, hosts)
    def loadAll                                              = underlying.loadAll
    def contentGeneration                                    = underlying.contentGeneration
    def categoriesForDomains(domains: List[String]) = underlying.categoriesForDomains(domains)
    def upsertMeta(
        id: BlocklistId,
        name: String,
        description: Option[String],
        bundled: Boolean,
        source: Option[String],
        lastBuiltAt: java.time.Instant,
    ) = underlying.upsertMeta(id, name, description, bundled, source, lastBuiltAt)
    def summaries                                   = underlying.summaries
    def findMeta(id: BlocklistId)                   = underlying.findMeta(id)
  }

  private def makePs(blr: BlocklistRepo) =
    for {
      pr     <- ZIO.service[ProfileRepo]
      hsr    <- ZIO.service[HouseholdSettingsRepo]
      tlr    <- ZIO.service[TimeLimitRepo]
      atlr   <- ZIO.service[AppTimeLimitRepo]
      dr     <- ZIO.service[DeviceRepo]
      trRepo <- ZIO.service[TrafficReportRepo]
      er     <- ZIO.service[TimeExtensionRepo]
      ar     <- ZIO.service[AppRepo]
      clock  <- ZIO.service[Clock]
    } yield PolicyServiceLive(pr, hsr, tlr, atlr, dr, blr, trRepo, er, ar, clock): PolicyService

  // Two lists, and the Kids profile references `ads` so it ships in the snapshot. V1's default
  // profile categories are cleared first so only `ads` is referenced.
  private def seed: ZIO[ProfileRepo & BlocklistRepo, Throwable, BlocklistRepo] =
    for {
      pr  <- ZIO.service[ProfileRepo]
      blr <- ZIO.service[BlocklistRepo]
      all <- pr.listAllIncludingGlobalForHousehold(HouseholdId.Default)
      _   <- ZIO.foreachDiscard(all)(p => pr.setBlockedCategories(p.id, List.empty))
      _   <- blr.insertBatch(List(("doubleclick.net", "ads"), ("badthings.example", "malware")))
      kid <- pr.listAllForHousehold(HouseholdId.Default).map(_.find(_.name == "Kids").get.id)
      _   <- pr.setBlockedCategories(kid, List(ads))
    } yield blr

  private def shippedVersion(svc: PolicyService): Task[Option[String]] =
    svc.snapshot.map(_.blocklists.get(ads).map(_.version.value))

  // The version line `renderBlocklist` writes at the top of the served list.
  private def servedVersion(svc: PolicyService): Task[Option[String]] =
    svc
      .renderBlocklist(ads)
      .map(
        _.flatMap((_, body) => body.linesIterator.nextOption().map(_.stripPrefix("# version: "))),
      )

  def spec = suite("PolicySnapshot — blocklist catalog versions (#3070)")(
    test("a rebuild with no blocklist write does not read the catalog again") {
      for {
        _   <- cleanDb
        blr <- seed
        spy = CountingBlocklistRepo(blr)
        svc        <- makePs(spy)
        first      <- shippedVersion(svc)
        afterFirst <- ZIO.succeed(spy.catalogReads)
        second     <- shippedVersion(svc)
        afterBoth  <- ZIO.succeed(spy.catalogReads)
      } yield assertTrue(first.isDefined, second == first, afterFirst > 0, afterBoth == afterFirst)
    },
    test("every write through the repo moves the shipped version, and it matches the served list") {
      for {
        _          <- cleanDb
        blr        <- seed
        svc        <- makePs(blr)
        before     <- shippedVersion(svc)
        _          <- blr.insertBatch(List(("adservice.example", "ads")))
        added      <- shippedVersion(svc)
        servedAdd  <- servedVersion(svc)
        _          <- blr.deleteHosts(ads, List(Hostname.unsafe("adservice.example")))
        removed    <- shippedVersion(svc)
        servedBack <- servedVersion(svc)
        _          <- blr.clearCategory(ads)
        cleared    <- shippedVersion(svc)
      } yield assertTrue(
        before.isDefined,
        added.isDefined,
        added != before,
        added == servedAdd,
        removed == before,
        removed == servedBack,
        // An emptied category is no longer in the catalog, so it stops shipping.
        cleared.isEmpty,
      )
    },
    test("a write that lands while a build is reading the catalog is in the next build") {
      for {
        _       <- cleanDb
        blr     <- seed
        loaded  <- Promise.make[Nothing, Unit]
        release <- Promise.make[Nothing, Unit]
        held    <- Ref.make(false)
        // Hold the FIRST read of `ads` after it has read the old rows, until the write commits.
        spy = CountingBlocklistRepo(
          blr,
          onLoad = cat =>
            ZIO
              .whenZIO(if cat == ads then held.getAndSet(true).map(!_) else ZIO.succeed(false))(
                loaded.succeed(()) *> release.await,
              )
              .unit,
        )
        svc    <- makePs(spy)
        build  <- shippedVersion(svc).fork
        _      <- loaded.await
        _      <- blr.insertBatch(List(("adservice.example", "ads")))
        _      <- release.succeed(())
        stale  <- build.join
        next   <- shippedVersion(svc)
        served <- servedVersion(svc)
      } yield assertTrue(stale.isDefined, next != stale, next == served)
    },
  ) @@ TestAspect.sequential @@ TestAspect.timeout(120.seconds)
}
