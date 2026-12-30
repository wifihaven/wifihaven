package wifihaven.api.feature

import wifihaven.api.{
  BlocklistCache,
  BlocklistFetcher,
  BlocklistFormat,
  BundledBlocklist,
  BundledBlocklistContent,
  BundledBlocklists,
  IngestOutcome,
}
import wifihaven.api.db.*
import wifihaven.shared.*
import wifihaven.shared.types.*
import wifihaven.shared.Clock.TestClock
import wifihaven.testinfra.*
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import zio.{Clock as _, *}
import zio.interop.catz.*
import zio.metrics.Metric
import zio.test.*

/**
 * #958: bundled blocklist YAML loader + startup seeder + metadata repo.
 *
 * No test ever hits the network — remote-sourced YAML entries are exercised via a `StubFetcher`
 * that returns canned bytes. The real `BlocklistFetcher.Live` is covered indirectly by the parser
 * unit tests in `BlocklistFetcherSpec`.
 *
 * Cleanup of the #706 leaked test_* rows is covered by V32__cleanup_test_blocklists.sql running on
 * the embedded Postgres at TestDatabase.cleanAndMigrate.
 */
object BundledBlocklistsSpec
    extends ZIOSpec[TestDatabase.AllRepos & EmbeddedPostgres & Clock & doobie.Transactor[Task]] {

  override val bootstrap =
    TestDatabase.layer ++ TestLayers.withClock(TestClock.schoolDayAfternoon)

  private val cleanDb = TestDatabase.cleanAndMigrate

  /** Fetcher that returns canned hosts for known URLs and fails for everything else. */
  final class StubFetcher(responses: Map[String, List[Hostname]], failures: Set[String] = Set.empty)
      extends BlocklistFetcher {
    def fetch(url: String, format: BlocklistFormat): Task[List[Hostname]] =
      if (failures.contains(url))
        ZIO.fail(new RuntimeException(s"stubbed network failure for $url"))
      else
        responses.get(url) match {
          case Some(hs) => ZIO.succeed(hs)
          case None     => ZIO.fail(new RuntimeException(s"unstubbed url: $url"))
        }
  }

  private def newCache: UIO[BlocklistCache] =
    Ref.make(Map.empty[BlocklistId, BlocklistCache.Entry]).map(new BlocklistCache.Live(_))

  /**
   * Stub responses keyed by the URLs referenced by our bundled YAML files. Each upstream is given a
   * tiny canned response so seeding completes without network.
   */
  /** The ads-extended upstream, named so #2809's tests can override just that response. */
  private val adsExtendedUrl = "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts"

  private val stubbedUpstreams: Map[String, List[Hostname]] = Map(
    adsExtendedUrl                                                                            ->
      List("ads-extended-upstream.example", "tracker.example").map(Hostname.unsafe),
    "https://malware-filter.gitlab.io/malware-filter/urlhaus-filter-hosts.txt"                ->
      List("malware-upstream.example").map(Hostname.unsafe),
    "https://raw.githubusercontent.com/StevenBlack/hosts/master/alternates/social-only/hosts" ->
      List("social-extended-upstream.example").map(Hostname.unsafe),
    "https://raw.githubusercontent.com/StevenBlack/hosts/master/alternates/porn-only/hosts"   ->
      List("adult-extended-upstream.example").map(Hostname.unsafe),
  )

  private def stubFetcher: BlocklistFetcher = new StubFetcher(stubbedUpstreams)

  /** All inline lists — used by tests that only care about offline behavior. */
  private def loadInlineOnly: Task[List[BundledBlocklist]] =
    BundledBlocklists
      .loadAll()
      .map(_.filter(_.content match {
        case _: BundledBlocklistContent.Inline => true
        case _                                 => false
      }))

  /** #2823: one place that pulls an inline list's hosts, instead of a per-test `match` copy. */
  private def inlineHostsOf(
      bundled: List[BundledBlocklist],
      id: String,
  ): List[Hostname] =
    bundled
      .find(_.id == BlocklistId.unsafe(id))
      .toList
      .flatMap(_.content match {
        case BundledBlocklistContent.Inline(hs) => hs
        case _                                  => Nil
      })

  def spec = suite("BundledBlocklists")(
    test("_index.yml is in sync with the .yml files in blocklists/") {
      for {
        bundled <- BundledBlocklists.loadAll()
        manifestIds = bundled.map(_.id.value).toSet
        dirIds <- ZIO.attemptBlocking {
          val url = getClass.getResource("/blocklists")
          val dir = new java.io.File(url.toURI)
          dir
            .listFiles()
            .toList
            .filter(f => f.isFile && f.getName.endsWith(".yml") && !f.getName.startsWith("_"))
            .map(_.getName.stripSuffix(".yml"))
            .toSet
        }
      } yield assertTrue(manifestIds == dirIds)
    },
    test("every bundled blocklist parses, has name/description/source, and a content payload") {
      for {
        bundled <- BundledBlocklists.loadAll()
      } yield assertTrue(bundled.nonEmpty) &&
        assertTrue(bundled.forall(_.name.nonEmpty)) &&
        assertTrue(bundled.forall(_.description.nonEmpty)) &&
        assertTrue(bundled.forall(_.source.nonEmpty)) &&
        assertTrue(bundled.map(_.id).distinct.size == bundled.size) &&
        assertTrue(bundled.forall(_.content match {
          case BundledBlocklistContent.Inline(hs) => hs.nonEmpty
          case _: BundledBlocklistContent.Remote  => true
        }))
    },
    test("every inline host parses as a valid hostname") {
      for {
        bundled <- BundledBlocklists.loadAll()
      } yield assertTrue(
        bundled
          .collect { case b @ BundledBlocklist(_, _, _, _, BundledBlocklistContent.Inline(hs)) =>
            hs
          }
          .flatten
          .forall(h => Hostname.parse(h.value).isRight),
      )
    },
    test("every remote url is https") {
      for {
        bundled <- BundledBlocklists.loadAll()
      } yield assertTrue(
        bundled
          .collect { case BundledBlocklist(_, _, _, _, BundledBlocklistContent.Remote(u, _)) => u }
          .forall(_.startsWith("https://")),
      )
    },
    test("seeder populates blocklist_domains and blocklists metadata row (inline)") {
      for {
        _       <- cleanDb
        blRepo  <- ZIO.service[BlocklistRepo]
        cache   <- newCache
        bundled <- loadInlineOnly
        _       <- BundledBlocklists.seed(blRepo, cache, stubFetcher, bundled)
        ads     <- blRepo.loadCategory(BlocklistId.unsafe("ads"))
        meta    <- blRepo.findMeta(BlocklistId.unsafe("ads"))
      } yield assertTrue(ads.nonEmpty) &&
        // Was `doubleclick.net` until #2601 removed it from ads.yml — it fronts on
        // Google's shared GFE pool, so blocking it dropped Drive traffic too. This
        // assertion only ever existed to prove the seeder writes curated hosts, so it
        // moves to another baseline entry rather than being dropped. The removal
        // itself is pinned by the "#2601 — the eight Google shared-GFE ad apexes stay
        // out of every inline blocklist" test below.
        assertTrue(ads.contains(Hostname.unsafe("adnxs.com"))) &&
        // traffic-driven addition pinned for presence (#1923)
        assertTrue(ads.contains(Hostname.unsafe("bidmachine.io"))) &&
        // traffic-driven addition pinned for presence (#2064)
        assertTrue(ads.contains(Hostname.unsafe("coldbidder.com"))) &&
        // traffic-driven addition pinned for presence (#2122)
        assertTrue(ads.contains(Hostname.unsafe("adkernel.com"))) &&
        // traffic-driven addition pinned for presence (#2212)
        assertTrue(ads.contains(Hostname.unsafe("dotomi.com"))) &&
        // traffic-driven addition pinned for presence (#2348)
        assertTrue(ads.contains(Hostname.unsafe("geoedge.be"))) &&
        // traffic-driven addition pinned for presence (#2503)
        assertTrue(ads.contains(Hostname.unsafe("inspectlet.com"))) &&
        // traffic-driven addition pinned for presence (#2729)
        assertTrue(ads.contains(Hostname.unsafe("adnxs-simple.com"))) &&
        // traffic-driven addition pinned for presence (#2756)
        assertTrue(ads.contains(Hostname.unsafe("adpushup.com"))) &&
        // traffic-driven addition pinned for presence (#2759)
        assertTrue(ads.contains(Hostname.unsafe("adspostx.com"))) &&
        // traffic-driven addition pinned for presence (#2807)
        assertTrue(ads.contains(Hostname.unsafe("vdo.ai"))) &&
        // traffic-driven addition pinned for presence (#2836)
        assertTrue(ads.contains(Hostname.unsafe("adnami.io"))) &&
        // traffic-driven additions pinned for presence (#2952)
        assertTrue(ads.contains(Hostname.unsafe("stickyadstv.com"))) &&
        assertTrue(ads.contains(Hostname.unsafe("fout.jp"))) &&
        assertTrue(ads.contains(Hostname.unsafe("appier.net"))) &&
        // traffic-driven additions pinned for presence (#2957)
        assertTrue(ads.contains(Hostname.unsafe("buysellads.net"))) &&
        assertTrue(ads.contains(Hostname.unsafe("playablefactory.app"))) &&
        // traffic-driven addition pinned for presence (#3000)
        assertTrue(ads.contains(Hostname.unsafe("ads-pubsfusion.com"))) &&
        // traffic-driven addition pinned for presence (#3081)
        assertTrue(ads.contains(Hostname.unsafe("driftpixel.live"))) &&
        // traffic-driven addition pinned for presence (#3087)
        assertTrue(ads.contains(Hostname.unsafe("dsp-se.com"))) &&
        assertTrue(meta.isDefined) &&
        assertTrue(meta.exists(m => m.bundled && m.name == "Ads & Trackers"))
    },
    test("seeder is idempotent (running twice yields the same hosts)") {
      for {
        _         <- cleanDb
        blRepo    <- ZIO.service[BlocklistRepo]
        cache     <- newCache
        bundled   <- loadInlineOnly
        _         <- BundledBlocklists.seed(blRepo, cache, stubFetcher, bundled)
        first     <- blRepo.summaries.map(_.find(_.id == BlocklistId.unsafe("ads")))
        firstAds  <- blRepo.loadCategory(BlocklistId.unsafe("ads"))
        _         <- BundledBlocklists.seed(blRepo, cache, stubFetcher, bundled)
        second    <- blRepo.summaries.map(_.find(_.id == BlocklistId.unsafe("ads")))
        secondAds <- blRepo.loadCategory(BlocklistId.unsafe("ads"))
      } yield assertTrue(firstAds == secondAds) &&
        assertTrue(first.exists(_.hostCount == secondAds.size)) &&
        assertTrue(second.exists(_.hostCount == secondAds.size))
    },
    test("seeder REPLACES hosts — manual inserts get overwritten on re-seed") {
      for {
        _       <- cleanDb
        blRepo  <- ZIO.service[BlocklistRepo]
        cache   <- newCache
        bundled <- loadInlineOnly
        _       <- BundledBlocklists.seed(blRepo, cache, stubFetcher, bundled)
        _       <- blRepo.insertBatch(List(("manual-injected.example", "ads")))
        before  <- blRepo.loadCategory(BlocklistId.unsafe("ads"))
        _       <- BundledBlocklists.seed(blRepo, cache, stubFetcher, bundled)
        after   <- blRepo.loadCategory(BlocklistId.unsafe("ads"))
      } yield assertTrue(before.contains(Hostname.unsafe("manual-injected.example"))) &&
        assertTrue(!after.contains(Hostname.unsafe("manual-injected.example")))
    },
    test("V32 cleanup migration: no test_* categories present after a fresh migrate") {
      for {
        _      <- cleanDb
        blRepo <- ZIO.service[BlocklistRepo]
        cats   <- blRepo.listCategories
      } yield assertTrue(!cats.contains(BlocklistId.unsafe("test_ads"))) &&
        assertTrue(!cats.contains(BlocklistId.unsafe("test_social")))
    },
    test(
      "V32 cleanup migration: removes test_* even after re-insertion + scrubs profiles.blocked_categories",
    ) {
      for {
        _       <- cleanDb
        blRepo  <- ZIO.service[BlocklistRepo]
        pr      <- ZIO.service[ProfileRepo]
        _       <- blRepo.insertBatch(
          List(
            ("adserver.example.com", "test_ads"),
            ("doubleclick.net", "test_ads"),
            ("facebook.com", "test_social"),
          ),
        )
        pid     <- pr.create(
          "Kids",
          List(BlocklistId.unsafe("test_ads"), BlocklistId.unsafe("test_social")),
        )
        xa      <- ZIO.service[doobie.Transactor[Task]]
        _       <- {
          import doobie.implicits.*
          sql"DELETE FROM blocklist_domains WHERE category IN ('test_ads', 'test_social')".update.run
            .transact(xa)
        }
        _       <- {
          import doobie.implicits.*
          sql"DELETE FROM blocklists WHERE id IN ('test_ads', 'test_social')".update.run
            .transact(xa)
        }
        _       <- {
          import doobie.implicits.*
          sql"""UPDATE profiles
                SET blocked_categories = array_remove(
                      array_remove(blocked_categories, 'test_ads'),
                      'test_social'
                    )
                WHERE blocked_categories && ARRAY['test_ads', 'test_social']::TEXT[]""".update.run
            .transact(xa)
        }
        cats    <- blRepo.listCategories
        profile <- pr.findById(pid).someOrFailException
      } yield assertTrue(!cats.contains(BlocklistId.unsafe("test_ads"))) &&
        assertTrue(!cats.contains(BlocklistId.unsafe("test_social"))) &&
        assertTrue(profile.blockedCategories.isEmpty)
    },
    test("V36 canonicalization: V1's Kids seed has canonical slugs after fresh migrate") {
      // V1__init.sql seeds Kids with ['adult','gambling','social_media','proxy'];
      // V36 rewrites 'social_media' -> 'social-media' and strips 'proxy'.
      for {
        _    <- cleanDb
        pr   <- ZIO.service[ProfileRepo]
        kids <- pr
          .listAllForHousehold(HouseholdId.Default)
          .map(_.find(_.name == "Kids"))
          .someOrFailException
      } yield assertTrue(kids.blockedCategories.contains(BlocklistId.unsafe("social-media"))) &&
        assertTrue(!kids.blockedCategories.contains(BlocklistId.unsafe("social_media"))) &&
        assertTrue(!kids.blockedCategories.contains(BlocklistId.unsafe("proxy"))) &&
        assertTrue(kids.blockedCategories.contains(BlocklistId.unsafe("adult"))) &&
        assertTrue(kids.blockedCategories.contains(BlocklistId.unsafe("gambling")))
    },
    test("V36 canonicalization: idempotent — rewrites 'social_media' and strips 'proxy'") {
      // Inject a profile carrying the legacy slugs after migrate, then re-run the V36 SQL
      // and verify it canonicalizes (and a second run is a no-op).
      import doobie.implicits.*
      for {
        _   <- cleanDb
        pr  <- ZIO.service[ProfileRepo]
        xa  <- ZIO.service[doobie.Transactor[Task]]
        pid <- pr.create("Legacy", List(BlocklistId.unsafe("adult")))
        pidVal = pid.value
        _ <- sql"""UPDATE profiles
                        SET blocked_categories = ARRAY['adult','social_media','proxy']::TEXT[]
                        WHERE id = $pidVal""".update.run.transact(xa)
        runReplace = sql"""UPDATE profiles
                           SET blocked_categories = array_replace(blocked_categories, 'social_media', 'social-media')
                           WHERE 'social_media' = ANY(blocked_categories)""".update.run.transact(xa)
        runRemove  = sql"""UPDATE profiles
                           SET blocked_categories = array_remove(blocked_categories, 'proxy')
                           WHERE 'proxy' = ANY(blocked_categories)""".update.run.transact(xa)
        _      <- runReplace *> runRemove
        after1 <- pr.findById(pid).someOrFailException
        _      <- runReplace *> runRemove
        after2 <- pr.findById(pid).someOrFailException
      } yield assertTrue(after1.blockedCategories == after2.blockedCategories) &&
        assertTrue(after1.blockedCategories.contains(BlocklistId.unsafe("social-media"))) &&
        assertTrue(!after1.blockedCategories.contains(BlocklistId.unsafe("social_media"))) &&
        assertTrue(!after1.blockedCategories.contains(BlocklistId.unsafe("proxy"))) &&
        assertTrue(after1.blockedCategories.contains(BlocklistId.unsafe("adult")))
    },
    test("V36 canonicalization: leaves canonical slugs untouched") {
      import doobie.implicits.*
      for {
        _     <- cleanDb
        pr    <- ZIO.service[ProfileRepo]
        xa    <- ZIO.service[doobie.Transactor[Task]]
        pid   <- pr.create(
          "Canonical",
          List(BlocklistId.unsafe("social-media"), BlocklistId.unsafe("adult")),
        )
        _     <- sql"""UPDATE profiles
                     SET blocked_categories = array_replace(blocked_categories, 'social_media', 'social-media')
                     WHERE 'social_media' = ANY(blocked_categories)""".update.run.transact(xa)
        _     <- sql"""UPDATE profiles
                     SET blocked_categories = array_remove(blocked_categories, 'proxy')
                     WHERE 'proxy' = ANY(blocked_categories)""".update.run.transact(xa)
        after <- pr.findById(pid).someOrFailException
      } yield assertTrue(
        after.blockedCategories.toSet == Set(
          BlocklistId.unsafe("social-media"),
          BlocklistId.unsafe("adult"),
        ),
      )
    },
    test("dev test seeder seeds test_ads + test_social when invoked") {
      for {
        _      <- cleanDb
        blRepo <- ZIO.service[BlocklistRepo]
        cache  <- newCache
        _ <- BundledBlocklists.seed(blRepo, cache, stubFetcher, BundledBlocklists.devTestBlocklists)
        cats <- blRepo.listCategories
        ads  <- blRepo.loadCategory(BlocklistId.unsafe("test_ads"))
      } yield assertTrue(cats.contains(BlocklistId.unsafe("test_ads"))) &&
        assertTrue(cats.contains(BlocklistId.unsafe("test_social"))) &&
        // Was `doubleclick.net` until #2601 swapped the dev fixture's hosts — it fronts
        // on Google's shared GFE pool, so seeding it put a shared Google address into
        // `bl_test_ads` on any dev router with the seed enabled. The assertion only ever
        // proved the dev seeder writes its hosts, so it moves to the fixture's new entry
        // at equal strength.
        assertTrue(ads.contains(Hostname.unsafe("adnxs.com")))
    },
    test("summaries: returns metadata rows joined with host counts (inline only)") {
      for {
        _       <- cleanDb
        blRepo  <- ZIO.service[BlocklistRepo]
        cache   <- newCache
        bundled <- loadInlineOnly
        _       <- BundledBlocklists.seed(blRepo, cache, stubFetcher, bundled)
        rs      <- blRepo.summaries
        ads = rs.find(_.id == BlocklistId.unsafe("ads"))
      } yield assertTrue(rs.size == bundled.size) &&
        assertTrue(ads.exists(_.bundled)) &&
        assertTrue(ads.exists(_.hostCount > 0)) &&
        assertTrue(ads.exists(_.lastBuiltAt.isDefined))
    },
    test("remote: stub fetcher populates blocklist_domains and the cache") {
      for {
        _       <- cleanDb
        blRepo  <- ZIO.service[BlocklistRepo]
        cache   <- newCache
        bundled <- BundledBlocklists.loadAll()
        _       <- BundledBlocklists.seed(blRepo, cache, stubFetcher, bundled)
        hosts   <- blRepo.loadCategory(BlocklistId.unsafe("ads-extended"))
        cached  <- cache.get(BlocklistId.unsafe("ads-extended"))
      } yield assertTrue(hosts.contains(Hostname.unsafe("ads-extended-upstream.example"))) &&
        assertTrue(
          cached.exists(_.hosts.contains(Hostname.unsafe("ads-extended-upstream.example"))),
        )
    },
    // #2978: urlhaus.abuse.ch retired every public /downloads/ path (HTTP 410 Gone; downloads now
    // need an Auth-Key). The list kept "refreshing" with a WARN and serving stale rows for weeks.
    test("#2978: no bundled remote list points at the retired urlhaus /downloads/ paths") {
      for {
        bundled <- BundledBlocklists.loadAll()
        urls = bundled.collect {
          case BundledBlocklist(_, _, _, _, BundledBlocklistContent.Remote(u, _)) => u
        }
      } yield assertTrue(urls.nonEmpty) && assertTrue(!urls.exists(_.contains("urlhaus.abuse.ch")))
    },
    // #2978: a fetch that fails is a WARN and "keep existing rows", which is right for a flaky
    // upstream and invisible for a dead one. The outcome counter is what a dashboard panel reads.
    test("#2978: every remote fetch is counted by outcome (ok | error)") {
      def count(id: String, outcome: String): UIO[Double] =
        Metric
          .counter("blocklist_fetch_total")
          .tagged("blocklist_id", id)
          .tagged("outcome", outcome)
          .value
          .map(_.count)
      for {
        _       <- cleanDb
        blRepo  <- ZIO.service[BlocklistRepo]
        cache   <- newCache
        bundled <- BundledBlocklists.loadAll()
        malware    = bundled.filter(_.id == BlocklistId.unsafe("malware"))
        malwareUrl = malware.collect {
          case BundledBlocklist(_, _, _, _, BundledBlocklistContent.Remote(u, _)) => u
        }
        okBefore <- count("malware", "ok")
        errBefore <- count("malware", "error")
        _         <- BundledBlocklists.seed(blRepo, cache, stubFetcher, malware)
        okMid     <- count("malware", "ok")
        failing = new StubFetcher(stubbedUpstreams, failures = malwareUrl.toSet)
        _        <- BundledBlocklists.seed(blRepo, cache, failing, malware)
        okAfter  <- count("malware", "ok")
        errAfter <- count("malware", "error")
      } yield assertTrue(okMid - okBefore == 1.0) &&
        assertTrue(okAfter == okMid) &&
        assertTrue(errAfter - errBefore == 1.0)
    },
    test("#2978: a 4xx that will not recover counts as outcome=gone, a 5xx or 429 as error") {
      def count(outcome: String): UIO[Double]      =
        Metric
          .counter("blocklist_fetch_total")
          .tagged("blocklist_id", "malware")
          .tagged("outcome", outcome)
          .value
          .map(_.count)
      def rejecting(status: Int): BlocklistFetcher = new BlocklistFetcher {
        def fetch(url: String, format: BlocklistFormat): Task[List[Hostname]] =
          ZIO.fail(new BlocklistFetcher.UpstreamRejected(status, url))
      }
      for {
        _       <- cleanDb
        blRepo  <- ZIO.service[BlocklistRepo]
        cache   <- newCache
        bundled <- BundledBlocklists.loadAll()
        malware = bundled.filter(_.id == BlocklistId.unsafe("malware"))
        g0 <- count("gone")
        e0 <- count("error")
        _  <- BundledBlocklists.seed(blRepo, cache, rejecting(410), malware)
        _  <- BundledBlocklists.seed(blRepo, cache, rejecting(404), malware)
        g1 <- count("gone")
        e1 <- count("error")
        _  <- BundledBlocklists.seed(blRepo, cache, rejecting(503), malware)
        _  <- BundledBlocklists.seed(blRepo, cache, rejecting(429), malware)
        g2 <- count("gone")
        e2 <- count("error")
      } yield assertTrue(g1 - g0 == 2.0, e1 == e0, g2 == g1, e2 - e1 == 2.0)
    },
    test("remote fetch failure leaves existing DB rows untouched") {
      val failingFetcher = new StubFetcher(
        responses = stubbedUpstreams,
        failures = Set("https://malware-filter.gitlab.io/malware-filter/urlhaus-filter-hosts.txt"),
      )
      for {
        _       <- cleanDb
        blRepo  <- ZIO.service[BlocklistRepo]
        cache   <- newCache
        bundled <- BundledBlocklists.loadAll()
        // First seed succeeds with the working fetcher and populates the malware list.
        _       <- BundledBlocklists.seed(blRepo, cache, stubFetcher, bundled)
        before  <- blRepo.loadCategory(BlocklistId.unsafe("malware"))
        // Second seed fails the malware fetch but should leave the existing rows alone.
        _       <- BundledBlocklists.seed(blRepo, cache, failingFetcher, bundled)
        after   <- blRepo.loadCategory(BlocklistId.unsafe("malware"))
      } yield assertTrue(before.nonEmpty) && assertTrue(before == after)
    },
    test("games: bundled list is loaded and includes the major gaming platforms (#1068)") {
      for {
        bundled <- BundledBlocklists.loadAll()
        games = bundled.find(_.id == BlocklistId.unsafe("games"))
        hosts = games.toList.flatMap(_.content match {
          case BundledBlocklistContent.Inline(hs) => hs
          case _                                  => Nil
        })
      } yield assertTrue(games.isDefined) &&
        assertTrue(hosts.contains(Hostname.unsafe("roblox.com"))) &&
        assertTrue(hosts.contains(Hostname.unsafe("fortnite.com"))) &&
        assertTrue(hosts.contains(Hostname.unsafe("steampowered.com"))) &&
        assertTrue(hosts.contains(Hostname.unsafe("minecraft.net"))) &&
        assertTrue(hosts.contains(Hostname.unsafe("riotgames.com"))) &&
        assertTrue(hosts.contains(Hostname.unsafe("gimkitconnect.com"))) &&
        // traffic-driven unblocked-games addition pinned for presence (#2212)
        assertTrue(hosts.contains(Hostname.unsafe("eaglercraft.com"))) &&
        // traffic-driven addition pinned for presence (#2348)
        assertTrue(hosts.contains(Hostname.unsafe("saygames.io"))) &&
        // traffic-driven addition pinned for presence (#2756)
        assertTrue(hosts.contains(Hostname.unsafe("wordplays.com"))) &&
        // traffic-driven addition pinned for presence (#2836)
        assertTrue(hosts.contains(Hostname.unsafe("teamwoodgames.com"))) &&
        // traffic-driven addition pinned for presence (#3087)
        assertTrue(hosts.contains(Hostname.unsafe("playhive.com")))
    },
    test("gambling + social-media: traffic-driven additions are present (#2212)") {
      for {
        bundled <- BundledBlocklists.loadAll()
        gambling = bundled
          .find(_.id == BlocklistId.unsafe("gambling"))
          .toList
          .flatMap(_.content match {
            case BundledBlocklistContent.Inline(hs) => hs
            case _                                  => Nil
          })
        social   = bundled
          .find(_.id == BlocklistId.unsafe("social-media"))
          .toList
          .flatMap(_.content match {
            case BundledBlocklistContent.Inline(hs) => hs
            case _                                  => Nil
          })
      } yield assertTrue(gambling.contains(Hostname.unsafe("betrivers.com"))) &&
        assertTrue(gambling.contains(Hostname.unsafe("americascardroom.eu"))) &&
        assertTrue(social.contains(Hostname.unsafe("nextdoor.com"))) &&
        assertTrue(social.contains(Hostname.unsafe("vk.com"))) &&
        // traffic-driven addition pinned for presence (#2348)
        assertTrue(gambling.contains(Hostname.unsafe("acebet.cc"))) &&
        // traffic-driven addition pinned for presence (#2503)
        assertTrue(social.contains(Hostname.unsafe("redditmedia.com"))) &&
        // traffic-driven addition pinned for presence (#2729)
        assertTrue(social.contains(Hostname.unsafe("tiktokv.us"))) &&
        // traffic-driven addition pinned for presence (#2756)
        assertTrue(social.contains(Hostname.unsafe("truthsocial.com")))
    },
    // #2823: the CAM4 pop-under chain pass. Two hops on dedicated hosting are
    // curated in `ads`; every chain host that fronts on a shared Cloudflare or
    // CloudFront frontend is pinned ABSENT from every inline list, because an
    // address-level drop there is #2601 collateral on a non-Google pool and
    // `SharedGfeHosts` only covers Google. `cam4tracking.com` is in that set
    // despite being a real coverage gap — its only observed host is a
    // CloudFront CNAME, so blocking it would arm shared edge addresses rather
    // than its own dedicated apex. See
    // evidence/adult-classification-2823.md and #2377.
    test("#2823: CAM4-chain hops on dedicated hosting are curated in ads") {
      for {
        bundled <- BundledBlocklists.loadAll()
        ads   = inlineHostsOf(bundled, "ads")
        adult = inlineHostsOf(bundled, "adult")
      } yield
      // liveness anchors: these lists loaded and are non-empty
      assertTrue(ads.contains(Hostname.unsafe("mgid.com"))) &&
        assertTrue(adult.contains(Hostname.unsafe("cam4.com"))) &&
        // the two dedicated-hosting hops, classified `ads` not `adult`
        assertTrue(ads.contains(Hostname.unsafe("unhappyweakness.com"))) &&
        assertTrue(ads.contains(Hostname.unsafe("realizationnewestfangs.com"))) &&
        assertTrue(!adult.contains(Hostname.unsafe("unhappyweakness.com"))) &&
        assertTrue(!adult.contains(Hostname.unsafe("realizationnewestfangs.com")))
    },
    // traffic-driven addition pinned for presence (#3031)
    test("#3031: traffic-driven adult/ads additions are curated") {
      for {
        bundled <- BundledBlocklists.loadAll()
        ads   = inlineHostsOf(bundled, "ads")
        adult = inlineHostsOf(bundled, "adult")
      } yield assertTrue(adult.contains(Hostname.unsafe("myfreecams.com"))) &&
        assertTrue(ads.contains(Hostname.unsafe("gssprt.jp"))) &&
        assertTrue(ads.contains(Hostname.unsafe("bluexad.ai")))
    },
    test("#3000: CDN-fronted blocklist-pass candidates stay out of every inline list") {
      // Each read as genuine ad-tech (customads.co's cdn1./cdn2./trk.
      // subdomain shape) or a genuine games companion apex (xboxservices.com,
      // alongside the already-held-out xboxlive.com, #2957), but the host
      // that actually appears in traffic is CDN-fronted (CloudFront for
      // customads.co, Azure Front Door for xboxservices.com) on the only
      // observed host, so neither can be an IP-layer enforcement target
      // without taking unrelated tenants with it. See ads.yml's #3000
      // comment and evidence/multi-category-classification-3000.md for
      // per-host resolution detail.
      val heldOut = List(
        "customads.co",
        "xboxservices.com",
      ).map(Hostname.unsafe)
      for {
        inlineLists <- loadInlineOnly
        offenders = inlineLists.flatMap { bl =>
          val hosts = bl.content match {
            case BundledBlocklistContent.Inline(hs) => hs
            case _                                  => Nil
          }
          hosts
            .filter { x =>
              val xv = x.value.toLowerCase
              heldOut.exists { h =>
                val hv = h.value.toLowerCase
                xv == hv || xv.endsWith("." + hv)
              }
            }
            .map(x => s"${bl.id.value}:${x.value}")
        }
      } yield
      // liveness anchor: the ads list loaded, so the absence check is not vacuous
      assertTrue(inlineHostsOf(inlineLists, "ads").contains(Hostname.unsafe("mgid.com"))) &&
        assertTrue(offenders.isEmpty)
    },
    // #2816: eBay's ad-services apex and its `www.` resolve onto shared Akamai
    // edges (`andes.ebay.com.edgekey.net`, same /24 as `pages.ebay.com`), so an
    // IP-layer drop would take unrelated eBay traffic with it. Held out; pinned
    // here so a later pass does not re-add it on the "eBay's own dedicated
    // domain" reasoning that first let it in.
    test("#2816: Akamai-fronted ebayadservices.com stays out of every inline list") {
      for {
        inlineLists <- loadInlineOnly
        offenders = inlineLists.flatMap { bl =>
          val hosts = bl.content match {
            case BundledBlocklistContent.Inline(hs) => hs
            case _                                  => Nil
          }
          hosts
            .filter { x =>
              val xv = x.value.toLowerCase
              xv == "ebayadservices.com" || xv.endsWith(".ebayadservices.com")
            }
            .map(x => s"${bl.id.value}:${x.value}")
        }
      } yield
      // liveness anchor: the ads list loaded, so the absence check is not vacuous
      assertTrue(inlineHostsOf(inlineLists, "ads").contains(Hostname.unsafe("mgid.com"))) &&
        assertTrue(offenders.isEmpty)
    },
    // #3031: bttrack.com was pinned present for presence (#2911) with a
    // documented RESIDUAL RISK that cdn.bttrack.com/video.bttrack.com CNAME
    // onto shared Akamai edges. This pass observed cdn.bttrack.com in prod
    // traffic, materializing that risk, so the entry was removed. Pinned
    // absent here so a later pass does not re-add it on the "bare apex is
    // dedicated" reasoning that first let it in (the ebayadservices.com
    // precedent, #2816).
    test("#3031: Akamai-fronted bttrack.com stays out of every inline list") {
      for {
        inlineLists <- loadInlineOnly
        offenders = inlineLists.flatMap { bl =>
          val hosts = bl.content match {
            case BundledBlocklistContent.Inline(hs) => hs
            case _                                  => Nil
          }
          hosts
            .filter { x =>
              val xv = x.value.toLowerCase
              xv == "bttrack.com" || xv.endsWith(".bttrack.com")
            }
            .map(x => s"${bl.id.value}:${x.value}")
        }
      } yield
      // liveness anchor: the ads list loaded, so the absence check is not vacuous
      assertTrue(inlineHostsOf(inlineLists, "ads").contains(Hostname.unsafe("mgid.com"))) &&
        assertTrue(offenders.isEmpty)
    },
    test("#2911: Cloudflare-fronted theagenticx.ai stays out of every inline list") {
      // The bare apex was observed in prod traffic and resolves onto Cloudflare,
      // so listing it would put shared Cloudflare edges into `bl_ads`.
      for {
        inlineLists <- loadInlineOnly
        offenders = inlineLists.flatMap { bl =>
          val hosts = bl.content match {
            case BundledBlocklistContent.Inline(hs) => hs
            case _                                  => Nil
          }
          hosts
            .filter { x =>
              val xv = x.value.toLowerCase
              xv == "theagenticx.ai" || xv.endsWith(".theagenticx.ai")
            }
            .map(x => s"${bl.id.value}:${x.value}")
        }
      } yield
      // liveness anchor: the ads list loaded, so the absence check is not vacuous
      assertTrue(inlineHostsOf(inlineLists, "ads").contains(Hostname.unsafe("mgid.com"))) &&
        assertTrue(offenders.isEmpty)
    },
    test("#2918: CDN-fronted blocklist-pass candidates stay out of every inline list") {
      // Every one of these read as genuine ad-tech (or, for coderpad.io, matched
      // the keyword sweep) but the host that actually appears in traffic is
      // CDN-fronted (Cloudflare or CloudFront) on every observed host, so none can
      // be an IP-layer enforcement target without taking unrelated tenants with
      // it. See ads.yml's #2918 comment and
      // evidence/ads-classification-2918.md for per-host resolution detail.
      val heldOut = List(
        "carbonads.com",
        "servedby-buysellads.com",
        "skmads.com",
        "trackcmp.net",
        "instaread.co",
        "supersonicads.com",
        "ncaudienceexchange.com",
        "mmganalytics.com",
        "binsiad.com",
      ).map(Hostname.unsafe)
      for {
        inlineLists <- loadInlineOnly
        offenders = inlineLists.flatMap { bl =>
          val hosts = bl.content match {
            case BundledBlocklistContent.Inline(hs) => hs
            case _                                  => Nil
          }
          hosts
            .filter { x =>
              val xv = x.value.toLowerCase
              heldOut.exists { h =>
                val hv = h.value.toLowerCase
                xv == hv || xv.endsWith("." + hv)
              }
            }
            .map(x => s"${bl.id.value}:${x.value}")
        }
      } yield
      // liveness anchor: the ads list loaded, so the absence check is not vacuous
      assertTrue(inlineHostsOf(inlineLists, "ads").contains(Hostname.unsafe("mgid.com"))) &&
        assertTrue(offenders.isEmpty)
    },
    test("#2952: CDN-fronted blocklist-pass candidates stay out of every inline list") {
      // Each of these read as genuine ad-tech (or, for gd.games/suno.ai, as a
      // genuine games/ai product) but the host that actually appears in
      // traffic is CDN-fronted (Cloudflare, Akamai EdgeSuite, or CloudFront)
      // on at least one observed host, so none can be an IP-layer enforcement
      // target without taking unrelated tenants with it. See ads.yml's #2952
      // comment and evidence/multi-category-classification-2952.md for
      // per-host resolution detail.
      val heldOut = List(
        "adinplay.com",
        "loopme.me",
        "dxtech.ai",
        "gd.games",
        "suno.ai",
      ).map(Hostname.unsafe)
      for {
        inlineLists <- loadInlineOnly
        offenders = inlineLists.flatMap { bl =>
          val hosts = bl.content match {
            case BundledBlocklistContent.Inline(hs) => hs
            case _                                  => Nil
          }
          hosts
            .filter { x =>
              val xv = x.value.toLowerCase
              heldOut.exists { h =>
                val hv = h.value.toLowerCase
                xv == hv || xv.endsWith("." + hv)
              }
            }
            .map(x => s"${bl.id.value}:${x.value}")
        }
      } yield
      // liveness anchor: the ads list loaded, so the absence check is not vacuous
      assertTrue(inlineHostsOf(inlineLists, "ads").contains(Hostname.unsafe("mgid.com"))) &&
        assertTrue(offenders.isEmpty)
    },
    test("#2957: CDN-fronted blocklist-pass candidates stay out of every inline list") {
      // Each of these read as genuine ad-tech, or (for gamepix.com/
      // xboxlive.com) a genuine games product, but the host that actually
      // appears in traffic is CDN-fronted (Cloudflare, Akamai EdgeSuite, or
      // CloudFront) on at least one observed host, so none can be an
      // IP-layer enforcement target without taking unrelated tenants with
      // it. See ads.yml's #2957 comment and
      // evidence/multi-category-classification-2957.md for per-host
      // resolution detail.
      // #3017 added grok-sandbox.com to this list rather than a new test:
      // it was investigated and disqualified (Cloudflare-fronted) across
      // two prior passes (#2918, #3000 — see evidence/ads-classification-2918.md
      // and evidence/multi-category-classification-3000.md) but never
      // pinned here until now.
      // #3087 added five more, same pattern: quantummetric.com/dotmetrics.net
      // (observed host CDN-fronted), terafab.ai (bare apex is the observed
      // host, Cloudflare), arkhitek.ai (observed host CNAMEs through
      // DigitalOcean Spaces onto Cloudflare), and ac-players.com (observed
      // www. sibling on Azure Front Door). petametrics.com was also held
      // out that pass — unlike the others, no host could be confirmed
      // dedicated (its bare apex is on AWS's shared S3 pool, its cdn.
      // sibling on Cloudflare, and the 3 observed hits per recent-apexes
      // can't be attributed to any specific host). See ads.yml's #3087
      // comment and evidence/multi-category-classification-3087.md.
      val heldOut = List(
        "gamepix.com",
        "xboxlive.com",
        "mgln.ai",
        "panxo.ai",
        "megaplay.buzz",
        "ygametime.com",
        "brand-display.com",
        "playablefactory.com",
        "grok-sandbox.com",
        "quantummetric.com",
        "dotmetrics.net",
        "terafab.ai",
        "arkhitek.ai",
        "ac-players.com",
        "petametrics.com",
      ).map(Hostname.unsafe)
      for {
        inlineLists <- loadInlineOnly
        offenders = inlineLists.flatMap { bl =>
          val hosts = bl.content match {
            case BundledBlocklistContent.Inline(hs) => hs
            case _                                  => Nil
          }
          hosts
            .filter { x =>
              val xv = x.value.toLowerCase
              heldOut.exists { h =>
                val hv = h.value.toLowerCase
                xv == hv || xv.endsWith("." + hv)
              }
            }
            .map(x => s"${bl.id.value}:${x.value}")
        }
      } yield
      // liveness anchor: the ads list loaded, so the absence check is not vacuous
      assertTrue(inlineHostsOf(inlineLists, "ads").contains(Hostname.unsafe("mgid.com"))) &&
        assertTrue(offenders.isEmpty)
    },
    test("#2823: held-out CAM4-chain hosts stay out of every inline list") {
      // Each of these was observed in the measured chain and investigated, and each
      // is held out. Fourteen are held out because they resolve onto a shared
      // Cloudflare or CloudFront frontend, so they can never be an IP-layer
      // enforcement target (#2601 on a non-Google pool, which `SharedGfeHosts`
      // does not cover — it is Google-only). `clickpathworks.com` is the one
      // exception: it is on a dedicated Webair address, and is held out for a
      // different reason — a single self-derived signal — pinned here so a later
      // pass re-adds it only with real corroboration.
      //
      // Covers `devTestBlocklists` as well as the shipped YAML, for the same reason
      // the #2601 test below (`:620`) does: `test_ads` is a real inline list that reaches
      // `blocklistIds` -> `bl_test_ads` whenever WIFIHAVEN_SEED_TEST_BLOCKLISTS is
      // set, so it would reproduce the same collateral on a dev router, and
      // `loadAll()` only sees the YAML resources — hence the explicit `++`.
      val heldOut = List(
        // CDN-fronted (14) — unblockable at the IP layer
        "cam4tracking.com",
        "itefullofeedshen.com",
        "moonlighthathel.org",
        "ghabovethec.info",
        "herefwukou.org",
        "buying.expert",
        "toplakehorizon.com",
        "astoopolitet.org",
        "show-sb.com",
        "holdbitter.com",
        "storageimagedisplay.com",
        "waifuoverlord.com",
        "sowve.com",
        "nresystems.com",
        // dedicated hosting, held out for insufficient corroboration (1)
        "clickpathworks.com",
      ).map(Hostname.unsafe)
      for {
        inlineLists <- loadInlineOnly
        offenders = (inlineLists ++ BundledBlocklists.devTestBlocklists).flatMap { bl =>
          val hosts = bl.content match {
            case BundledBlocklistContent.Inline(hs) => hs
            case _                                  => Nil
          }
          // SUFFIX match, not equality — mirrors `SharedGfeHosts.isBanned`
          // (`shared/src/types/SharedGfeHosts.scala:110-113`), the matcher shape the
          // #2601 sibling test below (`:620`) uses. Exact-apex equality would miss
          // `track.cam4tracking.com`, and that is the ONLY host ever observed for
          // that apex — so the subdomain is the likelier form a future pass would
          // reach for, and its CloudFront edges are the identical harm. Host-scoped
          // entries are already normal in these catalogs (`ai.yml` carries
          // `gemini.google.com`; `games.yml` carries `store.steampowered.com`), so
          // this is a realistic evasion. Case-folded: `Hostname.unsafe` does not
          // normalize.
          hosts
            .filter { x =>
              val xv = x.value.toLowerCase
              heldOut.exists { h =>
                val hv = h.value.toLowerCase
                xv == hv || xv.endsWith("." + hv)
              }
            }
            .map(x => s"${bl.id.value}:${x.value}")
        }
      } yield
      // Liveness anchors FIRST: without these the absence check below passes for
      // free if the catalogs fail to load (#2823). The four `contains` assertions
      // are the falsifiable ones — they fail if `loadAll()` returns nothing or
      // drops a list. The trailing `forall(hs.nonEmpty)` cannot actually fail
      // today (the loader rejects an empty `hosts:` outright,
      // `BundledBlocklists.scala:157`); it is kept as a cheap guard in case that
      // validation is ever relaxed.
      assertTrue(inlineLists.map(_.id).contains(BlocklistId.unsafe("adult"))) &&
        assertTrue(inlineLists.map(_.id).contains(BlocklistId.unsafe("ads"))) &&
        assertTrue(inlineHostsOf(inlineLists, "adult").contains(Hostname.unsafe("cam4.com"))) &&
        assertTrue(inlineHostsOf(inlineLists, "ads").contains(Hostname.unsafe("mgid.com"))) &&
        assertTrue(
          inlineLists.forall(bl =>
            bl.content match {
              case BundledBlocklistContent.Inline(hs) => hs.nonEmpty
              case _                                  => true
            },
          ),
        ) &&
        assertTrue(offenders.isEmpty)
    },
    test("ai: bundled list is loaded and includes the major AI services (#1890)") {
      for {
        bundled <- BundledBlocklists.loadAll()
        ai    = bundled.find(_.id == BlocklistId.unsafe("ai"))
        hosts = ai.toList.flatMap(_.content match {
          case BundledBlocklistContent.Inline(hs) => hs
          case _                                  => Nil
        })
      } yield assertTrue(ai.isDefined) &&
        assertTrue(ai.exists(_.name == "AI Tools")) &&
        assertTrue(hosts.contains(Hostname.unsafe("chatgpt.com"))) &&
        assertTrue(hosts.contains(Hostname.unsafe("openai.com"))) &&
        assertTrue(hosts.contains(Hostname.unsafe("claude.ai"))) &&
        assertTrue(hosts.contains(Hostname.unsafe("gemini.google.com"))) &&
        assertTrue(hosts.contains(Hostname.unsafe("copilot.microsoft.com"))) &&
        assertTrue(hosts.contains(Hostname.unsafe("perplexity.ai"))) &&
        assertTrue(hosts.contains(Hostname.unsafe("character.ai"))) &&
        assertTrue(hosts.contains(Hostname.unsafe("midjourney.com"))) &&
        // traffic-driven addition pinned for presence (#2348)
        assertTrue(hosts.contains(Hostname.unsafe("gemini.google"))) &&
        // traffic-driven addition pinned for presence (#2836)
        assertTrue(hosts.contains(Hostname.unsafe("hellohaven.ai"))) &&
        // traffic-driven addition pinned for presence (#3017)
        assertTrue(hosts.contains(Hostname.unsafe("wisprflow.ai"))) &&
        // #2768 preemptive hardening, one pin per group so a bad merge that drops
        // the block is caught. These are NOT traffic-driven — see the ai.yml
        // rationale block and evidence/ai-classification-2768.md.
        assertTrue(hosts.contains(Hostname.unsafe("duck.ai"))) &&
        assertTrue(hosts.contains(Hostname.unsafe("quillbot.com"))) &&
        assertTrue(hosts.contains(Hostname.unsafe("crushon.ai"))) &&
        assertTrue(hosts.contains(Hostname.unsafe("perchance.org"))) &&
        // #2768 hold-outs, three different reasons, all deliberate — a future
        // pass re-adding any of them should have to change this line on purpose.
        // speechify.com is a dyslexia/IEP ACCOMMODATION, grammarly.com is
        // school-mandated, and flux.ai is PCB-design CAD rather than the Flux
        // image model.
        assertTrue(!hosts.contains(Hostname.unsafe("speechify.com"))) &&
        assertTrue(!hosts.contains(Hostname.unsafe("grammarly.com"))) &&
        assertTrue(!hosts.contains(Hostname.unsafe("flux.ai"))) &&
        // #2768 review: these two front on Google's shared GFE pool, so putting
        // them in `bl_ai` can drop Drive/Docs for a kid MAC (the #2601 class).
        // Google's own AI surfaces are tracked in #2605, not added by a catalog
        // pass. `SharedGfeHosts` guards the ad/shared-frontend apexes mechanically
        // (#2601's eight, #2369's seven, #2809's `googleapis.com` class entry —
        // 16, not the 15 this comment said before); these are pinned here instead
        // because they are AI hosts, not ad hosts. The pin is therefore
        // CATEGORY-SCOPED on purpose: adding either host to a different inline
        // blocklist or an app template's host-set reproduces the same IP-plane
        // collateral with nothing to catch it. #2809 DID widen `SharedGfeHosts`,
        // and that widening does reach `AppTemplatesSpec` — it cost nothing,
        // because no catalog carries a `googleapis.com` host. Widening it to
        // Google's AI surfaces is still #2605's call, not a catalog pass's.
        assertTrue(!hosts.contains(Hostname.unsafe("notebooklm.google.com"))) &&
        assertTrue(!hosts.contains(Hostname.unsafe("labs.google"))) &&
        // #2768 review: dropped on re-check — no apex A/AAAA, and parked on
        // 0.0.0.0 respectively. A dead apex can be re-registered onto shared
        // hosting and silently become an IP-enforcement target.
        assertTrue(!hosts.contains(Hostname.unsafe("play.ht"))) &&
        assertTrue(!hosts.contains(Hostname.unsafe("figgs.ai"))) &&
        // Never list the bare shared vendor apex (#1890 host-scoping note).
        assertTrue(!hosts.contains(Hostname.unsafe("google.com"))) &&
        assertTrue(!hosts.contains(Hostname.unsafe("microsoft.com")))
    },
    test("#2601 — the eight Google shared-GFE ad apexes stay out of every inline blocklist") {
      // Enforcement matches on DESTINATION IP. These apexes are served from the same
      // Google GFE anycast frontends as ordinary Google properties, so putting any of
      // them in a bundled list drops whatever else GFE happens to hand that address to
      // — on prod that took out Google Drive downloads. Host set + suffix matching are
      // single-sourced in `SharedGfeHosts`; see the rationale there.
      //
      // Covers `devTestBlocklists` as well as the shipped YAML: `test_ads` is a real
      // inline list that reaches `blocklistIds` -> `bl_test_ads` whenever
      // WIFIHAVEN_SEED_TEST_BLOCKLISTS is set, so it reproduces the same collateral on
      // a dev router. loadAll() only sees the YAML resources, hence the explicit ++.
      //
      // Scoped to these eight on purpose: other Google hosts front on the same pool
      // (`play.google.com`, `ai.google.dev`) but are load-bearing for catalogs that
      // accept that trade deliberately. This test enforces what it names.
      for {
        // `inline` is a Scala 3 soft keyword, so this binding cannot be named that.
        inlineLists <- loadInlineOnly
        offenders = (inlineLists ++ BundledBlocklists.devTestBlocklists).flatMap { bl =>
          val hosts = bl.content match {
            case BundledBlocklistContent.Inline(hs) => hs
            case _                                  => Nil
          }
          hosts.filter(SharedGfeHosts.isBanned).map(h => s"${bl.id.value}:${h.value}")
        }
      } yield assertTrue(offenders.isEmpty)
    },
    test("#2809: fetched-list members on the shared-GFE pool are excepted at ingest") {
      // `ads-extended` is FETCHED from StevenBlack/hosts (~76K entries), so we do not control
      // its contents and upstream can reintroduce anything at any time. Enforcement matches on
      // DESTINATION IP, so a member that fronts on Google's shared GFE anycast pool puts that
      // pool's addresses into `bl_ads_extended` and drops everything else GFE serves from them.
      //
      // Prod evidence 2026-09-23 (#2809): `firebaselogging.googleapis.com`,
      // `firebaselogging-pa.googleapis.com`, `clientmetrics-pa.googleapis.com` and
      // `ogads-pa.googleapis.com` are all in today's upstream file AND all four were live in the
      // prod router's dnsmasq nftset directives for `bl_ads_extended`. All four resolve to the
      // SAME eight addresses — 172.217.112.4 … 172.217.119.4 — as
      // `oauthaccountmanager.googleapis.com` and `securetoken.googleapis.com`, which is how
      // Google sign-in broke. The same upstream file also carries 170 members of the already-
      // confirmed #2601/#2369 ban set, including the literal `static.doubleclick.net` /
      // `pagead2.googlesyndication.com` / `www.googletagmanager.com` that took out Drive.
      //
      // The fix is an INGEST exception, not an allow-carve: the host never enters `bl_<id>`.
      // Carving it into `@global_allow` instead would put the shared pool on the allow side and
      // re-open #2369 — pinned separately in PolicySnapshotAppsSpec.
      //
      // LIVENESS ANCHOR: `adnxs-ingest-probe.test` must SURVIVE the filter. Without it a rig
      // that seeded nothing at all would satisfy every "is absent" assertion for free.
      val upstream = List(
        "firebaselogging.googleapis.com",
        "clientmetrics-pa.googleapis.com",
        "ogads-pa.googleapis.com",
        "static.doubleclick.net",
        "pagead2.googlesyndication.com",
        "beacons.gvt2.com",
        "adnxs-ingest-probe.test",
      ).map(Hostname.unsafe)
      for {
        _       <- cleanDb
        blRepo  <- ZIO.service[BlocklistRepo]
        cache   <- newCache
        bundled <- BundledBlocklists.loadAll()
        fetcher = new StubFetcher(stubbedUpstreams + (adsExtendedUrl -> upstream))
        _     <- BundledBlocklists.seed(blRepo, cache, fetcher, bundled)
        hosts <- blRepo.loadCategory(BlocklistId.unsafe("ads-extended"))
      } yield assertTrue(hosts.contains(Hostname.unsafe("adnxs-ingest-probe.test"))) &&
        assertTrue(!hosts.contains(Hostname.unsafe("firebaselogging.googleapis.com"))) &&
        assertTrue(!hosts.contains(Hostname.unsafe("clientmetrics-pa.googleapis.com"))) &&
        assertTrue(!hosts.contains(Hostname.unsafe("ogads-pa.googleapis.com"))) &&
        assertTrue(!hosts.contains(Hostname.unsafe("static.doubleclick.net"))) &&
        assertTrue(!hosts.contains(Hostname.unsafe("pagead2.googlesyndication.com"))) &&
        assertTrue(!hosts.contains(Hostname.unsafe("beacons.gvt2.com")))
    },
    test("#2809: the ingest exception covers every fetched list, not just ads-extended") {
      // Upstream is one project publishing four files; a shared-frontend host can appear in any
      // of them. The exception is therefore applied at the single fetched-ingest point rather
      // than per-list. LIVENESS ANCHOR: the benign host in each list must survive.
      val banned     = Hostname.unsafe("www.googletagmanager.com")
      val withBanned = stubbedUpstreams.map { case (url, hs) =>
        url -> (banned :: hs)
      }
      for {
        _       <- cleanDb
        blRepo  <- ZIO.service[BlocklistRepo]
        cache   <- newCache
        bundled <- BundledBlocklists.loadAll()
        _       <- BundledBlocklists.seed(blRepo, cache, new StubFetcher(withBanned), bundled)
        fetchedIds = List("ads-extended", "adult-extended", "social-extended", "malware")
          .map(BlocklistId.unsafe)
        rows <- ZIO.foreach(fetchedIds)(id => blRepo.loadCategory(id).map(id -> _))
      } yield assertTrue(rows.forall { case (_, hs) => hs.nonEmpty }) &&
        assertTrue(rows.forall { case (_, hs) => !hs.contains(banned) })
    },
    test("#2809: an INLINE list is not silently filtered — authoring stays test-guarded") {
      // Repo-authored catalogs are guarded at authoring time by the `SharedGfeHosts` test above,
      // which FAILS the build. Silently filtering them at ingest too would let an authoring
      // mistake ship green. So the ingest exception is scoped to fetched content only, and the
      // inline guard stays the load-bearing one. This pins that scoping decision.
      val inline = BundledBlocklist(
        BlocklistId.unsafe("test_ads"),
        "Test Ads",
        "fixture",
        "test",
        BundledBlocklistContent.Inline(
          List("static.doubleclick.net", "adnxs-inline-probe.test").map(Hostname.unsafe),
        ),
      )
      for {
        _      <- cleanDb
        blRepo <- ZIO.service[BlocklistRepo]
        cache  <- newCache
        _      <- BundledBlocklists.seed(blRepo, cache, stubFetcher, List(inline))
        hosts  <- blRepo.loadCategory(BlocklistId.unsafe("test_ads"))
      } yield assertTrue(hosts.contains(Hostname.unsafe("adnxs-inline-probe.test"))) &&
        assertTrue(hosts.contains(Hostname.unsafe("static.doubleclick.net")))
    },
    test("#2809: a FAILED fetch still sweeps banned rows an older build seeded") {
      // The seed path normally repairs the table by rewriting it from a filtered fetch. On an
      // upstream failure we keep the existing rows — right for stale CONTENT, wrong for stale
      // POISON. A prod install whose first post-deploy fetch fails would otherwise keep the
      // shared-GFE rows an earlier, unfiltered build seeded, and Google sign-in would stay
      // broken until GitHub answered. So the failure path sweeps them.
      //
      // The pre-state is written with `insertBatch` directly, which is exactly what an
      // unfiltered build left behind.
      //
      // LIVENESS ANCHOR: `adnxs-stale-probe.test` must SURVIVE the sweep. A purge that simply
      // emptied the category would satisfy the absence assertions for free — and would be a
      // worse bug than the one being fixed, since it silently disables the category.
      val failing = new StubFetcher(stubbedUpstreams, failures = Set(adsExtendedUrl))
      for {
        _       <- cleanDb
        blRepo  <- ZIO.service[BlocklistRepo]
        cache   <- newCache
        bundled <- BundledBlocklists.loadAll()
        _       <- blRepo.insertBatch(
          List(
            ("static.doubleclick.net", "ads-extended"),
            ("firebaselogging.googleapis.com", "ads-extended"),
            ("adnxs-stale-probe.test", "ads-extended"),
          ),
        )
        before  <- blRepo.loadCategory(BlocklistId.unsafe("ads-extended"))
        _       <- BundledBlocklists.seed(blRepo, cache, failing, bundled)
        after   <- blRepo.loadCategory(BlocklistId.unsafe("ads-extended"))
      } yield
      // the pre-state really was poisoned — otherwise the sweep has nothing to prove
      assertTrue(before.contains(Hostname.unsafe("static.doubleclick.net"))) &&
        assertTrue(before.contains(Hostname.unsafe("firebaselogging.googleapis.com"))) &&
        assertTrue(!after.contains(Hostname.unsafe("static.doubleclick.net"))) &&
        assertTrue(!after.contains(Hostname.unsafe("firebaselogging.googleapis.com"))) &&
        // liveness anchor: the sweep removed the hazard, not the category
        assertTrue(after.contains(Hostname.unsafe("adnxs-stale-probe.test")))
    },
    test("#2809: a FAILED refresh() sweeps too — both ingest doors, not just startup") {
      // Review found the sweep on `seed` alone. `refresh` is the door an ADMIN reaches for when
      // sign-in is broken, so it is the one that must not silently skip the repair — with
      // upstream down they would otherwise get no sweep and no log, and have to wait for a
      // process restart. Both doors now share `applyResolved`, so they cannot diverge again;
      // this pins that from the outside.
      //
      // LIVENESS ANCHOR: `adnxs-refresh-stale.test` must SURVIVE, and `refresh` must still
      // report None (nothing was ingested) rather than a fabricated count.
      val failing = new StubFetcher(stubbedUpstreams, failures = Set(adsExtendedUrl))
      for {
        _       <- cleanDb
        blRepo  <- ZIO.service[BlocklistRepo]
        cache   <- newCache
        bundled <- BundledBlocklists.loadAll()
        adsExt = bundled.find(_.id == BlocklistId.unsafe("ads-extended")).get
        _          <- blRepo.insertBatch(
          List(
            ("firebaselogging.googleapis.com", "ads-extended"),
            ("adnxs-refresh-stale.test", "ads-extended"),
          ),
        )
        before     <- blRepo.loadCategory(BlocklistId.unsafe("ads-extended"))
        metaBefore <- blRepo.findMeta(BlocklistId.unsafe("ads-extended"))
        n          <- BundledBlocklists.refresh(blRepo, cache, failing, adsExt)
        after      <- blRepo.loadCategory(BlocklistId.unsafe("ads-extended"))
        meta       <- blRepo.findMeta(BlocklistId.unsafe("ads-extended"))
      } yield assertTrue(before.contains(Hostname.unsafe("firebaselogging.googleapis.com"))) &&
        assertTrue(!after.contains(Hostname.unsafe("firebaselogging.googleapis.com"))) &&
        assertTrue(after.contains(Hostname.unsafe("adnxs-refresh-stale.test"))) &&
        // …and it says SO. `Unchanged` would tell the admin "rows unchanged" on the very run
        // that repaired them, which is the answer this endpoint must not give.
        assertTrue(n == IngestOutcome.SweptOnly(1)) &&
        // …and the sweep stamps `last_built_at`, so the SPA's host count and its "last built"
        // date do not disagree about when the category changed. No meta row existed before —
        // the rows were inserted raw, the way an older unfiltered build would have left them —
        // so a sweep that skipped `upsertMeta` leaves this None and the test red.
        assertTrue(metaBefore.isEmpty) &&
        assertTrue(meta.exists(_.lastBuiltAt.isDefined)) &&
        // restating the YAML metadata, not clobbering it with placeholders (`upsertMeta`
        // overwrites every column it is given)
        assertTrue(meta.exists(_.name == "Ads, Trackers, and Malware (StevenBlack)")) &&
        assertTrue(meta.exists(_.source.exists(_.contains("StevenBlack"))))
    },
    test("#2809: a FAILED fetch on an already-clean list leaves its rows exactly alone") {
      // The sweep must be a no-op when there is nothing to sweep — it must not become a
      // second way for a network failure to empty a blocklist, which is the failure mode the
      // keep-existing-rows behaviour exists to prevent in the first place.
      val failing = new StubFetcher(stubbedUpstreams, failures = Set(adsExtendedUrl))
      for {
        _       <- cleanDb
        blRepo  <- ZIO.service[BlocklistRepo]
        cache   <- newCache
        bundled <- BundledBlocklists.loadAll()
        _       <- blRepo.insertBatch(
          List(("adnxs-clean-probe.test", "ads-extended"), ("criteo-probe.test", "ads-extended")),
        )
        before  <- blRepo.loadCategory(BlocklistId.unsafe("ads-extended"))
        _       <- BundledBlocklists.seed(blRepo, cache, failing, bundled)
        after   <- blRepo.loadCategory(BlocklistId.unsafe("ads-extended"))
      } yield assertTrue(before.nonEmpty) && assertTrue(after == before)
    },
    test("#2809: refresh() applies the same ingest exception as seed()") {
      // `POST /api/blocklists/ads-extended/refresh` is a second ingest door. A filter applied
      // only on the startup path would be undone by the next admin refresh.
      val upstream = List("firebaselogging.googleapis.com", "adnxs-refresh-probe.test")
        .map(Hostname.unsafe)
      for {
        _       <- cleanDb
        blRepo  <- ZIO.service[BlocklistRepo]
        cache   <- newCache
        bundled <- BundledBlocklists.loadAll()
        adsExt  = bundled.find(_.id == BlocklistId.unsafe("ads-extended")).get
        fetcher = new StubFetcher(stubbedUpstreams + (adsExtendedUrl -> upstream))
        n     <- BundledBlocklists.refresh(blRepo, cache, fetcher, adsExt)
        hosts <- blRepo.loadCategory(BlocklistId.unsafe("ads-extended"))
      } yield assertTrue(hosts.contains(Hostname.unsafe("adnxs-refresh-probe.test"))) &&
        assertTrue(!hosts.contains(Hostname.unsafe("firebaselogging.googleapis.com"))) &&
        // the returned count is the count actually SEEDED, not the count fetched — an operator
        // reading the refresh response must not be told a number the DB does not hold.
        assertTrue(n == IngestOutcome.Ingested(1))
    },
    test("refresh(): re-fetches a single bundled list and returns new host count") {
      for {
        _       <- cleanDb
        blRepo  <- ZIO.service[BlocklistRepo]
        cache   <- newCache
        bundled <- BundledBlocklists.loadAll()
        _       <- BundledBlocklists.seed(blRepo, cache, stubFetcher, bundled)
        adsExt = bundled.find(_.id == BlocklistId.unsafe("ads-extended")).get
        n <- BundledBlocklists.refresh(blRepo, cache, stubFetcher, adsExt)
      } yield assertTrue(n == IngestOutcome.Ingested(2))
    },
  ) @@ TestAspect.sequential
}
