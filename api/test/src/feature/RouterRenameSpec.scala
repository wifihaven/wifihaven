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

/**
 * #3062: an admin renames a router through `PATCH /api/admin/routers/{id}` with a `name` field.
 * The name is admin-facing only (it is not on the router wire), so a rename touches the row and
 * nothing else; `dailyLimitsApply` (#3050) is left as it was.
 */
object RouterRenameSpec
    extends ZIOSpec[TestDatabase.AllRepos & EmbeddedPostgres & Clock & doobie.Transactor[Task]] {

  override val bootstrap =
    TestDatabase.layer ++ TestLayers.withClock(TestClock.schoolDayAfternoon)

  private val jwtCfg  = JwtConfig(secret = "test-secret-at-least-32-chars!!x", expiryHours = 1)
  private val cleanDb = TestDatabase.cleanAndMigrate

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

  private def newHousehold(name: String): ZIO[doobie.Transactor[Task], Throwable, HouseholdId] =
    ZIO
      .serviceWithZIO[doobie.Transactor[Task]] { xa =>
        sql"INSERT INTO households(name, slug) VALUES($name, $name) RETURNING id"
          .query[Long]
          .unique
          .transact(xa)
      }
      .map(HouseholdId(_))

  private def adminRoutes =
    for {
      auth  <- makeAuth
      login <- auth.login("admin", "changeme")
      ps    <- makePolicyService
      rr    <- ZIO.service[RouterRepo]
      reg   <- RouterWsRegistry.make((_, _) => ZIO.unit)
    } yield (AdminRouterSettingsRoutes.routes(auth, rr, ps, reg), login.token.value)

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

  private def summaryOf(resp: Response): Task[RouterSummary] =
    resp.body.asString.flatMap(b =>
      ZIO.fromEither(b.fromJson[RouterSummary]).mapError(new RuntimeException(_)),
    )

  def spec = suite("RouterRenameSpec (#3062)")(
    test("PATCH with a name renames the router, trimmed, and leaves dailyLimitsApply alone") {
      for {
        _              <- cleanDb
        rr             <- ZIO.service[RouterRepo]
        id             <- rr.create("RobotSpaceship", Sha256Hex.unsafe("e" * 64))
        _              <- rr.setDailyLimitsApply(id, HouseholdId.Default, false)
        (admin, token) <- adminRoutes
        resp           <- patchRouter(admin, token, id, """{"name":"  Home  "}""")
        summary        <- summaryOf(resp)
        row            <- rr.findById(id).someOrFailException
      } yield assertTrue(
        resp.status == Status.Ok,
        summary.name == "Home",
        row.name == "Home",
        !summary.dailyLimitsApply,
        !row.dailyLimitsApply,
      )
    },
    test("name and dailyLimitsApply can change in one PATCH") {
      for {
        _              <- cleanDb
        rr             <- ZIO.service[RouterRepo]
        id             <- rr.create("gw", Sha256Hex.unsafe("e" * 64))
        (admin, token) <- adminRoutes
        resp    <- patchRouter(admin, token, id, """{"name":"Car","dailyLimitsApply":false}""")
        summary <- summaryOf(resp)
        row     <- rr.findById(id).someOrFailException
      } yield assertTrue(
        resp.status == Status.Ok,
        summary.name == "Car",
        !summary.dailyLimitsApply,
        row.name == "Car",
        !row.dailyLimitsApply,
      )
    },
    test("a blank name is a 400 and changes nothing") {
      for {
        _              <- cleanDb
        rr             <- ZIO.service[RouterRepo]
        id             <- rr.create("Home", Sha256Hex.unsafe("e" * 64))
        (admin, token) <- adminRoutes
        resp           <- patchRouter(admin, token, id, """{"name":"   ","dailyLimitsApply":false}""")
        row            <- rr.findById(id).someOrFailException
      } yield assertTrue(resp.status == Status.BadRequest, row.name == "Home", row.dailyLimitsApply)
    },
    test("renaming another household's router is a 404 and changes nothing") {
      for {
        _              <- cleanDb
        hhB            <- newHousehold("other-hh")
        rr             <- ZIO.service[RouterRepo]
        theirs         <- rr.create("their-gw", Sha256Hex.unsafe("f" * 64), hhB)
        (admin, token) <- adminRoutes
        resp           <- patchRouter(admin, token, theirs, """{"name":"mine now"}""")
        row            <- rr.findById(theirs).someOrFailException
      } yield assertTrue(resp.status == Status.NotFound, row.name == "their-gw")
    },
    test("rename is scoped to the household") {
      for {
        _     <- cleanDb
        rr    <- ZIO.service[RouterRepo]
        id    <- rr.create("gw", Sha256Hex.unsafe("e" * 64))
        other <- rr.rename(id, HouseholdId(999L), "nope")
        mine  <- rr.rename(id, HouseholdId.Default, "Home")
        row   <- rr.findById(id).someOrFailException
      } yield assertTrue(!other, mine, row.name == "Home")
    },
  ) @@ TestAspect.sequential
}
