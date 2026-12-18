package wifihaven.api.routes

import wifihaven.api.auth.*
import wifihaven.api.db.*
import wifihaven.api.observability.LogContext
import wifihaven.api.metrics.AppMetrics
import wifihaven.api.policy.*
import wifihaven.shared.*
import wifihaven.shared.types.*
import zio.{Clock as _, *}
import zio.http.*
import zio.json.*

import java.security.SecureRandom
import java.util.{Base64, UUID}

/**
 * Routes agent-facing router endpoints. All routes require the router bearer token except
 * `/register`, which uses a one-time enrollment token. `RouterAuth` lives in
 * [[wifihaven.api.routes.RouterAuth]].
 *
 * #1570: handlers fail with a typed [[ApiError]] mapped centrally by
 * [[ErrorMapper.errorToResponse]]; the [[wifihaven.api.ErrorBoundary]] logs (4xx WARN / 5xx ERROR)
 * + meters each error. Each case reproduces the EXACT status + body the hand-rolled code produced —
 * the OpenWRT agent branches on status only (4xx = drop, 5xx = retry/back-off), so DB failures stay
 * 503 via [[ApiError.Db]]; a malformed enrollment is 401; an unknown blocklist slug is 404.
 * Success-channel responses (the 200 /304 policy/blocklist bodies with ETag headers) are unchanged;
 * the boundary still observes their status.
 */
object RouterRoutes {

  def routes(
      routerRepo: RouterRepo,
      policy: PolicyService,
      routerAuth: RouterAuth,
      blockEventRepo: BlockEventRepo,
      // #2566/#2569/#2322: HMAC secret for the block-page token minted below. The API's existing
      // JWT secret, domain-separated by BlockPageToken — no new secret to provision.
      blockPageSecret: String,
  ): Routes[Any, Response] =
    Routes(
      Method.POST / "api" / "router" / "register"        ->
        handler { (req: Request) =>
          val handle: ZIO[Any, ApiError, Response] = for {
            body <- req.body.asString.orElseFail(ApiError.BadRequest(""))
            rr   <- ZIO
              .fromEither(body.fromJson[RegisterRouterRequest])
              .mapError(ApiError.DecodeFailure(_))
            etHash = PolicyService.hashToken(rr.enrollmentToken.value)
            router <- routerRepo
              .findByEnrollmentTokenHash(etHash)
              .mapError(ApiError.Db(_))
              .flatMap(
                ZIO
                  .fromOption(_)
                  .orElseFail(ApiError.Unauthorized("invalid enrollment token")),
              )
            routerToken = RouterToken.unsafe(newToken("rt_"))
            tokenHash   = PolicyService.hashToken(routerToken.value)
            _ <- routerRepo
              .completeEnrollment(router.id, tokenHash)
              .mapError(ApiError.Db(_))
          } yield Response.json(RegisterRouterResponse(router.id, routerToken).toJson)
          handle.mapError(ErrorMapper.errorToResponse)
        },
      Method.GET / "api" / "router" / "policy"           ->
        handler { (req: Request) =>
          val handle: ZIO[Any, ApiError, Response] = for {
            router <- routerAuth.authenticate(req)
            // #2107: the snapshot is scoped to the router's household (resolved from the token by
            // #2106). WIRE UNCHANGED — household_id never appears on the payload; for a single-
            // household install this is byte-identical to the old global snapshot.
            // #3050: the router's own variant (daily limits lifted when it has them switched off).
            snap   <- policy.snapshotFor(router).mapError(ApiError.Db(_))
            ifNoneMatch  = req
              .header(Header.IfNoneMatch)
              .map(_.renderedValue)
              .orElse(req.url.queryParam("since"))
            // #771: agents post their baked PKG_VERSION on every policy
            // fetch. Optional — legacy agents omit the header and the
            // stored value is preserved via COALESCE.
            agentVersion = req.headers
              .get("X-WifiHaven-Agent-Version")
              .map(_.trim)
              .filter(_.nonEmpty)
            _ <- routerRepo
              .touch(router.id, Some(snap.etag), agentVersion)
              .mapError(ApiError.Db(_))
            notMod = ifNoneMatch.exists(etagWeakEquals(_, snap.etag.value))
            // #481: 200s (etag changed) are diagnostic gold for snapshot-propagation
            // failures — log them at INFO so they survive the default log level.
            // 304s stay at DEBUG to keep the steady-state poll cadence quiet.
            logMsg = s"router policy: router=${router.id} etagIn=${ifNoneMatch.getOrElse("-")} " +
              s"etagOut=${snap.etag.value} notModified=$notMod devices=${snap.devices.size} " +
              s"profiles=${snap.profiles.size}"
            // #602: route + method are already on the MDC via LoggingMiddleware;
            // only attach the per-handler dynamic data here.
            _ <- LogContext.annotateAll(
              LogContext.RouterId -> router.id.toString,
              LogContext.Etag     -> snap.etag.value,
              LogContext.NotMod   -> notMod.toString,
            )(if (notMod) ZIO.logDebug(logMsg) else ZIO.logInfo(logMsg))
            resp =
              if notMod then
                Response
                  .status(Status.NotModified)
                  .addHeader(Header.ETag.Strong(stripQuotes(snap.etag.value)))
              else
                Response
                  .json(snap.toJson)
                  .addHeader(Header.ETag.Strong(stripQuotes(snap.etag.value)))
          } yield resp
          handle.mapError(ErrorMapper.errorToResponse)
        },
      // #2566/#2569/#2322: mint this router's block-page token. The agent fetches it on startup
      // (retrying on its policy tick until it lands) and stamps it onto the HTTP/80 block-page
      // redirect, which is what finally gives the unauthenticated block-page endpoints a household.
      //
      // Router-authenticated like the rest of `/api/router/*`, and the router can only ever mint
      // its OWN token — the id comes from the authenticated record, never from the request.
      Method.GET / "api" / "router" / "block-page-token" ->
        handler { (req: Request) =>
          val handle: ZIO[Any, ApiError, Response] = routerAuth
            .authenticate(req)
            .map { router =>
              Response.json(
                BlockPageTokenResponse(
                  wifihaven.api.auth.BlockPageToken.mint(blockPageSecret, router.id),
                ).toJson,
              )
            }
          handle.mapError(ErrorMapper.errorToResponse)
        },
      Method.GET / "api" / "blocklists" / string("id")   ->
        handler { (id: String, req: Request) =>
          val handle: ZIO[Any, ApiError, Response] = for {
            router <- routerAuth.authenticate(req)
            // Treat malformed slugs (e.g. legacy ".rpz" suffix) the same as
            // "no such blocklist" — 404, not 400. They were a route on a prior
            // version of the API and external callers may still probe them.
            bid    <- ZIO
              .fromEither(BlocklistId.parse(id))
              .orElseFail(ApiError.NotFound(s"unknown blocklist: $id"))
            // #2107: threaded for API symmetry; the blocklist CATALOG is a shared global resource
            // (design §0.2), so content is identical across households — the household does not
            // filter the bytes.
            out    <- policy.renderBlocklist(router.householdId, bid).mapError(ApiError.Db(_))
            resp   <- ZIO
              .fromOption(out)
              .mapBoth(
                _ => ApiError.NotFound(s"unknown blocklist: $id"),
                { case (etag, body) =>
                  val ifNone = req.header(Header.IfNoneMatch).map(_.renderedValue)
                  if ifNone.exists(etagWeakEquals(_, etag.value)) then
                    Response
                      .status(Status.NotModified)
                      .addHeader(Header.ETag.Strong(stripQuotes(etag.value)))
                  else
                    Response(
                      status = Status.Ok,
                      headers = Headers(
                        Header.ContentType(MediaType("text", "plain")),
                        Header.ETag.Strong(stripQuotes(etag.value)),
                      ),
                      body = Body.fromString(body),
                    )
                },
              )
          } yield resp
          handle.mapError(ErrorMapper.errorToResponse)
        },
      Method.POST / "api" / "router" / "decision"        ->
        handler { (req: Request) =>
          val handle: ZIO[Any, ApiError, Response] = for {
            router <- routerAuth.authenticate(req)
            body   <- req.body.asString.orElseFail(ApiError.BadRequest(""))
            dreq   <- ZIO
              .fromEither(body.fromJson[RouterDecisionRequest])
              .mapError(ApiError.DecodeFailure(_))
            result <- policy
              // #2107: scope the per-host decision to the router's household, so a MAC that exists
              // in another household never resolves the other tenant's device/profile row here.
              // #3050/#3064: and honour this router's own settings, as its snapshot does.
              .decideFor(router, dreq.mac.value, dreq.hostname.value)
              .mapError(ApiError.Db(_))
            _      <- ZIO
              .when(result.decision == ConnectionDecision.Block) {
                blockEventRepo
                  .insertBatch(
                    // The decision endpoint is FQDN-only by design (DNS-time decision);
                    // wrap the Hostname in HostId.Fqdn for the tagged-union insert (#391).
                    List(
                      BlockEventInsert(
                        // #2572: the authenticated router, which this handler has held all along
                        // and used to discard. It is the row's only tenancy key.
                        router.id,
                        Some(dreq.mac),
                        HostId.Fqdn(dreq.hostname),
                        BlockReason.fromWire(result.reason),
                      ),
                    ),
                  )
                  .mapError(ApiError.Db(_))
              }
          } yield Response.json(result.toJson)
          handle.mapError(ErrorMapper.errorToResponse)
        },
    )

  // #1641: package-visible so [[AdminDebugRoutes]] (which emits the same router-shape ETag
  // header on `GET /api/admin/snapshot`) can reuse this instead of hand-mirroring a copy.
  // `Header.ETag.Strong` wants the bare token without surrounding quotes; our stored ETag
  // value is the quoted form (`"sha256:..."`), so trim the wrapping quotes before constructing
  // the header. Shared helper, not a "keep in sync" mirror (per AGENTS.md §Single source of
  // truth).
  private[routes] def stripQuotes(s: String): String =
    if s.startsWith("\"") && s.endsWith("\"") then s.drop(1).dropRight(1) else s

  // RFC 7232 §2.3.2: If-None-Match uses weak comparison; W/"x" matches "x".
  // Render weakens our outgoing ETag to W/"..." (#688), so the client echoes
  // back the weakened form, which won't string-equal what we stored.
  private def etagWeakEquals(a: String, b: String): Boolean =
    stripWeakPrefix(a) == stripWeakPrefix(b)

  private def stripWeakPrefix(s: String): String =
    if s.startsWith("W/") then s.drop(2) else s

  private def newToken(prefix: String): String = {
    val bytes = new Array[Byte](32)
    new SecureRandom().nextBytes(bytes)
    prefix + Base64.getUrlEncoder.withoutPadding.encodeToString(bytes)
  }
}

/** Admin-only routes for managing routers (visible in admin UI). */
object AdminRouterRoutes {
  def routes(
      auth: AuthService,
      routerRepo: RouterRepo,
      userRepo: UserRepo,
      entitlements: EntitlementsRepo,
  ): Routes[Any, Response] =
    Routes(
      Method.POST / "api" / "admin" / "routers"                  ->
        handler { (req: Request) =>
          val handle: ZIO[Any, ApiError, Response] = for {
            claims      <- requireAdmin(req, auth)
            // #2106 (multi-tenant, epic #622): bind the new router to the creating admin's
            // household so it inherits tenancy at enrollment. The admin's household rides in the
            // JWT `hh` claim (#2105, now merged); we still round-trip through UserRepo — scoped to
            // that household (#2140: usernames are unique per household only) — so a stale token
            // naming a since-deleted user is a 401 rather than silently minting into `claims.hh`.
            householdId <- userRepo
              .findByUsername(claims.hh, claims.sub)
              .mapError(ApiError.Db(_))
              .someOrFail(ApiError.Unauthorized("unknown admin user"))
              .map(_.householdId)
            body        <- req.body.asString.orElseFail(ApiError.BadRequest(""))
            cr          <- ZIO
              .fromEither(body.fromJson[CreateRouterRequest])
              .mapError(ApiError.DecodeFailure(_))
            _           <- ZIO
              .fail(ApiError.BadRequest("name required"))
              .when(cr.name.trim.isEmpty)
            // #2134 (multi-tenant P5-4, design §6): enforce the household's
            // router-cap entitlement. The cap resolves PER HOUSEHOLD from the
            // `households.router_cap` column via the `Entitlements` accessor —
            // never a global constant (pricing §7) — so household 1 and founding
            // households keep their higher cap purely by the column value, and
            // the count is scoped to this household alone (isolation pin: hh-B's
            // routers never affect hh-A's check). A created-but-not-yet-enrolled
            // router still consumes a slot: `listAllForHousehold` counts it.
            ent         <- entitlements.forHousehold(householdId).mapError(ApiError.Db(_))
            existing    <- routerRepo.listAllForHousehold(householdId).mapError(ApiError.Db(_))
            _           <- ZIO
              .fail(ApiError.Forbidden(s"your plan includes ${ent.routerCap} router(s)"))
              .when(existing.sizeIs >= ent.routerCap)
            enrollmentToken = EnrollmentToken.unsafe(newEnrollmentToken())
            etHash          = PolicyService.hashToken(enrollmentToken.value)
            id <- routerRepo
              // #3064: a new router lets devices with no profile online until they are all
              // assigned (it turns itself off then — `UnassignedDevicesAllowance`).
              .create(cr.name.trim, etHash, householdId, allowUnassignedDevices = true)
              .mapError(ApiError.Db(_))
          } yield Response.json(CreateRouterResponse(id, cr.name.trim, enrollmentToken).toJson)
          handle.mapError(ErrorMapper.errorToResponse)
        },
      Method.GET / "api" / "admin" / "routers"                   ->
        handler { (req: Request) =>
          val handle: ZIO[Any, ApiError, Response] = for {
            claims <- requireAdmin(req, auth)
            // #2108: an admin enumerates only their own household's routers (design §2 gap 4).
            all    <- routerRepo.listAllForHousehold(claims.hh).mapError(ApiError.Db(_))
          } yield Response.json(all.map(toSummary).toJson)
          handle.mapError(ErrorMapper.errorToResponse)
        },
      Method.DELETE / "api" / "admin" / "routers" / string("id") ->
        handler { (id: String, req: Request) =>
          val handle: ZIO[Any, ApiError, Response] = for {
            claims <- requireAdmin(req, auth)
            uid    <- ZIO
              .attempt(RouterId(UUID.fromString(id)))
              .orElseFail(ApiError.BadRequest("bad uuid"))
            // #2108: an admin can only delete a router IN THEIR HOUSEHOLD — 404 otherwise (never
            // leak existence across the tenant boundary).
            _      <- routerRepo
              .findById(uid)
              .mapError(ApiError.Db(_))
              .flatMap(ZIO.fromOption(_).orElseFail(ApiError.NotFound("Router not found")))
              .filterOrFail(_.householdId == claims.hh)(ApiError.NotFound("Router not found"))
            _      <- routerRepo.delete(uid).mapError(ApiError.Db(_))
          } yield Response.ok
          handle.mapError(ErrorMapper.errorToResponse)
        },
    )

  private[routes] def toSummary(r: Router): RouterSummary =
    RouterSummary(
      id = r.id,
      name = r.name,
      enrolled = r.tokenHash.isDefined,
      lastSeenAt = r.lastSeenAt,
      lastEtag = r.lastEtag,
      createdAt = r.createdAt,
      agentVersion = r.agentVersion,
      dailyLimitsApply = r.dailyLimitsApply,
      allowUnassignedDevices = r.allowUnassignedDevices,
    )

  private def newEnrollmentToken(): String = {
    val bytes = new Array[Byte](24)
    new SecureRandom().nextBytes(bytes)
    "et_" + Base64.getUrlEncoder.withoutPadding.encodeToString(bytes)
  }
}

/**
 * #3050: admin-only per-router settings (`PATCH /api/admin/routers/{id}`). Separate from
 * [[AdminRouterRoutes]] because it needs the policy service and the ws registry — toggling a
 * router's settings changes which snapshot variant it is served, and a connected router has to be
 * pushed that variant.
 */
object AdminRouterSettingsRoutes {
  def routes(
      auth: AuthService,
      routerRepo: RouterRepo,
      policy: PolicyService,
      wsRegistry: RouterWsRegistry,
  ): Routes[Any, Response] =
    Routes(
      // #3050/#3064: per-router settings — `dailyLimitsApply` (whether profile daily time limits are
      // enforced on this router; off for e.g. a car travel router) and `allowUnassignedDevices`
      // (whether devices with no profile may get online through it). #3062: `name` renames it.
      Method.PATCH / "api" / "admin" / "routers" / string("id") ->
        handler { (id: String, req: Request) =>
          val handle: ZIO[Any, ApiError, Response] = for {
            claims <- requireAdmin(req, auth)
            uid    <- ZIO
              .attempt(RouterId(UUID.fromString(id)))
              .orElseFail(ApiError.BadRequest("bad uuid"))
            body   <- req.body.asString.orElseFail(ApiError.BadRequest(""))
            upd    <- ZIO
              .fromEither(body.fromJson[UpdateRouterRequest])
              .mapError(ApiError.DecodeFailure(_))
            // #3062: validate before any write, so a bad name leaves every field unchanged.
            newName = upd.name.map(_.trim)
            _      <- ZIO
              .fail(ApiError.BadRequest("name required"))
              .when(newName.exists(_.isEmpty))
            // Same tenancy rule as DELETE: a router outside the admin's household is a 404.
            router <- routerRepo
              .findById(uid)
              .mapError(ApiError.Db(_))
              .flatMap(ZIO.fromOption(_).orElseFail(ApiError.NotFound("Router not found")))
              .filterOrFail(_.householdId == claims.hh)(ApiError.NotFound("Router not found"))
            // deleted between the read above and a write below
            gone = ApiError.NotFound("Router not found")
            // #3062: the name is admin-facing only — not on the router wire, not in any snapshot —
            // so a rename is just the row; nothing to push.
            renamed <- newName match {
              case Some(n) if n != router.name =>
                routerRepo
                  .rename(uid, claims.hh, n)
                  .mapError(ApiError.Db(_))
                  .filterOrFail(identity)(gone)
                  .as(router.copy(name = n))
              case _                           => ZIO.succeed(router)
            }
            r1      <- upd.dailyLimitsApply.filter(_ != router.dailyLimitsApply) match {
              case Some(v) =>
                routerRepo
                  .setDailyLimitsApply(uid, claims.hh, v)
                  .mapError(ApiError.Db(_))
                  .filterOrFail(identity)(gone)
                  .as(renamed.copy(dailyLimitsApply = v))
              case None    => ZIO.succeed(renamed)
            }
            updated <- upd.allowUnassignedDevices.filter(_ != router.allowUnassignedDevices) match {
              case Some(v) =>
                routerRepo
                  .setAllowUnassignedDevices(uid, claims.hh, v)
                  .mapError(ApiError.Db(_))
                  .filterOrFail(identity)(gone)
                  .as(r1.copy(allowUnassignedDevices = v))
              case None    => ZIO.succeed(r1)
            }
            // The household's snapshots do not move — only which variant THIS router is served —
            // so no ETag moves and `invalidate` would push nothing. The REST poll picks the new
            // variant up on its next request (the router is re-read per request); a connected ws
            // router is told here, and pushed its new variant in the background (#3067).
            _       <- ZIO.when(RouterVariant.of(updated) != RouterVariant.of(router))(
              RouterVariantPush.push(policy, wsRegistry, claims.hh, uid, RouterVariant.of(updated)),
            )
          } yield Response.json(AdminRouterRoutes.toSummary(updated).toJson)
          handle.mapError(ErrorMapper.errorToResponse)
        },
    )
}

/**
 * #3050/#3064: tell a connected router its settings changed, and push it its new variant. A push
 * failure is logged, never fatal: the router still gets the next push-on-change and can fall back
 * to the REST poll.
 *
 * #3067: the push runs on its own fiber; the caller waits only for `setVariant`. The push reads
 * `policy.snapshots`, which rebuilds when the cached snapshot is stale (always, right after a
 * device write's `invalidate`), and a build can take longer than an HTTP client waits — on staging
 * during Gate 3b many took over 10s on a saturated pool, and `PUT /api/devices` outlived the
 * client's 60s timeout. zio-http then interrupted the handler, so the push was lost too. Same
 * contract as `PolicyService.invalidate`: the write records the change at once, the build and push
 * happen in the background. `setVariant` stays synchronous so a concurrent push-on-change already
 * sends this router its new variant.
 */
private[routes] object RouterVariantPush {
  def push(
      policy: PolicyService,
      wsRegistry: RouterWsRegistry,
      household: HouseholdId,
      id: RouterId,
      variant: RouterVariant,
  ): UIO[Unit] =
    wsRegistry.setVariant(id, variant) *>
      policy
        .snapshots(household)
        .flatMap(s => wsRegistry.pushPolicyToRouter(id, HouseholdScoped(household, s)))
        .catchAllCause(c =>
          ZIO.logWarningCause(s"router settings: policy push failed router=$id", c),
        )
        .forkDaemon
        .unit
}

/**
 * #3064: a newly enrolled router lets devices with no profile online until every device seen on it
 * has one. When a device's assignment changes (profile set or cleared, sharing turned on or off),
 * check the router that device was last seen on, turn its allowance off if every device seen there
 * is now assigned or shared, and push it its new variant. The allowance is off when this returns;
 * the push runs in the background ([[RouterVariantPush]], #3067).
 *
 * Runs only on an assignment change to a device seen on that router — never on a sighting, a rename
 * or a change to a device seen elsewhere — so a router keeps the allowance until someone assigns a
 * device seen there.
 */
object UnassignedDevicesAllowance {
  def settle(
      routerRepo: RouterRepo,
      deviceRepo: DeviceRepo,
      policy: PolicyService,
      wsRegistry: RouterWsRegistry,
  )(household: HouseholdId, mac: MacAddress): UIO[Unit] =
    deviceRepo
      .lastRouterOf(mac, household)
      .flatMap(ZIO.foreachDiscard(_) { id =>
        routerRepo.closeSettledUnassignedAllowance(id, household).flatMap { closed =>
          ZIO.when(closed)(
            AppMetrics.recordUnassignedAllowance("closed") *>
              ZIO.logInfo(
                s"router settings: every device on router=$id has a profile; " +
                  "no longer allowing unassigned devices",
              ) *>
              routerRepo
                .findById(id)
                .flatMap(r =>
                  ZIO.foreachDiscard(r)(r =>
                    RouterVariantPush.push(policy, wsRegistry, household, id, RouterVariant.of(r)),
                  ),
                ),
          ) *> ZIO.unless(closed)(AppMetrics.recordUnassignedAllowance("not_closed"))
        }
      })
      .catchAllCause(c =>
        AppMetrics.recordUnassignedAllowance("error") *>
          ZIO.logErrorCause(s"unassigned-device allowance check failed household=$household", c),
      )
}
