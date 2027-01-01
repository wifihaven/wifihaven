package wifihaven.api.feature

import wifihaven.api.MetricsConfig
import wifihaven.api.db.*
import wifihaven.api.metrics.{AppMetrics, RouterMetricsService, RouterMetricsServiceLive}
import wifihaven.api.routes.*
import wifihaven.shared.*
import wifihaven.shared.types.*
import wifihaven.shared.Clock.TestClock
import wifihaven.testinfra.*
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import java.nio.file.{Files, Paths}
import zio.{Clock as _, *}
import zio.http.*
import zio.json.*
import zio.metrics.connectors.prometheus.PrometheusPublisher
import zio.test.*

/**
 * #1205 / design §3 — `POST /api/router/metrics` ingest. Drives the real route (RouterAuth +
 * routerId cross-check) against embedded Postgres and folds router-pushed cumulative counters into
 * the live Prometheus publisher that `GET /metrics` scrapes.
 *
 * Load-bearing assertions: counters are re-exposed under a bounded `router_id` label; cumulative
 * semantics mean a replayed batch never double-counts; an agent restart (changed `agentStartedAt`)
 * re-bases cleanly with no negative delta; and an unknown name / forbidden label is dropped and
 * counted in `metrics_rejected_total`, never emitted.
 */
object RouterMetricsIngestSpec
    extends ZIOSpec[
      TestDatabase.AllRepos & EmbeddedPostgres & Clock,
    ] {

  // Poll interval for the Prometheus snapshot fiber. Tests advance the zio TestClock by exactly
  // this much to drive one deterministic scrape after ingesting a batch — no wall-clock race.
  private val pollInterval = 100.millis

  // #2042: deterministically fire ONE scrape of the Prometheus publisher fiber. The publisher
  // layer is provided PER TEST (suite-level `provideSomeLayer` below, not `bootstrap`) so the
  // snapshot fiber is a supervised descendant of the test fiber — that is what lets `TestClock`
  // await it. We wait until it has parked on the TestClock (its `Schedule.fixed` sleep is
  // registered), then advance exactly one interval, which fires exactly one registry snapshot.
  // (A bootstrap-scope fiber is invisible to `TestClock.adjust`'s `awaitSuspended`, so a bare
  // advance would race the scrape — the cause of the original flake.)
  private val tickPublisher: UIO[Unit] =
    zio.test.TestClock.sleeps.repeatUntil(_.nonEmpty) *> zio.test.TestClock.adjust(pollInterval)

  override val bootstrap =
    TestDatabase.layer ++
      TestLayers.withClock(TestClock.schoolDayAfternoon)

  private val cleanDb = TestDatabase.cleanAndMigrate

  /** Enroll a fresh router, returning its id + the plaintext bearer token. */
  private def newRouter(name: String): ZIO[RouterRepo, Throwable, (RouterId, String)] =
    for {
      repo <- ZIO.service[RouterRepo]
      token = s"TOK_${name}_${java.util.UUID.randomUUID().toString.take(8)}"
      id <- repo.create(name, Sha256Hex.unsafe("e" * 64))
      _  <- repo.completeEnrollment(id, Sha256Hex.unsafe(RouterAuth.sha256Hex(token)))
    } yield (id, token)

  private def post(
      routes: Routes[Any, Response],
      token: String,
      body: String,
  ): ZIO[Any, Response, Response] = {
    val req = Request
      .post(URL.decode("/api/router/metrics").toOption.get, Body.fromString(body))
      .addHeader(Header.ContentType(MediaType.application.json))
      .addHeader(Header.Authorization.Bearer(token))
    routes.runZIO(req)
  }

  private def scrape: ZIO[PrometheusPublisher, Response, String] =
    for {
      pub <- ZIO.service[PrometheusPublisher]
      rs = MetricsRoutes.routes(MetricsConfig(enabled = true), pub)
      resp <- rs(Request.get("/metrics"))
      body <- resp.body.asString.orElseFail(Response.internalServerError("scrape decode failed"))
    } yield body

  /**
   * The numeric value of the first non-comment line of `metric` that contains every `mustContain`.
   * Exposition lines are `name{labels} <value> <timestampMs>`, so the value is the second-to-last
   * whitespace token when a timestamp is present (this connector always emits one).
   */
  private def seriesValue(body: String, metric: String, mustContain: String*): Option[Double] =
    body.linesIterator
      .filter(l => !l.startsWith("#") && l.startsWith(metric) && mustContain.forall(l.contains))
      .flatMap { l =>
        val toks = l.trim.split("\\s+")
        if toks.length >= 3 then toks.lift(toks.length - 2) else toks.lastOption
      }
      .flatMap(_.toDoubleOption)
      .toList
      .headOption

  /**
   * The cumulative count of `metric`'s `_bucket` series for this router at upper bound `le`. Parses
   * the `le` label numerically so the assertion doesn't depend on the connector's float formatting
   * ("6" vs "6.0").
   */
  private def bucketCount(
      body: String,
      metric: String,
      ridStr: String,
      le: Double,
  ): Option[Double] =
    body.linesIterator
      .filter(l => l.startsWith(s"${metric}_bucket{") && l.contains(s"""router_id="$ridStr""""))
      .flatMap { l =>
        val leStr = """le="([^"]+)"""".r.findFirstMatchIn(l).map(_.group(1))
        val leNum = leStr.map(s => if s == "+Inf" then Double.PositiveInfinity else s.toDouble)
        val toks  = l.trim.split("\\s+")
        if leNum.contains(le) then toks.lift(toks.length - 2).flatMap(_.toDoubleOption) else None
      }
      .toList
      .headOption

  private def batchJson(
      routerId: RouterId,
      agentStartedAt: String,
      counters: List[MetricCounter] = Nil,
      gauges: List[MetricGauge] = Nil,
      histograms: List[MetricHistogram] = Nil,
      agentVersion: String = "0.3.1",
  ): String =
    RouterMetricsBatch(
      routerId = routerId,
      agentVersion = agentVersion,
      agentStartedAt = agentStartedAt,
      sampledAt = "2026-05-30T14:01:00Z",
      counters = counters,
      gauges = gauges,
      histograms = histograms,
    ).toJson

  def spec = suite("router metrics ingest (#1205)")(
    test("valid batch + correct token → 200; series appear under router_id") {
      for {
        _          <- cleanDb
        routerRepo <- ZIO.service[RouterRepo]
        svc        <- RouterMetricsService.make(routerRepo)
        (rid, tok) <- newRouter("r-ok")
        routes = RouterMetricsRoutes.routes(new RouterAuthLive(routerRepo), svc)
        body   = batchJson(
          rid,
          "2026-05-30T09:00:00Z",
          counters = List(
            MetricCounter("dnsmasq_restarts_total", Map("reason" -> "boot"), 1),
            MetricCounter("policy_apply_total", Map("result" -> "ok"), 880),
          ),
          gauges = List(MetricGauge("agent_uptime_seconds", Map.empty, 18060)),
          histograms = List(
            MetricHistogram(
              "policy_apply_duration_seconds",
              Map.empty,
              List(
                MetricHistogramBucket("0.05", 3),
                MetricHistogramBucket("0.1", 5),
                MetricHistogramBucket("+Inf", 6),
              ),
              sum = 0.4,
              count = 6,
            ),
          ),
        )
        resp <- post(routes, tok, body)
        _       <- tickPublisher
        scraped <- scrape.catchAll(r => r.body.asString.orDie)
      } yield {
        val ridStr = rid.value.toString
        assertTrue(resp.status == Status.Ok) &&
        assertTrue(
          seriesValue(scraped, "dnsmasq_restarts_total", s"""router_id="$ridStr"""", "boot")
            .contains(1.0),
        ) &&
        assertTrue(
          seriesValue(scraped, "policy_apply_total", s"""router_id="$ridStr"""", "ok")
            .contains(880.0),
        ) &&
        assertTrue(
          seriesValue(scraped, "agent_uptime_seconds", s"""router_id="$ridStr"""")
            .contains(18060.0),
        ) &&
        assertTrue(scraped.contains("policy_apply_duration_seconds"))
      }
    },
    test("batch that OMITS `labels` on a label-less series ingests + re-exposes (#1365)") {
      // Real luci.jsonc on the router serializes an empty Lua table as a JSON
      // array (`[]`), so the agent omits `labels` entirely for a label-less
      // series rather than emitting `"labels":[]` (which this decoder would
      // reject, failing the whole batch — every prod batch landed in
      // router_metrics_batches_total{status="malformed"} and nothing reached
      // /metrics, leaving the router-fleet dashboard empty). The API must
      // therefore accept a series with NO `labels` key and default it to the
      // empty map. This hand-written body mirrors the exact prod wire shape;
      // the codec-built bodies elsewhere always emit `"labels":{}` and so never
      // exercised the omitted form.
      for {
        _          <- cleanDb
        routerRepo <- ZIO.service[RouterRepo]
        svc        <- RouterMetricsService.make(routerRepo)
        (rid, tok) <- newRouter("r-omit")
        routes = RouterMetricsRoutes.routes(new RouterAuthLive(routerRepo), svc)
        ridStr = rid.value.toString
        body   =
          s"""{
             |  "routerId": "$ridStr",
             |  "agentVersion": "0.3.1",
             |  "agentStartedAt": "2026-05-30T09:00:00Z",
             |  "sampledAt": "2026-05-30T14:01:00Z",
             |  "gauges": [ { "name": "agent_uptime_seconds", "value": 18060.0 } ],
             |  "histograms": [ {
             |    "name": "policy_apply_duration_seconds",
             |    "buckets": [ { "le": "0.05", "count": 3.0 }, { "le": "+Inf", "count": 6.0 } ],
             |    "sum": 0.4, "count": 6.0
             |  } ]
             |}""".stripMargin
        resp    <- post(routes, tok, body)
        _       <- tickPublisher
        scraped <- scrape.catchAll(r => r.body.asString.orDie)
      } yield assertTrue(resp.status == Status.Ok) &&
        assertTrue(
          seriesValue(scraped, "agent_uptime_seconds", s"""router_id="$ridStr"""")
            .contains(18060.0),
        ) &&
        assertTrue(scraped.contains("policy_apply_duration_seconds"))
    },
    test("agent counter series (#1301/#1302/#1325) re-expose under router_id") {
      // The agent-sourced counters added after #1206: dns_queries_total{result},
      // blocklist_fetch_failures_total{status}, enforcement_drops_total{reason}.
      // All three are on the MetricGuard allowlist with their bounded enum
      // label, so the generic fold must re-expose them under router_id (the
      // #1365 re-export path) rather than rejecting them.
      for {
        _          <- cleanDb
        routerRepo <- ZIO.service[RouterRepo]
        svc        <- RouterMetricsService.make(routerRepo)
        (rid, tok) <- newRouter("r-agent-counters")
        routes = RouterMetricsRoutes.routes(new RouterAuthLive(routerRepo), svc)
        body   = batchJson(
          rid,
          "2026-05-30T09:00:00Z",
          counters = List(
            MetricCounter("dns_queries_total", Map("result" -> "resolved"), 41200),
            MetricCounter("dns_queries_total", Map("result" -> "nxdomain"), 318),
            MetricCounter("blocklist_fetch_failures_total", Map("status" -> "5xx"), 4),
            // #1785 — per-id render-skipped counter (defensive byte-cap hit).
            MetricCounter(
              "blocklist_render_skipped_total",
              Map("blocklist_id" -> "ads-extended"),
              7,
            ),
            MetricCounter("enforcement_drops_total", Map("reason" -> "whole_mac"), 1820),
            MetricCounter("enforcement_drops_total", Map("reason" -> "category_block"), 12990),
            // #573 SNI sidecar result counters — must be allowlisted and
            // re-exposed under router_id like the other agent-sourced series.
            MetricCounter("sni_clienthellos_total", Map("result" -> "parsed"), 8421),
            MetricCounter("sni_clienthellos_total", Map("result" -> "truncated"), 37),
          ),
        )
        resp <- post(routes, tok, body)
        _       <- tickPublisher
        scraped <- scrape.catchAll(r => r.body.asString.orDie)
      } yield {
        val ridStr = rid.value.toString
        assertTrue(resp.status == Status.Ok) &&
        assertTrue(
          seriesValue(scraped, "dns_queries_total", s"""router_id="$ridStr"""", "resolved")
            .contains(41200.0),
        ) &&
        assertTrue(
          seriesValue(scraped, "blocklist_fetch_failures_total", s"""router_id="$ridStr"""", "5xx")
            .contains(4.0),
        ) &&
        assertTrue(
          seriesValue(
            scraped,
            "blocklist_render_skipped_total",
            s"""router_id="$ridStr"""",
            s"""blocklist_id="ads-extended"""",
          ).contains(7.0),
        ) &&
        assertTrue(
          seriesValue(scraped, "enforcement_drops_total", s"""router_id="$ridStr"""", "whole_mac")
            .contains(1820.0),
        ) &&
        assertTrue(
          seriesValue(
            scraped,
            "enforcement_drops_total",
            s"""router_id="$ridStr"""",
            "category_block",
          ).contains(12990.0),
        ) &&
        assertTrue(
          seriesValue(scraped, "sni_clienthellos_total", s"""router_id="$ridStr"""", "parsed")
            .contains(8421.0),
        ) &&
        assertTrue(
          seriesValue(scraped, "sni_clienthellos_total", s"""router_id="$ridStr"""", "truncated")
            .contains(37.0),
        )
      }
    },
    test("missing token → 401; routerId mismatch → 403") {
      for {
        _          <- cleanDb
        routerRepo <- ZIO.service[RouterRepo]
        svc        <- RouterMetricsService.make(routerRepo)
        (rid, tok) <- newRouter("r-auth")
        routes = RouterMetricsRoutes.routes(new RouterAuthLive(routerRepo), svc)
        noTokResp <- routes
          .runZIO(
            Request.post(
              URL.decode("/api/router/metrics").toOption.get,
              Body.fromString(batchJson(rid, "2026-05-30T09:00:00Z")),
            ),
          )
        otherId = RouterId(java.util.UUID.randomUUID())
        mismatch <- post(routes, tok, batchJson(otherId, "2026-05-30T09:00:00Z"))
      } yield assertTrue(noTokResp.status == Status.Unauthorized) &&
        assertTrue(mismatch.status == Status.Forbidden)
    },
    test("replayed batch does not double-count (cumulative semantics)") {
      for {
        _          <- cleanDb
        routerRepo <- ZIO.service[RouterRepo]
        svc        <- RouterMetricsService.make(routerRepo)
        (rid, tok) <- newRouter("r-replay")
        routes = RouterMetricsRoutes.routes(new RouterAuthLive(routerRepo), svc)
        body   = batchJson(
          rid,
          "2026-05-30T09:00:00Z",
          counters = List(MetricCounter("snapshot_poll_total", Map("result" -> "304"), 9300)),
        )
        _ <- post(routes, tok, body)
        _       <- post(routes, tok, body) // identical replay
        _       <- tickPublisher
        scraped <- scrape.catchAll(r => r.body.asString.orDie)
      } yield assertTrue(
        seriesValue(
          scraped,
          "snapshot_poll_total",
          s"""router_id="${rid.value.toString}"""",
          "304",
        ).contains(9300.0),
      )
    },
    test("agent restart (changed agentStartedAt) re-bases with no negative delta") {
      for {
        _          <- cleanDb
        routerRepo <- ZIO.service[RouterRepo]
        svc        <- RouterMetricsService.make(routerRepo)
        (rid, tok) <- newRouter("r-restart")
        routes = RouterMetricsRoutes.routes(new RouterAuthLive(routerRepo), svc)
        genA   = batchJson(
          rid,
          "2026-05-30T09:00:00Z",
          counters = List(MetricCounter("snapshot_poll_total", Map("result" -> "200"), 100)),
        )
        genB   = batchJson(
          rid,
          "2026-05-30T12:00:00Z", // agent restarted → counters reset to 0, now at 5
          counters = List(MetricCounter("snapshot_poll_total", Map("result" -> "200"), 5)),
        )
        _ <- post(routes, tok, genA)
        _       <- post(routes, tok, genB)
        _       <- tickPublisher
        scraped <- scrape.catchAll(r => r.body.asString.orDie)
      } yield
      // 100 (gen A) + 5 (re-based gen B) = 105 — climbed, never went negative.
      assertTrue(
        seriesValue(
          scraped,
          "snapshot_poll_total",
          s"""router_id="${rid.value.toString}"""",
          "200",
        ).contains(105.0),
      )
    },
    test("versionNumber orders versions numerically and rejects anything that is not X.Y.Z") {
      import RouterMetricsServiceLive.versionNumber
      val ascending = List("0.3.9", "0.3.50", "0.4.0", "1.0.0").flatMap(versionNumber)
      assertTrue(
        ascending.size == 4,
        ascending == ascending.sorted,
        versionNumber("0.3.50-dev.abc123") == versionNumber("0.3.50"),
        List("", "unknown", "0.3", "0.3.x").flatMap(versionNumber).isEmpty,
      )
    },
    test("an agent update retires the version the router left: exactly one agent_version reads 1") {
      for {
        _               <- cleanDb
        routerRepo      <- ZIO.service[RouterRepo]
        svc             <- RouterMetricsService.make(routerRepo)
        (rid, tok)      <- newRouter("r-upgrade")
        (peer, peerTok) <- newRouter("r-upgrade-peer")
        routes = RouterMetricsRoutes.routes(new RouterAuthLive(routerRepo), svc)
        // The agent restarts to take an update, so agentStartedAt changes with the version.
        batch  = (id: RouterId, startedAt: String, version: String) =>
          batchJson(
            id,
            startedAt,
            gauges = List(MetricGauge("agent_version", Map("version" -> version), 1)),
            agentVersion = version,
          )
        value  = (body: String, id: RouterId, version: String) =>
          seriesValue(
            body,
            "agent_version",
            s"""router_id="${id.value}"""",
            s"""version="$version"""",
          )
        number = (body: String, id: RouterId) =>
          seriesValue(body, "agent_version_number", s"""router_id="${id.value}"""")
        _      <- post(routes, peerTok, batch(peer, "2026-05-30T09:00:00Z", "0.3.47"))
        _      <- post(routes, tok, batch(rid, "2026-05-30T09:00:00Z", "0.3.47"))
        _      <- post(routes, tok, batch(rid, "2026-05-30T12:00:00Z", "0.3.50"))
        _      <- tickPublisher
        after  <- scrape.catchAll(r => r.body.asString.orDie)
        // A rollback must bring the older series back to 1 and retire the newer one.
        _      <- post(routes, tok, batch(rid, "2026-05-30T13:00:00Z", "0.3.47"))
        _      <- tickPublisher
        rolled <- scrape.catchAll(r => r.body.asString.orDie)
      } yield assertTrue(
        value(after, rid, "0.3.50").contains(1.0),
        // The number orders versions: the upgraded router reads above its peer.
        number(after, rid).contains(3050.0),
        number(after, peer).contains(3047.0),
        number(rolled, rid).contains(3047.0),
        value(after, rid, "0.3.47").contains(0.0),
        // Another router still on the old version is untouched.
        value(after, peer, "0.3.47").contains(1.0),
        value(rolled, rid, "0.3.47").contains(1.0),
        value(rolled, rid, "0.3.50").contains(0.0),
      )
    },
    test("unknown name / forbidden label is dropped and counted in metrics_rejected_total") {
      for {
        _          <- cleanDb
        routerRepo <- ZIO.service[RouterRepo]
        svc        <- RouterMetricsService.make(routerRepo)
        (rid, tok) <- newRouter("r-reject")
        routes = RouterMetricsRoutes.routes(new RouterAuthLive(routerRepo), svc)
        body   = batchJson(
          rid,
          "2026-05-30T09:00:00Z",
          counters = List(
            MetricCounter("totally_made_up_metric", Map.empty, 7),
            MetricCounter("dnsmasq_restarts_total", Map("mac" -> "aa:bb:cc:dd:ee:ff"), 4),
          ),
        )
        resp <- post(routes, tok, body)
        _       <- tickPublisher
        scraped <- scrape.catchAll(r => r.body.asString.orDie)
      } yield assertTrue(resp.status == Status.Ok) &&
        assertTrue(!scraped.contains("totally_made_up_metric")) &&
        assertTrue(!scraped.contains("""mac="aa:bb:cc:dd:ee:ff"""")) &&
        assertTrue(scraped.contains("metrics_rejected_total")) &&
        assertTrue(
          seriesValue(scraped, "metrics_rejected_total", """reason="unknown_name"""")
            .exists(_ >= 1.0),
        )
    },
    // #2736: the metrics push is now the ONLY thing that reports the agent's
    // version. It used to ride the `X-WifiHaven-Agent-Version` header on the
    // REST policy poll, which the websocket-only agent no longer makes — so
    // without this write `routers.agent_version` freezes at whatever a router
    // was running at its last poll and the SPA's Routers page shows a stale
    // version with no error. These two tests are what keep that from
    // regressing silently.
    test("#2736 a metrics batch refreshes routers.agent_version") {
      for {
        _          <- cleanDb
        routerRepo <- ZIO.service[RouterRepo]
        svc        <- RouterMetricsService.make(routerRepo)
        (rid, tok) <- newRouter("r-ver")
        routes = RouterMetricsRoutes.routes(new RouterAuthLive(routerRepo), svc)
        before <- routerRepo.findById(rid)
        resp   <- post(
          routes,
          tok,
          batchJson(rid, "2026-05-30T09:00:00Z", agentVersion = "0.3.32"),
        )
        after  <- routerRepo.findById(rid)
        // The anchor: a freshly enrolled router has no version, so "it is
        // 0.3.32 afterwards" cannot be satisfied by a value that was already
        // there before the batch landed.
      } yield assertTrue(resp.status == Status.Ok) &&
        assertTrue(before.flatMap(_.agentVersion).isEmpty) &&
        assertTrue(after.flatMap(_.agentVersion).contains("0.3.32"))
    },
    test("#2736 the version write does NOT stamp last_seen_at") {
      // The metrics push is the one channel that survives a dead websocket, so
      // it must not feed the liveness signal: if it did, agent_connected_routers
      // would stay green for a fleet that had lost its policy/telemetry
      // transport entirely and C7's fleet-wide outage arm would quietly stop
      // covering the thing it was written for. This is why the write goes
      // through RouterRepo.recordAgentVersion rather than touch.
      //
      // Compares the stored last_seen_at across the request rather than a
      // presence-window count, so the assertion is exact and carries no clock
      // race: `touch` would move the timestamp, `recordAgentVersion` cannot.
      for {
        _          <- cleanDb
        routerRepo <- ZIO.service[RouterRepo]
        svc        <- RouterMetricsService.make(routerRepo)
        (rid, tok) <- newRouter("r-ver-liveness")
        routes = RouterMetricsRoutes.routes(new RouterAuthLive(routerRepo), svc)
        before <- routerRepo.findById(rid)
        resp   <- post(
          routes,
          tok,
          batchJson(rid, "2026-05-30T09:00:00Z", agentVersion = "0.3.32"),
        )
        after  <- routerRepo.findById(rid)
        // ANCHOR: the batch really did land and really did write the version,
        // so "last_seen_at did not move" is not the trivially-true reading of a
        // request that never happened. It also proves last_seen_at was non-null
        // to begin with (newRouter completes enrollment, which stamps it), so
        // the equality below is comparing two real timestamps.
      } yield assertTrue(resp.status == Status.Ok) &&
        assertTrue(after.flatMap(_.agentVersion).contains("0.3.32")) &&
        assertTrue(before.flatMap(_.lastSeenAt).isDefined) &&
        assertTrue(before.flatMap(_.lastSeenAt) == after.flatMap(_.lastSeenAt))
    },
    test("#2736 an empty agentVersion does not blank a known version") {
      for {
        _          <- cleanDb
        routerRepo <- ZIO.service[RouterRepo]
        svc        <- RouterMetricsService.make(routerRepo)
        (rid, tok) <- newRouter("r-ver-empty")
        routes = RouterMetricsRoutes.routes(new RouterAuthLive(routerRepo), svc)
        _     <- post(
          routes,
          tok,
          batchJson(rid, "2026-05-30T09:00:00Z", agentVersion = "0.3.32"),
        )
        // An agent whose VERSION file is missing sends "" (wifihaven-agent
        // passes `agent_version or ""`). That must not erase what we know.
        resp  <- post(
          routes,
          tok,
          batchJson(rid, "2026-05-30T09:00:00Z", agentVersion = ""),
        )
        after <- routerRepo.findById(rid)
      } yield assertTrue(resp.status == Status.Ok) &&
        assertTrue(after.flatMap(_.agentVersion).contains("0.3.32"))
    },
    test("#2897 an apply above 5 s from a new agent lands in its finite bucket, not +Inf") {
      // The agent's buckets used to stop at 5 s, so every over-target apply sat in +Inf and the p95
      // panels clamped to exactly 5 s. With the extended set, a 5.5 s apply must reach the registry
      // in the le=6 bucket (and not le=5), so histogram_quantile resolves it to ~6 s.
      for {
        _          <- cleanDb
        routerRepo <- ZIO.service[RouterRepo]
        svc        <- RouterMetricsService.make(routerRepo)
        (rid, tok) <- newRouter("r-buckets-new")
        routes = RouterMetricsRoutes.routes(new RouterAuthLive(routerRepo), svc)
        ridStr = rid.value.toString
        cum    = List(
          "0.01" -> 0,
          "0.05" -> 0,
          "0.1"  -> 0,
          "0.5"  -> 0,
          "1"    -> 0,
          "2.5"  -> 0,
          "5"    -> 0,
          "6"    -> 1,
          "7"    -> 1,
          "8"    -> 1,
          "10"   -> 1,
          "15"   -> 1,
          "30"   -> 1,
          "60"   -> 1,
          "+Inf" -> 1,
        )
        body   = batchJson(
          rid,
          "2026-05-30T09:00:00Z",
          histograms = List(
            MetricHistogram(
              "ws_push_apply_latency_seconds",
              Map.empty,
              cum.map((le, n) => MetricHistogramBucket(le, n.toDouble)),
              sum = 5.5,
              count = 1,
            ),
          ),
        )
        resp    <- post(routes, tok, body)
        _       <- tickPublisher
        scraped <- scrape.catchAll(r => r.body.asString.orDie)
        m = "ws_push_apply_latency_seconds"
      } yield assertTrue(resp.status == Status.Ok) &&
        assertTrue(bucketCount(scraped, m, ridStr, 5.0).contains(0.0)) &&
        assertTrue(bucketCount(scraped, m, ridStr, 6.0).contains(1.0)) &&
        assertTrue(bucketCount(scraped, m, ridStr, Double.PositiveInfinity).contains(1.0))
    },
    test("#2897 a pre-change agent's old 5 s-top buckets still ingest; overflow stays in +Inf") {
      // Wire contract: an agent built before #2897 still pushes the 0.01..5 bucket set. Ingest must
      // accept it (200, no malformed), and its +Inf overflow (an apply of unknown length > 5 s) must
      // land in the registry's +Inf, not in a finite bucket the old agent never measured — otherwise
      // an old agent's 30 s stall would read as a 6 s apply on the panels.
      for {
        _          <- cleanDb
        routerRepo <- ZIO.service[RouterRepo]
        svc        <- RouterMetricsService.make(routerRepo)
        (rid, tok) <- newRouter("r-buckets-old")
        routes = RouterMetricsRoutes.routes(new RouterAuthLive(routerRepo), svc)
        ridStr = rid.value.toString
        cum    = List(
          "0.01" -> 0,
          "0.05" -> 0,
          "0.1"  -> 0,
          "0.5"  -> 1,
          "1"    -> 1,
          "5"    -> 2,
          "+Inf" -> 5,
        )
        body   = batchJson(
          rid,
          "2026-05-30T09:00:00Z",
          histograms = List(
            MetricHistogram(
              "ws_push_apply_latency_seconds",
              Map.empty,
              cum.map((le, n) => MetricHistogramBucket(le, n.toDouble)),
              sum = 40.0,
              count = 5,
            ),
          ),
        )
        resp    <- post(routes, tok, body)
        _       <- tickPublisher
        scraped <- scrape.catchAll(r => r.body.asString.orDie)
        m = "ws_push_apply_latency_seconds"
      } yield assertTrue(resp.status == Status.Ok) &&
        assertTrue(bucketCount(scraped, m, ridStr, 0.5).contains(1.0)) &&
        assertTrue(bucketCount(scraped, m, ridStr, 5.0).contains(2.0)) &&
        assertTrue(bucketCount(scraped, m, ridStr, 6.0).contains(2.0)) &&
        assertTrue(bucketCount(scraped, m, ridStr, 60.0).contains(2.0)) &&
        assertTrue(bucketCount(scraped, m, ridStr, Double.PositiveInfinity).contains(5.0)) &&
        // The fold reconstructs `_sum` from per-bucket representatives: 0.5 + 5.0 + 3 overflows at
        // the registry's top finite bound + 1 (61). It must stay finite: ZIO appends
        // Double.MaxValue to every Boundaries, and using that as the overflow representative drove
        // `_sum` to +Inf after two overflows, breaking every mean panel for the router.
        assertTrue(
          seriesValue(scraped, s"${m}_sum", s"""router_id="$ridStr"""").contains(188.5),
        )
    },
    test("#2897 RouterDurationBoundaries matches the agent's buckets in the contract fixture") {
      // The bucket set is a cross-language pair (agent DURATION_BUCKETS in metrics.lua, API
      // RouterDurationBoundaries). metrics_spec.lua pins the Lua literal; this pins the Scala side
      // against the fixture the agent's own build_batch generated, so changing either side alone
      // fails CI. ZIO appends Double.MaxValue to every Boundaries, hence the filter.
      val fixture = {
        var cur = Paths.get(sys.props.getOrElse("user.dir", ".")).toAbsolutePath
        while cur != null && !Files.isDirectory(cur.resolve("contract")) do cur = cur.getParent
        cur.resolve("contract/router-to-api/router_metrics_batch.json")
      }
      val batch   = Files.readString(fixture).fromJson[RouterMetricsBatch]
      val agentLe = batch.toOption.toList
        .flatMap(_.histograms)
        .map(_.buckets.map(_.le).filterNot(_ == "+Inf").map(_.toDouble))
        .distinct
      val apiLe   = AppMetrics.RouterDurationBoundaries.values.filter(_ < Double.MaxValue).toList
      assertTrue(batch.isRight) && assertTrue(agentLe == List(apiLe))
    },
  ).provideSomeLayer[TestDatabase.AllRepos & EmbeddedPostgres & Clock](
    wifihaven.api.metrics.MetricsRuntime.prometheus(pollInterval),
  ) @@ TestAspect.sequential
}
