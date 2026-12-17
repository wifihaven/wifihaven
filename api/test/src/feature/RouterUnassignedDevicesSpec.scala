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
import doobie.implicits.*
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import zio.{Clock as _, *}
import zio.interop.catz.*
import zio.http.*
import zio.json.*
import zio.test.*

import java.time.ZoneOffset

/**
 * #3064: a newly enrolled router lets devices with no profile online until every device seen on it
 * has one. Under a household `block` unmanaged-device policy, the snapshot served to a router with
 * `allowUnassignedDevices` omits the `Unmanaged` block; every other router keeps it. A shared
 * device nobody has checked in (`CheckedOut`) stays blocked everywhere. The allowance turns itself
 * off once a device assignment change leaves no unassigned device last seen on that router.
 */
object RouterUnassignedDevicesSpec
    extends ZIOSpec[TestDatabase.AllRepos & EmbeddedPostgres & Clock & doobie.Transactor[Task]] {

  override val bootstrap =
    TestDatabase.layer ++ TestLayers.withClock(TestClock.schoolDayAfternoon)

  private val jwtCfg   = JwtConfig(secret = "test-secret-at-least-32-chars!!x", expiryHours = 1)
  private val cleanDb  = TestDatabase.cleanAndMigrate
  private val laptop   = MacAddress.unsafe("aa:bb:cc:30:64:01")
  private val tv       = MacAddress.unsafe("aa:bb:cc:30:64:02")
  private val homeOnly = MacAddress.unsafe("aa:bb:cc:30:64:03")
  private val sharedTv = MacAddress.unsafe("aa:bb:cc:30:64:04")
  private val now      = TestClock.schoolDayAfternoon.toInstant(ZoneOffset.UTC)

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

  private def blockUnmanaged: ZIO[HouseholdSettingsRepo, Throwable, Unit] =
    ZIO.serviceWithZIO[HouseholdSettingsRepo] { hsr =>
      hsr.getForHousehold(HouseholdId.Default).flatMap { s =>
        hsr.update(
          HouseholdId.Default,
          s.copy(unmanagedMacPolicy = UnmanagedMacPolicy(policy = "block", blockPage = true)),
        )
      }
    }

  /** An enrolled router with a known bearer token. */
  private def seedRouter(
      name: String,
      token: String,
      allowUnassigned: Boolean,
  ): ZIO[RouterRepo, Throwable, RouterId] =
    ZIO.serviceWithZIO[RouterRepo] { rr =>
      for {
        id <- rr.create(
          name,
          Sha256Hex.unsafe("e" * 64),
          HouseholdId.Default,
          allowUnassignedDevices = allowUnassigned,
        )
        _  <- rr.completeEnrollment(id, PolicyService.hashToken(token))
      } yield id
    }

  /**
   * Household policy `block`; a home router (standard) and a new ski router (allowing unassigned
   * devices). The laptop and the TV were discovered by the ski router, `homeOnly` by the home
   * router, and `sharedTv` is a shared device nobody holds, seen on the ski router.
   */
  private def seedHouse =
    for {
      _    <- blockUnmanaged
      dr   <- ZIO.service[DeviceRepo]
      home <- seedRouter("home-gw", "rt_home", allowUnassigned = false)
      ski  <- seedRouter("ski-gw", "rt_ski", allowUnassigned = true)
      _    <- dr.upsertUnknown(laptop, "laptop", None, now, HouseholdId.Default, Some(ski))
      _    <- dr.upsertUnknown(tv, "tv", None, now, HouseholdId.Default, Some(ski))
      _    <- dr.upsertUnknown(homeOnly, "phone", None, now, HouseholdId.Default, Some(home))
      sid  <- dr.upsertUnknown(sharedTv, "shared-tv", None, now, HouseholdId.Default, Some(ski))
      _    <- dr.patch(HouseholdId.Default, sid, "shared-tv", Some(true), None, None)
    } yield (home, ski)

  private def agentRoutes =
    for {
      ps  <- makePolicyService
      rr  <- ZIO.service[RouterRepo]
      ber <- ZIO.service[BlockEventRepo]
    } yield RouterRoutes.routes(rr, ps, RouterAuthLive(rr), ber, TestLayers.TestBlockPageSecret)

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

  private def decide(
      routes: Routes[Any, Response],
      token: String,
      mac: MacAddress,
  ): Task[RouterDecisionResponse] =
    for {
      resp <- routes.runZIO(
        Request
          .post(
            URL.decode("/api/router/decision").toOption.get,
            Body.fromString(RouterDecisionRequest(mac, Hostname.unsafe("cnn.com")).toJson),
          )
          .addHeader(Header.Authorization.Bearer(token)),
      )
      body <- resp.body.asString
      out  <- ZIO
        .fromEither(body.fromJson[RouterDecisionResponse])
        .mapError(new RuntimeException(_))
    } yield out

  private def reasonOf(snap: PolicySnapshot, mac: MacAddress): Option[MacBlockReason] =
    snap.devices.get(mac).flatMap(_.rules).flatMap(_.blockReason)

  private def allowance(id: RouterId): ZIO[RouterRepo, Throwable, Boolean] =
    ZIO.serviceWithZIO[RouterRepo](_.findById(id).someOrFailException.map(_.allowUnassignedDevices))

  private def assign(mac: MacAddress, pid: ProfileId): ZIO[DeviceRepo, Throwable, Unit] =
    ZIO.serviceWithZIO[DeviceRepo] { dr =>
      dr.findByMacInHousehold(mac, HouseholdId.Default)
        .someOrFailException
        .flatMap(d => dr.patch(HouseholdId.Default, d.id, d.name, None, Some(Some(pid)), None))
        .unit
    }

  private def settle =
    for {
      rr  <- ZIO.service[RouterRepo]
      ps  <- makePolicyService
      reg <- RouterWsRegistry.make((_, _) => ZIO.unit)
      _   <- UnassignedDevicesAllowance.settle(rr, ps, reg)(HouseholdId.Default)
    } yield ()

  def spec = suite("RouterUnassignedDevicesSpec (#3064)")(
    test("an unassigned device is allowed on the new router and blocked on the home router") {
      for {
        _        <- cleanDb
        _        <- seedHouse
        routes   <- agentRoutes
        homeSnap <- getPolicy(routes, "rt_home")
        skiSnap  <- getPolicy(routes, "rt_ski")
        homeDec  <- decide(routes, "rt_home", laptop)
        skiDec   <- decide(routes, "rt_ski", laptop)
      } yield assertTrue(
        reasonOf(homeSnap, laptop).contains(MacBlockReason.Unmanaged),
        skiSnap.devices.get(laptop).exists(_.rules.isEmpty),
        // a shared device nobody holds stays blocked on the new router too
        reasonOf(skiSnap, sharedTv).contains(MacBlockReason.CheckedOut),
        // the variants differ only in the device lane
        skiSnap.profiles == homeSnap.profiles,
        homeSnap.etag != skiSnap.etag,
        // the /decision fallback agrees with each router's snapshot
        homeDec.decision == ConnectionDecision.Block,
        skiDec.decision == ConnectionDecision.Allow,
      )
    },
    test("the block page on the new router does not call an unassigned device blocked") {
      for {
        _           <- cleanDb
        (home, ski) <- seedHouse
        ps          <- makePolicyService
        blr         <- ZIO.service[BlocklistRepo]
        rr          <- ZIO.service[RouterRepo]
        routes = BlockedRoutes.routes(
          ps,
          blr,
          BlockPageHouseholdLive(TestLayers.TestBlockPageSecret, rr),
          RateLimiter.allowAll,
          RateLimiter.allowAll,
        )
        page   = (rid: RouterId) => {
          val bpt = BlockPageToken.mint(TestLayers.TestBlockPageSecret, rid)
          val url = URL
            .decode(s"/api/blocked?mac=${laptop.value}&host=cnn.com&bpt=$bpt")
            .toOption
            .get
          routes
            .runZIO(Request.get(url))
            .flatMap(_.body.asString)
            .flatMap(b =>
              ZIO.fromEither(b.fromJson[BlockedInfoResponse]).mapError(new RuntimeException(_)),
            )
        }
        homePage <- page(home)
        skiPage <- page(ski)
      } yield assertTrue(homePage.blocked, !skiPage.blocked)
    },
    test("a device sighting records which router saw it") {
      for {
        _           <- cleanDb
        (home, ski) <- seedHouse
        dr          <- ZIO.service[DeviceRepo]
        xa          <- ZIO.service[doobie.Transactor[Task]]
        lastRouter = (mac: MacAddress) =>
          sql"SELECT last_router_id::text FROM devices WHERE mac=${mac.value}"
            .query[Option[String]]
            .unique
            .transact(xa)
        before <- lastRouter(laptop)
        _      <- dr.touchLastSeenBatch(List((laptop, None)), now, HouseholdId.Default, Some(home))
        moved  <- lastRouter(laptop)
        // a sighting with no router leaves it as it was
        _      <- dr.touchLastSeen(laptop, None, now, HouseholdId.Default)
        kept   <- lastRouter(laptop)
      } yield assertTrue(
        before.contains(ski.value.toString),
        moved.contains(home.value.toString),
        kept.contains(home.value.toString),
      )
    },
    test("the allowance turns off once every device seen on that router has a profile") {
      for {
        _           <- cleanDb
        (home, ski) <- seedHouse
        pr          <- ZIO.service[ProfileRepo]
        kid         <- TestLayers.seedKidsProfile(pr)
        _           <- assign(laptop, kid)
        _           <- settle
        stillOn     <- allowance(ski)
        _           <- assign(tv, kid)
        _           <- settle
        off         <- allowance(ski)
        routes      <- agentRoutes
        _           <- ZIO.serviceWithZIO[DeviceRepo](
          _.upsertUnknown(
            MacAddress.unsafe("aa:bb:cc:30:64:09"),
            "new",
            None,
            now,
            HouseholdId.Default,
            Some(ski),
          ),
        )
        skiSnap     <- getPolicy(routes, "rt_ski")
      } yield assertTrue(
        // the TV is still unassigned
        stillOn,
        // the shared TV counts as configured, the home router's phone is not the ski router's
        !off,
        // a device that turns up afterwards is blocked
        reasonOf(skiSnap, MacAddress.unsafe("aa:bb:cc:30:64:09")).contains(MacBlockReason.Unmanaged),
      )
    },
    test("a router with no devices seen on it keeps its allowance") {
      for {
        _   <- cleanDb
        _   <- blockUnmanaged
        ski <- seedRouter("ski-gw", "rt_ski", allowUnassigned = true)
        _   <- settle
        on  <- allowance(ski)
      } yield assertTrue(on)
    },
    test("the settle check is scoped to the household") {
      for {
        _        <- cleanDb
        (_, ski) <- seedHouse
        pr       <- ZIO.service[ProfileRepo]
        kid      <- TestLayers.seedKidsProfile(pr)
        _        <- assign(laptop, kid)
        _        <- assign(tv, kid)
        rr       <- ZIO.service[RouterRepo]
        otherHh  <- rr.closeSettledUnassignedAllowances(HouseholdId(999L))
        on       <- allowance(ski)
        ownHh    <- rr.closeSettledUnassignedAllowances(HouseholdId.Default)
      } yield assertTrue(otherHh.isEmpty, on, ownHh == List(ski))
    },
    test("POST /api/admin/routers creates a router that allows unassigned devices") {
      for {
        _          <- cleanDb
        auth       <- makeAuth
        adminLogin <- auth.login("admin", "changeme")
        rr         <- ZIO.service[RouterRepo]
        ur         <- ZIO.service[UserRepo]
        en         <- ZIO.service[EntitlementsRepo]
        routes = AdminRouterRoutes.routes(auth, rr, ur, en)
        resp    <- routes.runZIO(
          Request
            .post(
              URL.decode("/api/admin/routers").toOption.get,
              Body.fromString("""{"name":"ski-gw"}"""),
            )
            .addHeader(Header.Authorization.Bearer(adminLogin.token.value)),
        )
        body    <- resp.body.asString
        created <- ZIO
          .fromEither(body.fromJson[CreateRouterResponse])
          .mapError(new RuntimeException(_))
        row     <- rr.findById(created.routerId).someOrFailException
      } yield assertTrue(resp.status == Status.Ok, row.allowUnassignedDevices)
    },
    test("PATCH /api/admin/routers/{id} toggles the allowance, and the poll follows it") {
      for {
        _          <- cleanDb
        (home, _)  <- seedHouse
        auth       <- makeAuth
        adminLogin <- auth.login("admin", "changeme")
        ps         <- makePolicyService
        rr         <- ZIO.service[RouterRepo]
        reg        <- RouterWsRegistry.make((_, _) => ZIO.unit)
        admin = AdminRouterSettingsRoutes.routes(auth, rr, ps, reg)
        on       <- admin.runZIO(
          Request
            .patch(
              URL.decode(s"/api/admin/routers/${home.value}").toOption.get,
              Body.fromString("""{"allowUnassignedDevices":true}"""),
            )
            .addHeader(Header.Authorization.Bearer(adminLogin.token.value)),
        )
        onBody   <- on.body.asString
        summary  <- ZIO
          .fromEither(onBody.fromJson[RouterSummary])
          .mapError(new RuntimeException(_))
        routes   <- agentRoutes
        homeSnap <- getPolicy(routes, "rt_home")
        row      <- rr.findById(home).someOrFailException
      } yield assertTrue(
        on.status == Status.Ok,
        summary.allowUnassignedDevices,
        // the other setting is untouched
        summary.dailyLimitsApply,
        row.allowUnassignedDevices,
        homeSnap.devices.get(homeOnly).exists(_.rules.isEmpty),
      )
    },
    test("setAllowUnassignedDevices is scoped to the household") {
      for {
        _     <- cleanDb
        rr    <- ZIO.service[RouterRepo]
        id    <- seedRouter("gw", "rt_gw", allowUnassigned = false)
        other <- rr.setAllowUnassignedDevices(id, HouseholdId(999L), true)
        on    <- allowance(id)
      } yield assertTrue(!other, !on)
    },
    test("effectiveDeviceRules lifts only the Unmanaged block") {
      val settings  = HouseholdSettings(
        java.time.LocalTime.of(4, 0),
        java.time.ZoneOffset.UTC,
        HeartbeatFilter.Off,
        unmanagedMacPolicy = UnmanagedMacPolicy(policy = "block", blockPage = true),
      )
      val device    = Device(DeviceId(1L), laptop, "laptop", None, None, None, None)
      val sharedDev = device.copy(shared = true)
      assertTrue(
        PolicyService
          .effectiveDeviceRules(device, settings, allowUnassigned = false)
          .flatMap(_.blockReason)
          .contains(MacBlockReason.Unmanaged),
        PolicyService.effectiveDeviceRules(device, settings, allowUnassigned = true).isEmpty,
        PolicyService
          .effectiveDeviceRules(sharedDev, settings, allowUnassigned = true)
          .flatMap(_.blockReason)
          .contains(MacBlockReason.CheckedOut),
      )
    },
  ) @@ TestAspect.sequential
}
