package photography.adapters.http

import cats.Eq
import cats.effect.{IO, Ref}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import fs2.{Stream, text}
import io.circe.Json
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.http4s.{Header, Headers, HttpApp, MediaType, Method, Request, ServerSentEvent, Status, Uri}
import org.http4s.circe.CirceEntityCodec.*
import org.typelevel.ci.CIString
import photography.domain.album.AlbumId
import photography.domain.editing.*
import photography.domain.layout.SpreadId
import photography.usecases.editing.EditorSessionManager
import photography.usecases.editing.EditorSessionManager.*

import java.util.UUID
import scala.concurrent.duration.*

final class EditorSessionApiSeamIntegrationTest extends CatsEffectSuite:
  private val owner             = new UUID(0L, 1L).toString
  private val tab               = new UUID(0L, 2L).toString
  private val base              = "/api/editor-session"
  private val activeConnection  = EditorConnection(SessionId(new UUID(0L, 10L)), TabId(UUID.fromString(tab)), ConnectionGeneration(new UUID(0L, 11L)))
  private val registeredSession = EditorSession(
    activeConnection.session,
    EditorId(UUID.fromString(owner)),
    "Cosmin",
    0.seconds,
    30.seconds,
    activeConnection.some,
    TargetRevision.initial
  )

  test("should encode registration contention and binding rejection from the session port"):
    val refs   = Refs()
    val routes = buildApi(refs, registration = RegisterResult.CredentialRequired, binding = BindResult.StaleSession)
    val app    = PublicRoutes(routes).orNotFound

    val expectedEvents = Vector(ServerSentEvent(data = """{"code":"stale_session"}""".some, eventType = "session_lost".some))
    for
      _      <- assertErrorResponses(app, Vector(buildRegistrationRequest("Cosmin")), Status.Conflict, code = "credential_required")
      events <- readTypedBindingEvents(app)
    yield assertEquals(events, expectedEvents)

  test("should encode a blocked binding without exposing credentials or acquiring a stream"):
    val blocked = BindResult.Blocked(registeredSession.owner, registeredSession.alias)
    val refs    = Refs()
    val app     = PublicRoutes(buildApi(refs, binding = blocked)).orNotFound

    for
      events     <- readTypedBindingEvents(app)
      bindings   <- refs.bindings.get
      unbindings <- refs.unbindings.get
    yield
      assertEquals(events.flatMap(_.eventType), Vector("tab_blocked"))
      assertEquals(events.flatMap(_.data), Vector(s"""{"ownerId":"$owner","alias":"Cosmin"}"""))
      assertEquals(bindings, Vector(Binding(activeConnection.session, activeConnection.tab)))
      assertEquals(unbindings, Vector.empty)

  test("should reject malformed identity, blank alias and malformed or duplicate private headers"):
    val invalidBodies = Vector(
      Json.obj("editorId" -> Json.fromString("invalid"), "alias"                              -> Json.fromString("Cosmin")),
      Json.obj("editorId" -> Json.fromString("00000000-0000-0000-0000-00000000000A"), "alias" -> Json.fromString("Cosmin")),
      Json.obj("editorId" -> Json.fromString(owner), "alias"                                  -> Json.fromString("  ")),
      Json.obj("editorId" -> Json.fromString(owner), "alias"                                  -> Json.fromInt(1)),
      Json.obj("editorId" -> Json.fromString(owner)),
      Json.obj("editorId" -> Json.fromString(owner), "alias"                                  -> Json.fromString("Cosmin"), "extra" -> Json.True)
    )
    val duplicateSessionHeaders = Headers(
      Header.Raw(CIString("X-Editor-Session"), owner),
      Header.Raw(CIString("X-Editor-Session"), owner)
    )

    val malformedJsonRequest = Request[IO](Method.POST, Uri.unsafeFromString(base))
      .withBodyStream(Stream.emit("{").covary[IO].through(text.utf8.encode)).putHeaders("Content-Type" -> "application/json")
    val invalidRegistrations = invalidBodies.map(body => Request[IO](Method.POST, Uri.unsafeFromString(base)).withEntity(body))
    val invalidSessions      = Vector(
      buildRegistrationRequest("Cosmin").putHeaders("X-Editor-Session" -> "invalid"),
      buildRegistrationRequest("Cosmin").withHeaders(duplicateSessionHeaders)
    )
    val missingSession = Request[IO](uri = Uri.unsafeFromString(s"$base/events"))
    val refs           = Refs()
    val app            = PublicRoutes(buildApi(refs)).orNotFound

    for
      _             <- assertErrorResponses(app, invalidRegistrations :+ malformedJsonRequest, Status.BadRequest, code = "invalid_registration")
      _             <- assertErrorResponses(app, invalidSessions, Status.BadRequest, code = "invalid_credentials")
      _             <- assertErrorResponses(app, Vector(missingSession), Status.BadRequest, code = "missing_credentials")
      registrations <- refs.registrations.get
      bindings      <- refs.bindings.get
    yield
      assertEquals(registrations, Vector.empty)
      assertEquals(bindings, Vector.empty)

  Vector(
    Failure.StaleSession       -> "stale_session",
    Failure.ObsoleteConnection -> "obsolete_connection",
    Failure.StaleTransition    -> "stale_transition",
    Failure.StaleGrant         -> "stale_grant"
  ).foreach { case (failure, code) =>
    test(s"should preserve $failure across session and target requests and stream loss"):
      TestControl.executeEmbed {
        val routes = buildApi(
          Refs(),
          sessionRead = ReadResult.Rejected(failure),
          heartbeat = HeartbeatResult.Rejected(failure),
          renameResult = RenameResult.Rejected(failure),
          unbinding = UnbindResult.Rejected(failure),
          ownershipChanges = Stream.emit(OwnershipChangeResult.Rejected(failure)),
          selection = SelectResult.Rejected(failure),
          targetRead = ReadTargetResult.Rejected(failure),
          renewal = RenewTargetResult.Rejected(failure),
          releaseResult = ReleaseResult.Rejected(failure)
        )
        val app      = PublicRoutes(routes).orNotFound
        val requests = Vector(
          buildConnectedRequest(Method.GET, suffix = ""),
          buildConnectedRequest(Method.POST, "/heartbeat"),
          buildRenameRequest("Mara"),
          buildConnectedRequest(Method.DELETE, "/binding"),
          buildConnectedRequest(Method.GET, "/target"),
          buildConnectedRequest(Method.PUT, "/target").withEntity(encodeSelection("cover", revision = "0")),
          buildGrantRequest(Method.POST),
          buildGrantRequest(Method.DELETE).withEntity(Json.obj("revision" -> Json.fromString("0")))
        )

        for
          events <- readTypedBindingEvents(app)
          _      <- assertErrorResponses(app, requests, Status.Conflict, code)
        yield
          val expected = Json.obj("code" -> Json.fromString(code))
          assertEquals(events, Vector(boundEvent, ServerSentEvent(data = expected.noSpaces.some, eventType = "session_lost".some)))
      }
  }

  test("should translate requests and scope exact-generation cleanup through the substituted session port"):
    TestControl.executeEmbed {
      val refs           = Refs()
      val renameResult   = RenameResult.Renamed(registeredSession.copy(alias = "Mara"))
      val app            = PublicRoutes(buildApi(refs, renameResult = renameResult)).orNotFound
      val registration   = buildRegistrationRequest("Cosmin").putHeaders("X-Editor-Session" -> registeredSession.id.value.toString)
      val invalidAliases = Vector(
        buildRenameRequest(" "),
        buildRenameRequest("Mara").withEntity(Json.obj("alias" -> Json.fromInt(1))),
        buildRenameRequest("Mara").withEntity(Json.obj("extra" -> Json.True))
      )

      for
        registered           <- app.run(registration)
        registeredBody       <- registered.as[Json]
        response             <- app.run(buildBindingRequest(registeredSession.id, tab))
        before               <- refs.bindings.get
        events               <- response.body.through(ServerSentEvent.decoder[IO]).take(3).compile.toVector
        elapsed              <- IO.monotonic
        read                 <- app.run(buildConnectedRequest(Method.GET, suffix = ""))
        heartbeat            <- app.run(buildConnectedRequest(Method.POST, "/heartbeat"))
        renamed              <- app.run(buildRenameRequest("Mara"))
        renamedBody          <- renamed.as[Json]
        invalidAliasStatuses <- invalidAliases.traverse(request => app.run(request).map(_.status))
        departure            <- app.run(buildConnectedRequest(Method.DELETE, "/binding"))
        departureBody        <- departure.as[Json]
        registrations        <- refs.registrations.get
        bindings             <- refs.bindings.get
        heartbeats           <- refs.heartbeats.get
        aliases              <- refs.renames.get
        unbindings           <- refs.unbindings.get
      yield
        assertEquals(registered.status, Status.Ok)
        assertEquals(before, Vector.empty)
        assertEquals(registrations, Vector(Registration(registeredSession.owner, registeredSession.alias, registeredSession.id.some)))
        assertEquals(bindings, Vector(Binding(registeredSession.id, activeConnection.tab)))
        assertEquals(heartbeats, Vector(activeConnection))
        assertEquals(aliases, Vector(Rename(activeConnection, alias = "Mara")))
        assertEquals(unbindings, Vector(activeConnection, activeConnection))
        assertEquals(read.status, Status.Ok)
        assertEquals(heartbeat.status, Status.Ok)
        assertEquals(renamed.status, Status.Ok)
        assertEquals(renamedBody, registeredBody.deepMerge(Json.obj("alias" -> Json.fromString("Mara"))))
        assertEquals(renamed.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
        assertEquals(invalidAliasStatuses, Vector.fill(3)(Status.BadRequest))
        assertEquals(departure.status, Status.Ok)
        assertEquals(departureBody, Json.obj("released" -> Json.True))
        assertEquals(departure.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
        assertEquals(elapsed, 1.second)
        assertEquals(response.contentType.map(_.mediaType), MediaType.`text/event-stream`.some)
        assertEquals(response.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
        assertEquals(response.headers.get(CIString("X-Accel-Buffering")).map(_.head.value), "no".some)
        val expectedEvents = Vector(
          boundEvent,
          ServerSentEvent(data = "{}".some, eventType = "ownership_changed".some),
          ServerSentEvent(comment = "heartbeat".some)
        )
        assertEquals(events, expectedEvents)
    }

  private def grant         = GrantId(new UUID(0L, 4L))
  private def blockingOwner = EditorId(new UUID(0L, 5L))
  private def targetId      = new UUID(0L, 6L)

  List(
    ("spread", EditingTarget.Spread(SpreadId(targetId))),
    ("cover", EditingTarget.Cover(AlbumId(targetId)))
  ).foreach { case (kind, target) =>
    test(s"should carry exact credentials and $kind identity across target selection, reconciliation, renewal and release"):
      val lock                = EditingLock(target, activeConnection.session, grant, 30.seconds)
      val revision            = TargetRevision.initial.next
      val expectedTargetState = Json.obj(
        "revision" -> Json.fromString("1"),
        "grant"    -> encodeGrant(kind, grant.value, remainingMillis = 30000L)
      )
      val releaseRequest = buildGrantRequest(Method.DELETE)
        .withEntity(Json.obj("revision" -> Json.fromString("1")))

      TestControl.executeEmbed {
        val refs   = Refs()
        val routes = buildApi(
          refs,
          selection = SelectResult.Owned(lock, revision),
          targetRead = ReadTargetResult.Current(revision, lock.some),
          renewal = RenewTargetResult.Renewed(lock),
          releaseResult = ReleaseResult.Released(revision.next)
        )
        val app = PublicRoutes(routes).orNotFound

        for
          selectionResponse <- app.run(buildTargetRequest(Method.PUT).withEntity(encodeSelection(kind, revision = "0")))
          selectedTarget    <- selectionResponse.as[Json]
          readResponse      <- app.run(buildTargetRequest(Method.GET))
          currentTarget     <- readResponse.as[Json]
          renewalResponse   <- app.run(buildGrantRequest(Method.POST))
          renewedGrant      <- renewalResponse.as[Json]
          releaseResponse   <- app.run(releaseRequest)
          releasedTarget    <- releaseResponse.as[Json]
          selections        <- refs.selections.get
          renewals          <- refs.renewals.get
          releases          <- refs.releases.get
        yield
          val targetOperationStatuses = Vector(selectionResponse.status, readResponse.status, renewalResponse.status, releaseResponse.status)
          assertEquals(targetOperationStatuses, Vector.fill(4)(Status.Ok))
          assertEquals(selectedTarget, expectedTargetState)
          assertEquals(currentTarget, expectedTargetState)
          assertEquals(renewedGrant, encodeGrant(kind, grant.value, remainingMillis = 30000L))
          assertEquals(releasedTarget, Json.obj("revision" -> Json.fromString("2")))
          assertEquals(selections, Vector(Selection(activeConnection, TargetRevision.initial, target)))
          assertEquals(renewals, Vector(Renewal(activeConnection, grant)))
          assertEquals(releases, Vector(Release(activeConnection, revision, grant)))
          assertEquals(selectionResponse.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
      }
  }

  test("should expose public contention and the advanced transition without another owner's private grant"):
    val revision = TargetRevision.initial.next
    TestControl.executeEmbed {
      val refs   = Refs()
      val routes = buildApi(
        refs,
        selection = SelectResult.Blocked(blockingOwner, alias = "Other browser", 12.seconds, revision),
        targetRead = ReadTargetResult.Current(revision, maybeLock = None)
      )
      val app = PublicRoutes(routes).orNotFound

      for
        selectionResponse <- app.run(buildTargetRequest(Method.PUT).withEntity(encodeSelection("spread", revision = "0")))
        selectionConflict <- selectionResponse.as[Json]
        readResponse      <- app.run(buildTargetRequest(Method.GET))
        currentTarget     <- readResponse.as[Json]
      yield
        assertEquals(selectionResponse.status, Status.Conflict)
        val expectedConflict = Json.obj(
          "code"            -> Json.fromString("target_locked"),
          "ownerId"         -> Json.fromString(blockingOwner.value.toString),
          "alias"           -> Json.fromString("Other browser"),
          "remainingMillis" -> Json.fromLong(12000L),
          "revision"        -> Json.fromString("1")
        )
        assertEquals(selectionConflict, expectedConflict)
        assertEquals(currentTarget, Json.obj("revision" -> Json.fromString("1"), "grant" -> Json.Null))
    }

  test("should reject invalid target representations and noncanonical or missing credentials before calling authority"):
    val invalidBodies = Vector(
      encodeSelection("unknown", revision = "0"),
      encodeSelection("spread", revision = "-1"),
      encodeSelection("spread", revision = "01"),
      encodeSelection("spread", revision = "+1"),
      encodeSelection("spread", revision = "1.0"),
      encodeSelection("spread", revision = ""),
      Json.obj("revision" -> Json.fromInt(0), "target" -> Json.obj("kind" -> Json.fromString("cover"), "id" -> Json.fromString(targetId.toString))),
      encodeSelection("spread", revision = "0").deepMerge(Json.obj("extra" -> Json.True)),
      encodeSelection("spread", revision = "0").deepMerge(Json.obj("target" -> Json.obj("extra" -> Json.True))),
      encodeSelection("spread", revision = "0").deepMerge(Json.obj("target" -> Json.obj("id" -> Json.fromString("invalid")))),
      Json.obj("revision" -> Json.fromString("0"))
    )
    val malformedSelection = buildTargetRequest(Method.PUT).withBodyStream(Stream.emit("{").covary[IO].through(text.utf8.encode))
      .putHeaders("Content-Type" -> "application/json")
    val invalidRelease = buildGrantRequest(Method.DELETE)
      .withEntity(Json.obj("revision" -> Json.fromString("0"), "extra" -> Json.True))
    val invalidSelections  = invalidBodies.map(body => buildTargetRequest(Method.PUT).withEntity(body))
    val invalidTargets     = invalidSelections :+ malformedSelection :+ invalidRelease
    val missingCredentials = Vector(Request[IO](uri = Uri.unsafeFromString(s"$base/target")), buildTargetRequest(Method.POST))
    val invalidCredentials = Vector(
      buildTargetRequest(Method.GET).putHeaders("X-Editor-Generation" -> "invalid"),
      buildTargetRequest(Method.POST).putHeaders("X-Editor-Grant"     -> "invalid")
    )

    val refs = Refs()
    val app  = PublicRoutes(buildApi(refs)).orNotFound

    for
      _          <- assertErrorResponses(app, invalidTargets, Status.BadRequest, code = "invalid_target_request")
      _          <- assertErrorResponses(app, missingCredentials, Status.BadRequest, code = "missing_credentials")
      _          <- assertErrorResponses(app, invalidCredentials, Status.BadRequest, code = "invalid_credentials")
      selections <- refs.selections.get
      renewals   <- refs.renewals.get
      releases   <- refs.releases.get
    yield
      assertEquals(selections, Vector.empty)
      assertEquals(renewals, Vector.empty)
      assertEquals(releases, Vector.empty)

  test("should preserve unbounded revisions and report elapsed leases as zero rather than exposing backend deadlines"):
    val decimal = "1234567890123456789012345678901234567890"
    val target  = EditingTarget.Cover(AlbumId(targetId))
    val lock    = EditingLock(target, activeConnection.session, grant, 1.second)

    TestControl.executeEmbed {
      val refs = Refs()
      TargetRevision.from(BigInt(decimal)).liftTo[IO](new AssertionError("Expected valid revision")).flatMap { revision =>
        val app = PublicRoutes(buildApi(refs, selection = SelectResult.Owned(lock, revision.next))).orNotFound

        for
          _                 <- IO.sleep(2.seconds)
          selectionResponse <- app.run(buildTargetRequest(Method.PUT).withEntity(encodeSelection("cover", revision = decimal)))
          selectedTarget    <- selectionResponse.as[Json]
          selections        <- refs.selections.get
        yield
          assertEquals(selectionResponse.status, Status.Ok)
          val expectedTargetState = Json.obj(
            "revision" -> Json.fromString((BigInt(decimal) + 1).toString),
            "grant"    -> encodeGrant("cover", grant.value, remainingMillis = 0L)
          )
          assertEquals(selectedTarget, expectedTargetState)
          assertEquals(selections, Vector(Selection(activeConnection, revision, target)))
      }
    }

  final private case class Registration(owner: EditorId, alias: EditorAlias, maybeSession: Option[SessionId])
  final private case class Binding(session: SessionId, tab: TabId)
  final private case class Rename(connection: EditorConnection, alias: EditorAlias)
  final private case class Selection(connection: EditorConnection, revision: TargetRevision, target: EditingTarget)
  final private case class Renewal(connection: EditorConnection, grant: GrantId)
  final private case class Release(connection: EditorConnection, revision: TargetRevision, grant: GrantId)

  private def assertErrorResponses(app: HttpApp[IO], requests: Vector[Request[IO]], status: Status, code: String) =
    val expected = Json.obj("code" -> Json.fromString(code))
    requests.traverse_ { request =>
      for
        response <- app.run(request)
        body     <- response.as[Json]
      yield
        assertEquals(response.status, status)
        assertEquals(body, expected)
        assertEquals(response.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
    }

  private def buildRegistrationRequest(alias: String) =
    Request[IO](Method.POST, Uri.unsafeFromString(base))
      .withEntity(Json.obj("editorId" -> Json.fromString(owner), "alias" -> Json.fromString(alias)))

  private def buildBindingRequest(session: SessionId, tabId: String) =
    Request[IO](uri = Uri.unsafeFromString(s"$base/events"))
      .putHeaders("X-Editor-Session" -> session.value.toString, "X-Editor-Tab" -> tabId)

  private def buildConnectedRequest(method: Method, suffix: String) =
    Request[IO](method, Uri.unsafeFromString(base + suffix)).putHeaders(
      "X-Editor-Session"    -> activeConnection.session.value.toString,
      "X-Editor-Tab"        -> activeConnection.tab.value.toString,
      "X-Editor-Generation" -> activeConnection.generation.value.toString
    )

  private def buildRenameRequest(alias: String) =
    buildConnectedRequest(Method.PATCH, suffix = "").withEntity(Json.obj("alias" -> Json.fromString(alias)))

  private def readTypedBindingEvents(app: HttpApp[IO]) =
    val request = buildBindingRequest(registeredSession.id, tab)
    app.run(request).flatMap(_.body.through(ServerSentEvent.decoder[IO]).filter(_.eventType.nonEmpty).compile.toVector)

  private def boundEvent =
    val connection = Json.obj(
      "sessionId"  -> Json.fromString(activeConnection.session.value.toString),
      "tabId"      -> Json.fromString(tab),
      "generation" -> Json.fromString(activeConnection.generation.value.toString)
    )
    ServerSentEvent(data = connection.noSpaces.some, eventType = "bound".some)

  private def encodeSelection(kind: String, revision: String) = Json.obj(
    "revision" -> Json.fromString(revision),
    "target"   -> Json.obj("kind" -> Json.fromString(kind), "id" -> Json.fromString(targetId.toString))
  )

  private def encodeGrant(kind: String, credential: UUID, remainingMillis: Long) = Json.obj(
    "target"          -> Json.obj("kind" -> Json.fromString(kind), "id" -> Json.fromString(targetId.toString)),
    "grantId"         -> Json.fromString(credential.toString),
    "remainingMillis" -> Json.fromLong(remainingMillis)
  )

  private def buildTargetRequest(method: Method) = buildConnectedRequest(method, "/target")

  private def buildGrantRequest(method: Method) = buildTargetRequest(method).putHeaders("X-Editor-Grant" -> grant.value.toString)

  final private case class Refs():
    val registrations: Ref[IO, Vector[Registration]]  = Ref.unsafe(Vector.empty)
    val bindings: Ref[IO, Vector[Binding]]            = Ref.unsafe(Vector.empty)
    val heartbeats: Ref[IO, Vector[EditorConnection]] = Ref.unsafe(Vector.empty)
    val renames: Ref[IO, Vector[Rename]]              = Ref.unsafe(Vector.empty)
    val unbindings: Ref[IO, Vector[EditorConnection]] = Ref.unsafe(Vector.empty)
    val selections: Ref[IO, Vector[Selection]]        = Ref.unsafe(Vector.empty)
    val renewals: Ref[IO, Vector[Renewal]]            = Ref.unsafe(Vector.empty)
    val releases: Ref[IO, Vector[Release]]            = Ref.unsafe(Vector.empty)

  private def rejectUnexpectedSessionOperation[A] = new AssertionError("Unexpected session operation").raiseError[IO, A]

  private given Eq[EditorConnection] = Eq.fromUniversalEquals

  private def buildApi(
      refs: Refs,
      registration: RegisterResult = RegisterResult.Ready(registeredSession),
      binding: BindResult = BindResult.Active(activeConnection),
      sessionRead: ReadResult = ReadResult.Current(registeredSession),
      heartbeat: HeartbeatResult = HeartbeatResult.Alive(registeredSession),
      renameResult: RenameResult | AssertionError = new AssertionError("Unexpected session operation"),
      unbinding: UnbindResult = UnbindResult.Released,
      ownershipChanges: Stream[IO, OwnershipChangeResult] = Stream.emit(OwnershipChangeResult.Changed) ++ Stream.never[IO],
      selection: SelectResult | AssertionError = new AssertionError("Unexpected session operation"),
      targetRead: ReadTargetResult | AssertionError = new AssertionError("Unexpected session operation"),
      renewal: RenewTargetResult | AssertionError = new AssertionError("Unexpected session operation"),
      releaseResult: ReleaseResult | AssertionError = new AssertionError("Unexpected session operation")
  ) =
    val sessions = new EditorSessionManager[IO]:
      override def rename(connection: EditorConnection, alias: EditorAlias): IO[RenameResult] =
        refs.renames.update(_ :+ Rename(connection, alias)) >> {
          renameResult match
            case value: RenameResult   => value.pure[IO]
            case error: AssertionError => error.raiseError[IO, RenameResult]
        }
      override def authorizeConnection(connection: EditorConnection): IO[ConnectionAuthorizationResult] =
        new AssertionError("Unexpected connection admission").raiseError[IO, ConnectionAuthorizationResult]
      override def register(owner: EditorId, alias: EditorAlias, maybeSession: Option[SessionId]): IO[RegisterResult] =
        refs.registrations.update(_ :+ Registration(owner, alias, maybeSession)).as(registration)
      override def bind(session: SessionId, tab: TabId): IO[BindResult] =
        refs.bindings.update(_ :+ Binding(session, tab)).as(binding)
      override def unbind(connection: EditorConnection): IO[UnbindResult] =
        refs.unbindings.update(_ :+ connection).as(unbinding)
      override def recordHeartbeat(connection: EditorConnection): IO[HeartbeatResult] =
        refs.heartbeats.update(_ :+ connection).as(heartbeat)
      override def read(connection: EditorConnection): IO[ReadResult] =
        if connection === activeConnection then sessionRead.pure[IO] else rejectUnexpectedSessionOperation
      override def subscribeToOwnershipChanges(connection: EditorConnection): Stream[IO, OwnershipChangeResult] =
        if connection === activeConnection then ownershipChanges else Stream.eval(rejectUnexpectedSessionOperation[OwnershipChangeResult])
      override def select(connection: EditorConnection, revision: TargetRevision, target: EditingTarget): IO[SelectResult] =
        refs.selections.update(_ :+ Selection(connection, revision, target)) >> {
          selection match
            case value: SelectResult   => value.pure[IO]
            case error: AssertionError => error.raiseError[IO, SelectResult]
        }
      override def release(connection: EditorConnection, revision: TargetRevision, grant: GrantId): IO[ReleaseResult] =
        refs.releases.update(_ :+ Release(connection, revision, grant)) >> {
          releaseResult match
            case value: ReleaseResult  => value.pure[IO]
            case error: AssertionError => error.raiseError[IO, ReleaseResult]
        }
      override def renewTarget(connection: EditorConnection, grant: GrantId): IO[RenewTargetResult] =
        refs.renewals.update(_ :+ Renewal(connection, grant)) >> {
          renewal match
            case value: RenewTargetResult => value.pure[IO]
            case error: AssertionError    => error.raiseError[IO, RenewTargetResult]
        }
      override def readTarget(connection: EditorConnection): IO[ReadTargetResult] =
        if connection === activeConnection then
          targetRead match
            case value: ReadTargetResult => value.pure[IO]
            case error: AssertionError   => error.raiseError[IO, ReadTargetResult]
        else rejectUnexpectedSessionOperation
      override def authorizeTarget(connection: EditorConnection, target: EditingTarget, grant: GrantId): IO[AuthorizationResult] =
        new AssertionError("Unexpected target admission").raiseError[IO, AuthorizationResult]
      override def authorizeAffected(
          connection: EditorConnection,
          targets: Set[EditingTarget],
          maybeGrant: Option[GrantId]
      ): IO[AuthorizationResult] = new AssertionError("Unexpected shared admission").raiseError[IO, AuthorizationResult]
    EditorSessionApi.make(sessions)
