package wifihaven.api.feature

import wifihaven.api.JwtConfig
import wifihaven.api.auth.*
import wifihaven.api.db.*
import wifihaven.api.policy.*
import wifihaven.api.routes.*
import wifihaven.shared.*
import wifihaven.shared.types.*
import wifihaven.shared.Clock.TestClock
import wifihaven.testinfra.*
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import zio.{Clock as _, *}
import zio.http.*
import zio.json.*
import zio.test.*

import java.time.{LocalDate, ZoneOffset}

/**
 * #3050: a router with `dailyLimitsApply = false` (e.g. a car travel router) is served a snapshot
 * with every profile's daily limit lifted, while every other router in the household keeps the
 * standard snapshot. Pause and schedule blocks still apply on it, and minutes used on it still
 * count toward the profile's daily total (decided 2026-12 — only enforcement differs).
 *
 * Runs at [[TestClock.schoolDayAfternoon]] (Mon 2025-01-06 14:00 UTC), outside the kids' bedtime.
 */
object RouterDailyLimitsSpec extends ZIOSpec[TestDatabase.AllRepos & EmbeddedPostgres & Clock] {

  override val bootstrap =
    TestDatabase.layer ++ TestLayers.withClock(TestClock.schoolDayAfternoon)

  private val jwtCfg  = JwtConfig(secret = "test-secret-at-least-32-chars!!x", expiryHours = 1)
  private val cleanDb = TestDatabase.cleanAndMigrate
  private val today   = LocalDate.of(2025, 1, 6)
  private val kidMac  = "aa:bb:cc:30:50:01"

  private def makeAuth =
    for {
      ur    <- ZIO.service[UserRepo]
      clock <- ZIO.service[Clock]
    } yield AuthServiceLive(ur, jwtCfg, clock)

  private def makePolicyService =
    for {
      pr    <- ZIO.service[ProfileRepo]
      hsr   <- ZIO.service[HouseholdSettingsRepo]
      tlr   <- ZIO.service[TimeLimitRepo]
      atlr  <- ZIO.service[AppTimeLimitRepo]
      dr    <- ZIO.service[DeviceRepo]
      blr   <- ZIO.service[BlocklistRepo]
      trr   <- ZIO.service[TrafficReportRepo]
      er    <- ZIO.service[TimeExtensionRepo]
      ar    <- ZIO.service[AppRepo]
      clock <- ZIO.service[Clock]
    } yield PolicyServiceLive(pr, hsr, tlr, atlr, dr, blr, trr, er, ar, clock): PolicyService

  /** An enrolled router with a known bearer token. */
  private def seedRouter(name: String, token: String): ZIO[RouterRepo, Throwable, RouterId] =
    ZIO.serviceWithZIO[RouterRepo] { rr =>
      for {
        id <- rr.create(name, Sha256Hex.unsafe("e" * 64))
        _  <- rr.completeEnrollment(id, PolicyService.hashToken(token))
      } yield id
    }

  /** `minutes` of presence today for the kid's device, reported by `routerId`. */
  private def seedUsage(routerId: RouterId, minutes: Int): ZIO[TrafficReportRepo, Throwable, Unit] =
    ZIO.serviceWithZIO[TrafficReportRepo] { tr =>
      val day0 = today.atStartOfDay(ZoneOffset.UTC).toInstant
      tr.insertBatch(
        (0 until minutes / 5).map { i =>
          val start = day0.plusSeconds(i * 300L)
          TrafficReportInsert(
            routerId,
            MacAddress.unsafe(kidMac),
            None,
            HostId.Fqdn(Hostname.unsafe("cnn.com")),
            today,
            start,
            start.plusSeconds(300),
            300,
            500_000L,
            500_000L,
          )
        }.toList,
      ).unit
    }

  /**
   * A kids profile with a 60-minute daily limit and one device that has used 60 minutes today, so
   * the standard snapshot blocks it with `TimeLimit`. Returns the profile id and the routers (home:
   * limits apply; car: limits off), with the usage reported by the CAR router.
   */
  private def seedKidAtCap =
    for {
      pr   <- ZIO.service[ProfileRepo]
      dr   <- ZIO.service[DeviceRepo]
      tlr  <- ZIO.service[TimeLimitRepo]
      rr   <- ZIO.service[RouterRepo]
      kid  <- TestLayers.seedKidsProfile(pr)
      _    <- TestLayers.seedDevice(dr, kidMac, "tablet", kid)
      _    <- tlr.upsert(kid, 60)
      home <- seedRouter("home-gw", "rt_home")
      car  <- seedRouter("car-gw", "rt_car")
      _    <- rr.setDailyLimitsApply(car, HouseholdId.Default, false)
      _    <- seedUsage(car, 60)
    } yield (kid, home, car)

  private def getPolicy(routes: Routes[Any, Response], token: String): Task[PolicySnapshot] =
    for {
      resp <- routes.runZIO(
        Request
          .get(URL.decode("/api/router/policy").toOption.get)
          .addHeader(Header.Authorization.Bearer(token)),
      )
      body <- resp.body.asString
      snap <- ZIO.fromEither(body.fromJson[PolicySnapshot]).mapError(new RuntimeException(_))
    } yield snap

  private def decide(routes: Routes[Any, Response], token: String): Task[RouterDecisionResponse] =
    for {
      resp <- routes.runZIO(
        Request
          .post(
            URL.decode("/api/router/decision").toOption.get,
            Body.fromString(
              RouterDecisionRequest(MacAddress.unsafe(kidMac), Hostname.unsafe("cnn.com")).toJson,
            ),
          )
          .addHeader(Header.Authorization.Bearer(token)),
      )
      body <- resp.body.asString
      out <- ZIO.fromEither(body.fromJson[RouterDecisionResponse]).mapError(new RuntimeException(_))
    } yield out

  private def patchRouter(
      routes: Routes[Any, Response],
      adminToken: String,
      id: RouterId,
      body: String,
  ): Task[Response] =
    routes.runZIO(
      Request
        .patch(URL.decode(s"/api/admin/routers/${id.value}").toOption.get, Body.fromString(body))
        .addHeader(Header.Authorization.Bearer(adminToken)),
    )

  def spec = suite("RouterDailyLimitsSpec (#3050)")(
    test("withoutDailyLimit lifts a TimeLimit block and the cap, and keeps a Paused block") {
      val atCap  = ProfileDayState(
        ProfileId(1L),
        today,
        dailyLimitMinutes = Some(60),
        usedMinutes = 70,
        extensionMinutes = 0,
        remainingMinutes = Some(0),
        blocked = true,
        blockReason = Some(MacBlockReason.TimeLimit),
        perApp = Nil,
      )
      val paused = atCap.copy(blockReason = Some(MacBlockReason.Paused))
      val lifted = PolicyService.withoutDailyLimit(atCap)
      val stays  = PolicyService.withoutDailyLimit(paused)
      assertTrue(
        !lifted.blocked,
        lifted.blockReason.isEmpty,
        lifted.dailyLimitMinutes.isEmpty,
        !PolicyService.dailyCapExhausted(lifted),
        // usage is untouched — car minutes still count toward the daily total
        lifted.usedMinutes == 70,
        stays.blocked,
        stays.blockReason.contains(MacBlockReason.Paused),
      )
    },
    test("over the daily limit: blocked on the home router, not on the car router") {
      for {
        _           <- cleanDb
        (kid, _, _) <- seedKidAtCap
        ps          <- makePolicyService
        rr          <- ZIO.service[RouterRepo]
        ber         <- ZIO.service[BlockEventRepo]
        routes = RouterRoutes.routes(
          rr,
          ps,
          RouterAuthLive(rr),
          ber,
          TestLayers.TestBlockPageSecret,
        )
        homeSnap     <- getPolicy(routes, "rt_home")
        carSnap      <- getPolicy(routes, "rt_car")
        homeDecision <- decide(routes, "rt_home")
        carDecision  <- decide(routes, "rt_car")
        homeRules = homeSnap.profiles(kid).rules
        carRules  = carSnap.profiles(kid).rules
      } yield assertTrue(
        homeRules.blocked,
        homeRules.blockReason.contains(MacBlockReason.TimeLimit),
        !carRules.blocked,
        carRules.blockReason.isEmpty,
        // the variants differ only in the daily-limit lane
        carRules.blocklistIds == homeRules.blocklistIds,
        homeSnap.etag != carSnap.etag,
        // the /decision fallback agrees with each router's snapshot
        homeDecision.decision == ConnectionDecision.Block,
        carDecision.decision == ConnectionDecision.Allow,
      )
    },
    test("a paused profile stays blocked on the car router") {
      for {
        _           <- cleanDb
        (kid, _, _) <- seedKidAtCap
        pr          <- ZIO.service[ProfileRepo]
        prof        <- pr.findById(kid).someOrFailException
        _           <- pr.update(prof.copy(paused = true))
        ps          <- makePolicyService
        rr          <- ZIO.service[RouterRepo]
        ber         <- ZIO.service[BlockEventRepo]
        routes = RouterRoutes.routes(
          rr,
          ps,
          RouterAuthLive(rr),
          ber,
          TestLayers.TestBlockPageSecret,
        )
        carSnap <- getPolicy(routes, "rt_car")
        carRules = carSnap.profiles(kid).rules
      } yield assertTrue(carRules.blocked, carRules.blockReason.contains(MacBlockReason.Paused))
    },
    test("car-router minutes still count toward the profile's daily total") {
      for {
        _           <- cleanDb
        (kid, _, _) <- seedKidAtCap
        ps          <- makePolicyService
        snaps       <- ps.snapshots(HouseholdId.Default)
      } yield assertTrue(
        // 60 minutes were reported by the CAR router, and they block the kid at home
        snaps.standard.profiles(kid).rules.blockReason.contains(MacBlockReason.TimeLimit),
      )
    },
    test("PATCH /api/admin/routers/{id} toggles the setting, and the poll follows it") {
      for {
        _              <- cleanDb
        (kid, home, _) <- seedKidAtCap
        auth           <- makeAuth
        adminLogin     <- auth.login("admin", "changeme")
        ps             <- makePolicyService
        rr             <- ZIO.service[RouterRepo]
        ber            <- ZIO.service[BlockEventRepo]
        reg            <- RouterWsRegistry.make((_, _) => ZIO.unit)
        admin = AdminRouterSettingsRoutes.routes(auth, rr, ps, reg)
        agent = RouterRoutes.routes(rr, ps, RouterAuthLive(rr), ber, TestLayers.TestBlockPageSecret)
        off <- patchRouter(admin, adminLogin.token.value, home, """{"dailyLimitsApply":false}""")
        offBody <- off.body.asString
        summary <- ZIO.fromEither(offBody.fromJson[RouterSummary]).mapError(new RuntimeException(_))
        row     <- rr.findById(home).someOrFailException
        homeSnap <- getPolicy(agent, "rt_home")
        empty    <- patchRouter(admin, adminLogin.token.value, home, "{}")
        rowAfter <- rr.findById(home).someOrFailException
        bad     <- patchRouter(admin, adminLogin.token.value, home, """{"dailyLimitsApply":"no"}""")
        missing <- patchRouter(
          admin,
          adminLogin.token.value,
          RouterId(java.util.UUID.randomUUID()),
          """{"dailyLimitsApply":false}""",
        )
        noAuth  <- admin.runZIO(
          Request.patch(
            URL.decode(s"/api/admin/routers/${home.value}").toOption.get,
            Body.fromString("""{"dailyLimitsApply":true}"""),
          ),
        )
      } yield assertTrue(
        off.status == Status.Ok,
        !summary.dailyLimitsApply,
        !row.dailyLimitsApply,
        !homeSnap.profiles(kid).rules.blocked,
        // an absent field leaves the setting unchanged
        empty.status == Status.Ok,
        !rowAfter.dailyLimitsApply,
        bad.status == Status.BadRequest,
        missing.status == Status.NotFound,
        noAuth.status == Status.Unauthorized,
      )
    },
    test("setDailyLimitsApply is scoped to the household") {
      for {
        _     <- cleanDb
        rr    <- ZIO.service[RouterRepo]
        id    <- seedRouter("gw", "rt_gw")
        other <- rr.setDailyLimitsApply(id, HouseholdId(999L), false)
        row   <- rr.findById(id).someOrFailException
      } yield assertTrue(!other, row.dailyLimitsApply)
    },
  ) @@ TestAspect.sequential
}
