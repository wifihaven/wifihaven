package wifihaven.api.feature

import wifihaven.api.db.*
import wifihaven.api.routes.*
import wifihaven.shared.*
import wifihaven.shared.types.*
import zio.*
import zio.http.*
import zio.json.ast.Json
import zio.json.*
import zio.test.*

import java.sql.SQLException
import java.time.{Instant, LocalDate}
import java.util.UUID

/**
 * Covers #310: API must return 503 (not bare 500) when the DB throws, so the OpenWRT agent can
 * distinguish transient failures from genuine errors. See docs/resilience.md §3 and
 * api/src/routes/ErrorMapper.scala.
 */
object DbFailureSpec extends ZIOSpecDefault {

  private val secretMsg =
    "ERROR: relation \"secret_users_table\" does not exist at line 42"

  /**
   * RouterAuth stub: always fails with the given throwable. Simulates a DB outage at the auth step.
   */
  private def failingAuth(t: Throwable): RouterAuth =
    new RouterAuth {
      def authenticate(req: Request): IO[ApiError, Router] =
        ZIO.fail(ApiError.Db(t))
    }

  /** RouterAuth stub: succeeds with a synthetic Router; never touches the DB. */
  private def okAuth(routerId: RouterId): RouterAuth =
    new RouterAuth {
      def authenticate(req: Request): IO[ApiError, Router] =
        ZIO.succeed(
          Router(
            id = routerId,
            name = "test",
            enrollmentTokenHash = Some(Sha256Hex.unsafe("a" * 64)),
            tokenHash = Some(Sha256Hex.unsafe("b" * 64)),
            lastSeenAt = None,
            lastEtag = None,
            createdAt = "2026-05-13T00:00:00Z",
          ),
        )
    }

  /**
   * Stub repos: every method throws SQLException. Defeats the type system but matches the failure
   * mode under test — calling code wraps these via `.mapError(ErrorMapper.dbErrorToResponse)`.
   */
  private def throwing[A]: Task[A] = ZIO.fail(new SQLException(secretMsg))

  private def brokenRouterRepo: RouterRepo = new RouterRepo {
    def listAllForHousehold(household: HouseholdId)                           = throwing
    def findById(id: RouterId)                                                = throwing
    def findByEnrollmentTokenHash(h: Sha256Hex)                               = throwing
    def findByTokenHash(h: Sha256Hex)                                         = throwing
    def countSeenSince(cutoff: java.time.Instant)                             = throwing
    def create(n: String, h: Sha256Hex, hh: HouseholdId, a: Boolean)          = throwing
    def completeEnrollment(id: RouterId, h: Sha256Hex)                        = throwing
    def touch(id: RouterId, etag: Option[ETag], agentVersion: Option[String]) = throwing
    def touchEtag(id: RouterId, etag: ETag)                                   = throwing
    def setDailyLimitsApply(id: RouterId, hh: HouseholdId, v: Boolean)        = throwing
    def rename(id: RouterId, hh: HouseholdId, name: String)                   = throwing
    def setAllowUnassignedDevices(id: RouterId, hh: HouseholdId, v: Boolean)  = throwing
    def closeSettledUnassignedAllowance(id: RouterId, hh: HouseholdId)        = throwing
    def recordAgentVersion(id: RouterId, v: String)                           = throwing
    def delete(id: RouterId)                                                  = throwing
  }

  private def brokenTrafficRepo: TrafficReportRepo = new TrafficReportRepo {
    def insertBatch(rs: List[TrafficReportInsert])                                      = throwing
    def listForDevice(household: HouseholdId, mac: MacAddress, d: java.time.LocalDate)  = throwing
    def listForRouter(r: RouterId, l: Int)                                              = throwing
    def listTrafficRollupRows(hh: HouseholdId, f: TrafficRollupFilter)                  = throwing
    def listPresenceRows(spans: wifihaven.api.db.PresenceSpans, d: java.time.LocalDate) =
      throwing
    def listPresenceRows(
        spans: wifihaven.api.db.PresenceSpans,
        from: java.time.LocalDate,
        to: java.time.LocalDate,
    ) =
      throwing
    def listPresenceRowsSince(
        spans: wifihaven.api.db.PresenceSpans,
        d: java.time.LocalDate,
        s: java.time.Instant,
    ) =
      throwing
    def listPresenceRowsInWindow(
        spans: wifihaven.api.db.PresenceSpans,
        f: java.time.Instant,
        t: java.time.Instant,
    ) =
      throwing
    def listDevicePresenceRows(
        household: HouseholdId,
        macs: List[MacAddress],
        from: java.time.LocalDate,
        to: java.time.LocalDate,
    ) = throwing
    def listDevicePresenceRowsInWindow(
        household: HouseholdId,
        macs: List[MacAddress],
        fromInstant: java.time.Instant,
        toInstant: java.time.Instant,
    ) = throwing
    def listRawInRange(
        household: HouseholdId,
        macs: List[MacAddress],
        fromInstant: java.time.Instant,
        toInstant: java.time.Instant,
        cursor: Option[wifihaven.api.usage.RawTrafficCursorKey],
        limit: Option[Int],
        spans: Option[wifihaven.api.db.PresenceSpans],
    ) = throwing
    def listRawAggregatedInRange(
        household: HouseholdId,
        macs: List[MacAddress],
        fromInstant: java.time.Instant,
        toInstant: java.time.Instant,
        stepSeconds: Long,
        spans: Option[wifihaven.api.db.PresenceSpans],
    ) = throwing
    def listFqdnHostAggregatesForDevice(
        household: HouseholdId,
        mac: MacAddress,
        fromInstant: java.time.Instant,
        toInstant: java.time.Instant,
    ) = throwing
  }

  private def brokenTimeUsageRepo: TimeUsageRepo = new TimeUsageRepo {
    def incrementSecondsAndBytes(
        mac: MacAddress,
        host: HostId,
        date: java.time.LocalDate,
        s: Long,
        bi: Long,
        bo: Long,
        proportional: Long,
        household: HouseholdId,
    ) = throwing
    def incrementSecondsAndBytesBatch(rows: List[TimeUsageIncrement], household: HouseholdId) =
      throwing
    def getSecondsAndBytes(mac: MacAddress, host: HostId, date: java.time.LocalDate)     = throwing
    def getProportionalSeconds(mac: MacAddress, host: HostId, date: java.time.LocalDate) = throwing
    def listForDevice(mac: MacAddress, date: java.time.LocalDate)                        = throwing
    def listForDeviceMacs(macs: List[MacAddress], date: java.time.LocalDate)             = throwing
    def snapshotAll(date: java.time.LocalDate)                                           = throwing
  }

  private def brokenDeviceRepo: DeviceRepo = new DeviceRepo {
    def discoveryInHousehold(m: MacAddress, h: HouseholdId)                             = throwing
    def recordDhcpHostname(m: MacAddress, n: String, h: HouseholdId)                    = throwing
    def listAllForHousehold(household: HouseholdId)                                     = throwing
    def attributionScope(household: HouseholdId, from: Instant, until: Instant)         = throwing
    def findByMac(mac: MacAddress, household: HouseholdId)                              = throwing
    def findOwningHousehold(mac: MacAddress)                                            = throwing
    def findByMacInHousehold(mac: MacAddress, household: HouseholdId)                   = throwing
    def upsert(
        mac: MacAddress,
        name: String,
        pid: Option[ProfileId],
        ip: String,
        household: HouseholdId,
        byUsername: Option[String],
    ) = throwing
    def patch(
        household: HouseholdId,
        device: DeviceId,
        name: String,
        shared: Option[Boolean],
        profile: Option[Option[ProfileId]],
        byUsername: Option[String],
    ) = throwing
    def updateLastSeen(mac: MacAddress, ip: String, household: HouseholdId)             = throwing
    def touchLastSeen(
        mac: MacAddress,
        ip: Option[IpAddress],
        at: Instant,
        household: HouseholdId,
        router: Option[RouterId],
    ) = throwing
    def touchLastSeenBatch(
        items: List[(MacAddress, Option[IpAddress])],
        at: Instant,
        household: HouseholdId,
        router: Option[RouterId],
    ) = throwing
    def upsertUnknown(
        mac: MacAddress,
        name: String,
        ip: Option[IpAddress],
        at: Instant,
        household: HouseholdId,
        router: Option[RouterId],
    ) = throwing
    def renameIfAutoGenerated(mac: MacAddress, newName: String, household: HouseholdId) = throwing
    def delete(mac: MacAddress, household: HouseholdId)                                 = throwing
    def lastRouterOf(mac: MacAddress, household: HouseholdId)                           = throwing
  }

  private def brokenAlertRepo: AlertRepo = new AlertRepo {
    def raiseNewDevice(mac: MacAddress, firstSeenAt: Instant, household: HouseholdId) = throwing
    def createAccessRequest(
        household: HouseholdId,
        mac: MacAddress,
        profileId: Option[ProfileId],
        host: Hostname,
        requestKind: AccessRequestKind,
        note: Option[String],
        createdAt: Instant,
    ) = throwing
    def findRecentAccessRequest(
        household: HouseholdId,
        mac: MacAddress,
        host: Hostname,
        since: Instant,
    ) = throwing
    def findById(id: AlertId)                                                         = throwing
    def householdOf(id: AlertId)                                                      = throwing
    def listForHousehold(includeAll: Boolean, household: HouseholdId)                 = throwing
    def decide(
        id: AlertId,
        newStatus: AlertStatus,
        decidedAt: Instant,
        decidedBy: String,
        grantedMinutes: Option[Int],
    ) = throwing
  }

  private def brokenHouseholdSettingsRepo: HouseholdSettingsRepo = new HouseholdSettingsRepo {
    def getForHousehold(household: HouseholdId)                    = throwing
    def update(hh: HouseholdId, s: HouseholdSettings)              = throwing
    def enforcementDisabled(household: HouseholdId)                = throwing
    def setEnforcementDisabled(household: HouseholdId, d: Boolean) = throwing
    def ensureDefault(z: java.time.ZoneId)                         = throwing
  }

  private def brokenConnectionEventRepo: ConnectionEventRepo = new ConnectionEventRepo {
    def insertBatch(es: List[ConnectionEventInsert])                                      = throwing
    def recent(l: Int)                                                                    = throwing
    def listForRouter(r: RouterId, l: Int)                                                = throwing
    def query(f: LogFilter)                                                               = throwing
    def querySeries(f: LogFilter, bucketSeconds: Int, groupBy: Set[String])               = throwing
    def querySeriesRollup(
        f: LogFilter,
        bucketSeconds: Int,
        groupBy: Set[String],
        grain: BucketGrain,
    ) =
      throwing
    def stats(household: HouseholdId)                                                     = throwing
    def topBlocked(h: Int, l: Int)                                                        = throwing
    def lastSeenByMacSince(since: Instant, household: Option[HouseholdId] = None)         = throwing
    def destinationsForMac(h: HouseholdId, m: MacAddress, f: Instant, t: Instant, l: Int) =
      throwing
    def findRecentFqdnFor(r: RouterId, ip: IpAddress, since: Instant)                     = throwing
    def findRecentFqdnForBatch(r: RouterId, ips: List[IpAddress], since: Instant)         = throwing
    def backfillResolvedFor(r: RouterId, ip: IpAddress, fqdn: Hostname, since: Instant)   =
      throwing
    def rerollConnEventsHourly(since: Instant)                                            = throwing
    def rerollConnEventsDaily(sinceDate: LocalDate)                                       = throwing
  }

  private def jsonField(body: String, key: String): Option[String] =
    body.fromJson[Json].toOption.flatMap(_.asObject).flatMap(_.get(key)).flatMap(_.asString)

  def spec = suite("DB failure → 503 (#310)")(
    test("ErrorMapper returns 503 + JSON + Retry-After + class-only body") {
      val resp = ErrorMapper.dbErrorToResponse(new SQLException(secretMsg))
      for {
        body <- resp.body.asString
      } yield assertTrue(resp.status == Status.ServiceUnavailable) &&
        assertTrue(jsonField(body, "status").contains("error")) &&
        assertTrue(jsonField(body, "db").contains("SQLException")) &&
        assertTrue(
          resp.headers
            .get("Retry-After")
            .contains("30"),
        )
    },
    test("ErrorMapper does not leak SQL details (no table name, no line number)") {
      val resp = ErrorMapper.dbErrorToResponse(new SQLException(secretMsg))
      for {
        body <- resp.body.asString
      } yield assertTrue(!body.contains("secret_users_table")) &&
        assertTrue(!body.contains("line 42")) &&
        assertTrue(!body.contains("relation"))
    },
    test("router endpoint returns 503 + Retry-After when auth step's DB lookup throws") {
      val auth   = failingAuth(new SQLException(secretMsg))
      val routes = RouterIngestRoutes.routes(
        auth,
        brokenRouterRepo,
        brokenTrafficRepo,
        brokenTimeUsageRepo,
        brokenDeviceRepo,
        brokenConnectionEventRepo,
        brokenAlertRepo,
        brokenHouseholdSettingsRepo,
      )
      val req    = Request
        .post(URL.decode("/api/router/usage").toOption.get, Body.fromString("{}"))
        .addHeader(Header.Authorization.Bearer("any"))
      for {
        resp <- routes.runZIO(req)
        body <- resp.body.asString
      } yield assertTrue(resp.status == Status.ServiceUnavailable) &&
        assertTrue(jsonField(body, "status").contains("error")) &&
        assertTrue(jsonField(body, "db").contains("SQLException")) &&
        assertTrue(resp.headers.get("Retry-After").contains("30")) &&
        assertTrue(!body.contains("secret_users_table"))
    },
    test("router endpoint returns 400 (not 503) on malformed body even when repos would throw") {
      // Auth succeeds; body is junk → must short-circuit to 400 before any DB call.
      val auth   = okAuth(RouterId(UUID.randomUUID()))
      val routes = RouterIngestRoutes.routes(
        auth,
        brokenRouterRepo,
        brokenTrafficRepo,
        brokenTimeUsageRepo,
        brokenDeviceRepo,
        brokenConnectionEventRepo,
        brokenAlertRepo,
        brokenHouseholdSettingsRepo,
      )
      val req    = Request
        .post(URL.decode("/api/router/usage").toOption.get, Body.fromString("not json"))
        .addHeader(Header.Authorization.Bearer("any"))
      for {
        resp <- routes.runZIO(req)
      } yield assertTrue(resp.status == Status.BadRequest)
    },
    test("router endpoint returns 401 (not 503) when bearer token missing") {
      // RouterAuthLive checks the bearer header before touching the repo, so missing-auth must 401
      // regardless of repo health.
      val auth   = new RouterAuthLive(brokenRouterRepo)
      val routes = RouterIngestRoutes.routes(
        auth,
        brokenRouterRepo,
        brokenTrafficRepo,
        brokenTimeUsageRepo,
        brokenDeviceRepo,
        brokenConnectionEventRepo,
        brokenAlertRepo,
        brokenHouseholdSettingsRepo,
      )
      val req    = Request.post(URL.decode("/api/router/usage").toOption.get, Body.fromString("{}"))
      for {
        resp <- routes.runZIO(req)
      } yield assertTrue(resp.status == Status.Unauthorized)
    },
    test(
      "dbCauseChain surfaces the underlying PSQL message behind a BatchUpdateException (#2053)",
    ) {
      // The 2026-06-29 incident: the partition-missing PSQLException was reachable only via
      // SQLException.getNextException, so logs showed only `BatchUpdateException`. The chain
      // renderer must walk getNextException (and getCause) to expose the real reason — for the LOG,
      // never the response body (the SQL-leak guard above pins the body stays class-name-only).
      val underlying = new SQLException(
        "ERROR: no partition of relation \"traffic_reports\" found for row",
      )
      val batch      = new java.sql.BatchUpdateException("Batch entry 0 INSERT … failed", Array(0))
      batch.setNextException(underlying)
      val chain      = ErrorMapper.dbCauseChain(batch)
      assertTrue(chain.contains("BatchUpdateException")) &&
      assertTrue(chain.contains("PSQLException") || chain.contains("SQLException")) &&
      assertTrue(chain.contains("no partition of relation"))
    },
  )
}
