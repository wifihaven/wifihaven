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
import zio.json.ast.Json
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

  /**
   * `PATCH /api/devices/{mac}` as the admin, through `DeviceRoutes` wired as production wires it:
   * `assignmentChanged` is `UnassignedDevicesAllowance.settle`.
   */
  private def patchDevice(mac: MacAddress, body: String) =
    for {
      auth  <- makeAuth
      login <- auth.login("admin", "changeme")
      dr    <- ZIO.service[DeviceRepo]
      upr   <- ZIO.service[UserProfileRepo]
      pr    <- ZIO.service[ProfileRepo]
      rr    <- ZIO.service[RouterRepo]
      ps    <- makePolicyService
      reg   <- RouterWsRegistry.make((_, _) => ZIO.unit)
      routes = DeviceRoutes.routes(
        auth,
        dr,
        upr,
        pr,
        ps.invalidate,
        UnassignedDevicesAllowance.settle(rr, dr, ps, reg),
      )
      resp <- routes.runZIO(
        Request
          .patch(URL.decode(s"/api/devices/${mac.value}").toOption.get, Body.fromString(body))
          .addHeader(Header.Authorization.Bearer(login.token.value)),
      )
      _    <- ZIO.when(resp.status != Status.Ok)(
        ZIO.fail(new RuntimeException(s"PATCH device ${resp.status}")),
      )
    } yield ()

  private def assign(mac: MacAddress, pid: ProfileId) =
    patchDevice(mac, s"""{"profileId":${pid.value}}""")

  /**
   * #3067: a write that ends a connected router's allowance must answer without waiting for that
   * router's push. The push builds a snapshot, and on a loaded API a build can take longer than the
   * client will wait (staging: many builds over 10s during Gate 3b, a saturated 8-connection pool);
   * when the client gives up, zio-http interrupts the handler, so the push is lost as well.
   *
   * Production wiring throughout: a real server, the ski router connected over the real ws
   * endpoint, the computed-snapshot cache on with the registry as its publisher, `DeviceRoutes`
   * given `policy.invalidate` and `UnassignedDevicesAllowance.settle` over that same registry, and
   * `AdminRouterSettingsRoutes` over it too, as `HttpRoutes` wires them. Only the build's duration
   * is staged: once the router has its first policy, every build waits on `release` (through
   * `billingStatusOf`, the build's first read) until the write has answered or `deadline` passed.
   *
   * `write` gets `send`, an admin token, and the policy service (to mark the cache stale). `send`
   * makes a real HTTP request to that server, so each write runs on its own request fiber, which
   * ends when it answers: work the handler forks without detaching from it is interrupted then, as
   * in production. Returns whether the write answered (and with what) within `deadline`, the policy
   * frames the ski router held before the write, and its frames once one shows `homeOnly` blocked
   * as `Unmanaged` (the closed variant) or 10s after the build was released.
   */
  private def writeWhileSkiConnected(
      write: (Request => Task[Response], String, PolicyService) => Task[Response],
      deadline: Duration,
  ) =
    (for {
      auth    <- makeAuth
      login   <- auth.login("admin", "changeme")
      dr      <- ZIO.service[DeviceRepo]
      upr     <- ZIO.service[UserProfileRepo]
      pr      <- ZIO.service[ProfileRepo]
      rr      <- ZIO.service[RouterRepo]
      tRepo   <- ZIO.service[TrafficReportRepo]
      tu      <- ZIO.service[TimeUsageRepo]
      cRepo   <- ZIO.service[ConnectionEventRepo]
      aRepo   <- ZIO.service[AlertRepo]
      hsr     <- ZIO.service[HouseholdSettingsRepo]
      tlr     <- ZIO.service[TimeLimitRepo]
      atlr    <- ZIO.service[AppTimeLimitRepo]
      blr     <- ZIO.service[BlocklistRepo]
      er      <- ZIO.service[TimeExtensionRepo]
      ar      <- ZIO.service[AppRepo]
      clock   <- ZIO.service[Clock]
      held    <- Ref.make(false)
      release <- Promise.make[Nothing, Unit]
      ps = PolicyServiceLive(
        pr,
        hsr,
        tlr,
        atlr,
        dr,
        blr,
        tRepo,
        er,
        ar,
        clock,
        cacheEnabled = true,
        billingStatusOf = _ => ZIO.whenZIO(held.get)(release.await).as(Some("active")),
      )
      reg     <- RouterWsRegistry.make(rr.touchEtag)
      _       <- ps.setPublisher(new PolicySnapshotPublisher {
        def publish(scoped: HouseholdScoped[PolicySnapshots]): UIO[Unit] = reg.publishPolicy(scoped)
        def targetHouseholds: UIO[Set[HouseholdId]]                      = reg.targetHouseholds
      })
      metrics <- wifihaven.api.metrics.RouterMetricsService.make(rr)
      ingest = new RouterIngestService(rr, tRepo, tu, dr, cRepo, aRepo, hsr)
      ws     = RouterWsRoutes.routes(RouterAuthLive(rr), reg, ingest, metrics, rr, ps)
      writes = DeviceRoutes.routes(
        auth,
        dr,
        upr,
        pr,
        ps.invalidate,
        UnassignedDevicesAllowance.settle(rr, dr, ps, reg),
      ) ++ AdminRouterSettingsRoutes.routes(auth, rr, ps, reg)
      port   <- Server.install(ws ++ writes)
      client <- ZIO.service[Client]
      frames <- Ref.make(Chunk.empty[String])
      first  <- Promise.make[Nothing, Unit]
      closed <- Promise.make[Nothing, Unit]
      router = Handler.webSocket { channel =>
        channel.receiveAll {
          case ChannelEvent.Read(WebSocketFrame.Text(t)) if t.contains("\"op\":\"policy\"") =>
            frames.update(_ :+ t) *> first.succeed(()) *>
              ZIO.when(blocksHomeOnly(t))(closed.succeed(())).unit
          case _                                                                            =>
            ZIO.unit
        }
      }
      out <- ZIO.scoped {
        for {
          _      <- router
            .connect(
              s"ws://localhost:$port/api/router/ws",
              Headers(Header.Authorization.Bearer("rt_ski")),
            )
            .forkScoped
          _      <- first.await.timeoutFail(new RuntimeException("ski router never connected"))(
            30.seconds,
          )
          // One reconcile pass, as the ticker has long since made on a running server: it records
          // what the household was last published as, so a later reconcile whose snapshot did not
          // move publishes nothing. Without it the first reconcile always publishes.
          _      <- ps.reevaluate
          before <- frames.get
          _      <- held.set(true)
          send = (r: Request) =>
            ZIO.scoped(
              client.request(
                r.copy(url = URL.decode(s"http://localhost:$port${r.url.encode}").toOption.get),
              ),
            )
          answered <- write(send, login.token.value, ps).timeout(deadline)
          _        <- held.set(false) *> release.succeed(())
          after    <- closed.await.timeout(10.seconds) *> frames.get
        } yield (answered, before, after)
      }
    } yield out).provideSome[Clock & TestDatabase.AllRepos](
      Server.defaultWithPort(0),
      Client.default,
    )

  /** The snapshot a `{op:"policy", payload}` frame carries. */
  private def payloadOf(frame: String): Option[PolicySnapshot] =
    frame
      .fromJson[Json.Obj]
      .toOption
      .flatMap(_.get("payload"))
      .flatMap(_.as[PolicySnapshot].toOption)

  /** The home router's unassigned phone is blocked in this frame: its router's allowance is off. */
  private def blocksHomeOnly(frame: String): Boolean =
    payloadOf(frame).exists(reasonOf(_, homeOnly).contains(MacBlockReason.Unmanaged))

  /** Assign directly in the repo, bypassing the route and its settle hook. */
  private def assignQuietly(mac: MacAddress, pid: ProfileId) =
    ZIO.serviceWithZIO[DeviceRepo] { dr =>
      dr.findByMacInHousehold(mac, HouseholdId.Default)
        .someOrFailException
        .flatMap(d => dr.patch(HouseholdId.Default, d.id, d.name, None, Some(Some(pid)), None))
        .unit
    }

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
        stillOn     <- allowance(ski)
        _           <- assign(tv, kid)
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
    test("#3067: PUT /api/devices answers without waiting for the router's push") {
      for {
        _        <- cleanDb
        (_, ski) <- seedHouse
        pr       <- ZIO.service[ProfileRepo]
        kid      <- TestLayers.seedKidsProfile(pr)
        // the TV is already assigned, so assigning the laptop ends the ski router's allowance
        _        <- assignQuietly(tv, kid)
        result   <- writeWhileSkiConnected(
          (send, token, ps) =>
            send(
              Request
                .put(
                  URL.decode("/api/devices").toOption.get,
                  Body.fromString(
                    s"""{"mac":"${laptop.value}","name":"laptop","profileId":${kid.value}}""",
                  ),
                )
                .addHeader(Header.Authorization.Bearer(token)),
            ),
          deadline = 20.seconds,
        )
        (answered, before, after) = result
        on <- allowance(ski)
      } yield assertTrue(
        answered.exists(_.status == Status.Ok),
        // the allowance is off when the write answers
        !on,
        before.lastOption.exists(f => !blocksHomeOnly(f)),
        // and the router is still pushed its new variant
        after.lastOption.exists(blocksHomeOnly),
      )
    } @@ TestAspect.withLiveClock @@ TestAspect.timeout(90.seconds),
    test("#3067: PATCH /api/devices/{mac} answers without waiting for the router's push") {
      for {
        _        <- cleanDb
        (_, ski) <- seedHouse
        pr       <- ZIO.service[ProfileRepo]
        kid      <- TestLayers.seedKidsProfile(pr)
        _        <- assignQuietly(tv, kid)
        result   <- writeWhileSkiConnected(
          (send, token, ps) =>
            send(
              Request
                .patch(
                  URL.decode(s"/api/devices/${laptop.value}").toOption.get,
                  Body.fromString(s"""{"profileId":${kid.value}}"""),
                )
                .addHeader(Header.Authorization.Bearer(token)),
            ),
          deadline = 20.seconds,
        )
        (answered, before, after) = result
        on <- allowance(ski)
      } yield assertTrue(
        answered.exists(_.status == Status.Ok),
        !on,
        before.lastOption.exists(f => !blocksHomeOnly(f)),
        after.lastOption.exists(blocksHomeOnly),
      )
    } @@ TestAspect.withLiveClock @@ TestAspect.timeout(90.seconds),
    test("#3067: PATCH /api/admin/routers/{id} answers without waiting for the router's push") {
      for {
        _        <- cleanDb
        (_, ski) <- seedHouse
        result   <- writeWhileSkiConnected(
          (send, token, ps) =>
            // Any policy edit just before the toggle leaves the cached snapshot stale, so the
            // toggle's push has to build one. Mark it stale without changing any data: the
            // snapshot's ETag does not move, so nothing but the toggle's own push can send the
            // router its closed variant, and a lost push fails this test.
            ps.invalidate(HouseholdId.Default) *>
              send(
                Request
                  .patch(
                    URL.decode(s"/api/admin/routers/${ski.value}").toOption.get,
                    Body.fromString("""{"allowUnassignedDevices":false}"""),
                  )
                  .addHeader(Header.Authorization.Bearer(token)),
              ),
          deadline = 20.seconds,
        )
        (answered, before, after) = result
        on <- allowance(ski)
      } yield assertTrue(
        answered.exists(_.status == Status.Ok),
        !on,
        before.lastOption.exists(f => !blocksHomeOnly(f)),
        after.lastOption.exists(blocksHomeOnly),
      )
    } @@ TestAspect.withLiveClock @@ TestAspect.timeout(90.seconds),
    test("assigning a device seen on another router, or renaming one, leaves the allowance on") {
      for {
        _    <- cleanDb
        _    <- blockUnmanaged
        dr   <- ZIO.service[DeviceRepo]
        home <- seedRouter("home-gw", "rt_home", allowUnassigned = false)
        ski  <- seedRouter("ski-gw", "rt_ski", allowUnassigned = true)
        pr   <- ZIO.service[ProfileRepo]
        kid  <- TestLayers.seedKidsProfile(pr)
        // an already-assigned laptop is the only device the ski router has seen so far
        _    <- dr.upsertUnknown(laptop, "laptop", None, now, HouseholdId.Default, Some(ski))
        _    <- assignQuietly(laptop, kid)
        _    <- dr.upsertUnknown(homeOnly, "phone", None, now, HouseholdId.Default, Some(home))
        _    <- assign(homeOnly, kid)
        afterOther <- allowance(ski)
        _          <- patchDevice(laptop, """{"name":"dad-laptop"}""")
        afterName  <- allowance(ski)
      } yield assertTrue(afterOther, afterName)
    },
    test("a router with no devices seen on it is never closed") {
      for {
        _   <- cleanDb
        _   <- blockUnmanaged
        rr  <- ZIO.service[RouterRepo]
        ski <- seedRouter("ski-gw", "rt_ski", allowUnassigned = true)
        c   <- rr.closeSettledUnassignedAllowance(ski, HouseholdId.Default)
        on  <- allowance(ski)
      } yield assertTrue(!c, on)
    },
    test("closeSettledUnassignedAllowance is scoped to the household") {
      for {
        _        <- cleanDb
        (_, ski) <- seedHouse
        pr       <- ZIO.service[ProfileRepo]
        kid      <- TestLayers.seedKidsProfile(pr)
        _        <- assignQuietly(laptop, kid)
        _        <- assignQuietly(tv, kid)
        rr       <- ZIO.service[RouterRepo]
        otherHh  <- rr.closeSettledUnassignedAllowance(ski, HouseholdId(999L))
        on       <- allowance(ski)
        ownHh    <- rr.closeSettledUnassignedAllowance(ski, HouseholdId.Default)
        off      <- allowance(ski)
      } yield assertTrue(!otherHh, on, ownHh, !off)
    },
    test("router event ingest records which router saw a device") {
      for {
        _           <- cleanDb
        (home, ski) <- seedHouse
        rRepo       <- ZIO.service[RouterRepo]
        tRepo       <- ZIO.service[TrafficReportRepo]
        tu          <- ZIO.service[TimeUsageRepo]
        dRepo       <- ZIO.service[DeviceRepo]
        cRepo       <- ZIO.service[ConnectionEventRepo]
        aRepo       <- ZIO.service[AlertRepo]
        hsr         <- ZIO.service[HouseholdSettingsRepo]
        routes = RouterIngestRoutes.routes(
          new RouterAuthLive(rRepo),
          rRepo,
          tRepo,
          tu,
          dRepo,
          cRepo,
          aRepo,
          hsr,
        )
        fresh  = MacAddress.unsafe("aa:bb:cc:30:64:0a")
        send   = (rid: RouterId, token: String, mac: MacAddress) =>
          routes.runZIO(
            Request
              .post(
                URL.decode("/api/router/events").toOption.get,
                Body.fromString(
                  RouterEventsRequest(
                    rid,
                    List(
                      RouterEvent("first_seen_mac", mac = Some(mac), ts = "2025-01-06T14:00:00Z"),
                    ),
                  ).toJson,
                ),
              )
              .addHeader(Header.ContentType(MediaType.application.json))
              .addHeader(Header.Authorization.Bearer(token)),
          )
        r1      <- send(ski, "rt_ski", fresh)
        created <- dRepo.lastRouterOf(fresh, HouseholdId.Default)
        // the laptop, first seen on the ski router, shows up at home
        r2      <- send(home, "rt_home", laptop)
        moved   <- dRepo.lastRouterOf(laptop, HouseholdId.Default)
      } yield assertTrue(
        r1.status == Status.Ok,
        r2.status == Status.Ok,
        created.contains(ski),
        moved.contains(home),
      )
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
