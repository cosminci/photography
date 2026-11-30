package photography.adapters.http

import cats.effect.{IO, Ref}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import fs2.{Stream, text}
import io.circe.Json
import io.circe.jawn.parse
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.http4s.{Header, Headers, HttpApp, MediaType, Method, Request, ServerSentEvent, Status, Uri}
import org.http4s.circe.CirceEntityCodec.*
import org.typelevel.ci.CIString
import photography.domain.editing.*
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
    val refs    = Refs()
    val service = buildService(refs, registeredSession, RegisterResult.CredentialRequired, BindResult.StaleSession)
    val app     = PublicRoutes(EditorSessionApi.make(service)).orNotFound

    for
      registrationResponse <- app.run(buildRegistrationRequest("Cosmin"))
      registrationError    <- registrationResponse.as[Json]
      bindingResponse      <- app.run(buildBindingRequest(activeConnection.session, tab))
      events               <- bindingResponse.body.through(ServerSentEvent.decoder[IO]).compile.toVector
    yield
      assertEquals(registrationResponse.status, Status.Conflict)
      assertEquals(registrationError, Json.obj("code" -> Json.fromString("credential_required")))
      val typedEvents    = events.filter(_.eventType.nonEmpty)
      val expectedEvents = Vector(ServerSentEvent(data = """{"code":"stale_session"}""".some, eventType = "session_lost".some))
      assertEquals(typedEvents, expectedEvents)

  test("should encode a blocked binding without exposing credentials or acquiring a stream"):
    val registration = RegisterResult.Ready(registeredSession)
    val blocked      = BindResult.Blocked(registeredSession.owner, registeredSession.alias)
    val refs         = Refs()
    val service      = buildService(refs, registeredSession, registration, blocked)

    for
      bindingResponse <- PublicRoutes(EditorSessionApi.make(service)).orNotFound.run(buildBindingRequest(activeConnection.session, tab))
      events          <- bindingResponse.body.through(ServerSentEvent.decoder[IO]).compile.toVector
      calls           <- refs.calls.get
    yield
      assertEquals(events.flatMap(_.eventType), Vector("tab_blocked"))
      assertEquals(events.flatMap(_.data), Vector(s"""{"ownerId":"$owner","alias":"Cosmin"}"""))
      assertEquals(calls.bindings, Vector((activeConnection.session, activeConnection.tab)))
      assertEquals(calls.reads, Vector.empty)
      assertEquals(calls.releases, Vector.empty)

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
    def submitInvalidRegistrations(app: HttpApp[IO]) =
      invalidBodies.traverse { body =>
        val request = Request[IO](Method.POST, Uri.unsafeFromString(base)).withEntity(body)
        app.run(request).flatMap: response =>
          response.as[Json].tupleLeft(response.status)
      }

    buildManager.flatMap: manager =>
      val app = PublicRoutes(EditorSessionApi.make(manager)).orNotFound

      for
        invalidRegistrations     <- submitInvalidRegistrations(app)
        invalidSessionResponse   <- app.run(buildRegistrationRequest("Cosmin").putHeaders("X-Editor-Session" -> "invalid"))
        invalidSessionError      <- invalidSessionResponse.as[Json]
        malformedJsonResponse    <- app.run(malformedJsonRequest)
        missingSessionResponse   <- app.run(Request[IO](uri = Uri.unsafeFromString(s"$base/events")))
        malformedJsonError       <- malformedJsonResponse.as[Json]
        missingSessionError      <- missingSessionResponse.as[Json]
        duplicateSessionResponse <- app.run(buildRegistrationRequest("Cosmin").withHeaders(duplicateSessionHeaders))
        duplicateSessionError    <- duplicateSessionResponse.as[Json]
      yield
        val invalidRegistration = Json.obj("code" -> Json.fromString("invalid_registration"))
        val invalidCredentials  = Json.obj("code" -> Json.fromString("invalid_credentials"))
        assertEquals(invalidRegistrations, Vector.fill(invalidBodies.size)((Status.BadRequest, invalidRegistration)))
        assertEquals(invalidSessionResponse.status, Status.BadRequest)
        assertEquals(invalidSessionError, invalidCredentials)
        assertEquals(malformedJsonResponse.status, Status.BadRequest)
        assertEquals(malformedJsonError, Json.obj("code" -> Json.fromString("invalid_registration")))
        assertEquals(missingSessionResponse.status, Status.BadRequest)
        assertEquals(missingSessionError, Json.obj("code" -> Json.fromString("missing_credentials")))
        assertEquals(missingSessionResponse.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
        assertEquals(duplicateSessionResponse.status, Status.BadRequest)
        assertEquals(duplicateSessionError, invalidCredentials)

  Vector(
    Failure.StaleSession       -> "stale_session",
    Failure.ObsoleteConnection -> "obsolete_connection",
    Failure.StaleTransition    -> "stale_transition",
    Failure.StaleGrant         -> "stale_grant"
  ).foreach { case (failure, code) =>
    test(s"should preserve $failure from the session port in readback, heartbeat and stream loss"):
      TestControl.executeEmbed {
        buildManager.flatMap: manager =>
          registerSession(manager).flatMap: session =>
            val service = buildRejectingSessionManager(manager, failure)
            val app     = PublicRoutes(EditorSessionApi.make(service)).orNotFound

            for
              bindingResponse <- app.run(buildBindingRequest(session.id, tab))
              events          <- bindingResponse.body.through(ServerSentEvent.decoder[IO]).compile.toVector
              bound     <- events.flatMap(_.data).headOption.toRight[Throwable](new AssertionError("Missing bound event")).flatMap(parse).liftTo[IO]
              read      <- app.run(buildConnectedRequest(Method.GET, suffix = "", bound))
              readBody  <- read.as[Json]
              heartbeat <- app.run(buildConnectedRequest(Method.POST, "/heartbeat", bound))
              heartbeatBody <- heartbeat.as[Json]
              rename     <- app.run(buildConnectedRequest(Method.PATCH, suffix = "", bound).withEntity(Json.obj("alias" -> Json.fromString("Mara"))))
              renameBody <- rename.as[Json]
              departure  <- app.run(buildConnectedRequest(Method.DELETE, "/binding", bound))
              departureBody <- departure.as[Json]
            yield
              val expected = Json.obj("code" -> Json.fromString(code))
              assertEquals(read.status, Status.Conflict)
              assertEquals(readBody, expected)
              assertEquals(heartbeat.status, Status.Conflict)
              assertEquals(heartbeatBody, expected)
              assertEquals(rename.status, Status.Conflict)
              assertEquals(renameBody, expected)
              assertEquals(departure.status, Status.Conflict)
              assertEquals(departureBody, expected)
              assertEquals(events.flatMap(_.eventType), Vector("bound", "session_lost"))
              assertEquals(events.flatMap(_.data).lastOption, expected.noSpaces.some)
      }
  }

  test("should translate requests and scope exact-generation cleanup through the substituted session port"):
    TestControl.executeEmbed {
      val sessionId  = SessionId(new UUID(0L, 10L))
      val connection = EditorConnection(sessionId, TabId(UUID.fromString(tab)), ConnectionGeneration(new UUID(0L, 11L)))
      val session    =
        EditorSession(sessionId, EditorId(UUID.fromString(owner)), alias = "Cosmin", 0.seconds, 30.seconds, connection.some, TargetRevision.initial)
      val binding = Json.obj(
        "sessionId"  -> Json.fromString(sessionId.value.toString),
        "tabId"      -> Json.fromString(tab),
        "generation" -> Json.fromString(connection.generation.value.toString)
      )
      val registration                           = RegisterResult.Ready(session)
      val activeBinding                          = BindResult.Active(connection)
      def submitInvalidAliases(app: HttpApp[IO]) =
        Vector(Json.obj("alias" -> Json.fromString(" ")), Json.obj("alias" -> Json.fromInt(1)), Json.obj("extra" -> Json.True)).traverse { body =>
          app.run(buildConnectedRequest(Method.PATCH, suffix = "", binding).withEntity(body)).map(_.status)
        }

      val refs = Refs()
      val app  = PublicRoutes(EditorSessionApi.make(buildService(refs, session, registration, activeBinding))).orNotFound

      for
        registered     <- app.run(buildRegistrationRequest("Cosmin").putHeaders("X-Editor-Session" -> sessionId.value.toString))
        registeredBody <- registered.as[Json]
        response       <- app.run(buildBindingRequest(sessionId, tab))
        before         <- refs.calls.get
        events         <- response.body.through(ServerSentEvent.decoder[IO]).take(3).compile.toVector
        elapsed        <- IO.monotonic
        read           <- app.run(buildConnectedRequest(Method.GET, suffix = "", binding))
        heartbeat      <- app.run(buildConnectedRequest(Method.POST, "/heartbeat", binding))
        renamed        <- app.run(buildConnectedRequest(Method.PATCH, suffix = "", binding).withEntity(Json.obj("alias" -> Json.fromString("Mara"))))
        renamedBody    <- renamed.as[Json]
        invalidAliasStatuses <- submitInvalidAliases(app)
        departure            <- app.run(buildConnectedRequest(Method.DELETE, "/binding", binding))
        departureBody        <- departure.as[Json]
        after                <- refs.calls.get
      yield
        val expectedBefore = Calls(Vector((session.owner, session.alias, sessionId.some)), Vector.empty, Vector.empty, Vector.empty, Vector.empty)
        val expectedAfter  = expectedBefore.copy(
          bindings = Vector((sessionId, connection.tab)),
          reads = Vector(connection, connection),
          heartbeats = Vector(connection),
          releases = Vector(connection, connection)
        )
        assertEquals(registered.status, Status.Ok)
        assertEquals(before, expectedBefore)
        assertEquals(after, expectedAfter)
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
          ServerSentEvent(data = binding.noSpaces.some, eventType = "bound".some),
          ServerSentEvent(data = "{}".some, eventType = "ownership_changed".some),
          ServerSentEvent(comment = "heartbeat".some)
        )
        assertEquals(events, expectedEvents)
    }

  final private case class Refs():
    val calls: Ref[IO, Calls] = Ref.unsafe(Calls(Vector.empty, Vector.empty, Vector.empty, Vector.empty, Vector.empty))

  private case class Calls(
      registrations: Vector[(EditorId, EditorAlias, Option[SessionId])],
      bindings: Vector[(SessionId, TabId)],
      reads: Vector[EditorConnection],
      heartbeats: Vector[EditorConnection],
      releases: Vector[EditorConnection]
  )

  private def buildRegistrationRequest(alias: String) =
    Request[IO](Method.POST, Uri.unsafeFromString(base))
      .withEntity(Json.obj("editorId" -> Json.fromString(owner), "alias" -> Json.fromString(alias)))

  private def buildBindingRequest(session: SessionId, tabId: String) =
    Request[IO](uri = Uri.unsafeFromString(s"$base/events"))
      .putHeaders("X-Editor-Session" -> session.value.toString, "X-Editor-Tab" -> tabId)

  private def buildConnectedRequest(method: Method, suffix: String, binding: Json) =
    val cursor        = binding.hcursor
    val headersResult =
      for
        session    <- cursor.get[String]("sessionId")
        tabId      <- cursor.get[String]("tabId")
        generation <- cursor.get[String]("generation")
      yield Headers(
        Header.Raw(CIString("X-Editor-Session"), session),
        Header.Raw(CIString("X-Editor-Tab"), tabId),
        Header.Raw(CIString("X-Editor-Generation"), generation)
      )
    Request[IO](method, Uri.unsafeFromString(base + suffix)).withHeaders(headersResult.fold(error => fail(error.message), identity))

  private def registerSession(manager: EditorSessionManager[IO]) =
    manager.register(EditorId(UUID.fromString(owner)), alias = "Cosmin", maybeSession = None).flatMap {
      case RegisterResult.Ready(session) => session.pure[IO]
      case _                             => new AssertionError("Expected registered session").raiseError[IO, EditorSession]
    }

  private def buildManager =
    IO(buildService(Refs(), registeredSession, RegisterResult.Ready(registeredSession), BindResult.Active(activeConnection)))

  private def buildRejectingSessionManager(manager: EditorSessionManager[IO], failure: Failure) = new EditorSessionManager[IO]:
    override def rename(connection: EditorConnection, alias: EditorAlias): IO[RenameResult]           = RenameResult.Rejected(failure).pure[IO]
    override def authorizeConnection(connection: EditorConnection): IO[ConnectionAuthorizationResult] = manager.authorizeConnection(connection)
    override def register(owner: EditorId, alias: EditorAlias, maybeSession: Option[SessionId]): IO[RegisterResult] =
      manager.register(owner, alias, maybeSession)
    override def bind(session: SessionId, tab: TabId): IO[BindResult]               = manager.bind(session, tab)
    override def unbind(connection: EditorConnection): IO[UnbindResult]             = UnbindResult.Rejected(failure).pure[IO]
    override def recordHeartbeat(connection: EditorConnection): IO[HeartbeatResult] = HeartbeatResult.Rejected(failure).pure[IO]
    override def read(connection: EditorConnection): IO[ReadResult]                 = ReadResult.Rejected(failure).pure[IO]
    override def subscribeToOwnershipChanges(connection: EditorConnection): Stream[IO, OwnershipChangeResult] =
      Stream.emit(OwnershipChangeResult.Rejected(failure))
    override def select(connection: EditorConnection, revision: TargetRevision, target: EditingTarget): IO[SelectResult] =
      manager.select(connection, revision, target)
    override def release(connection: EditorConnection, revision: TargetRevision, grant: GrantId): IO[ReleaseResult] =
      manager.release(connection, revision, grant)
    override def renewTarget(connection: EditorConnection, grant: GrantId): IO[RenewTargetResult] = manager.renewTarget(connection, grant)
    override def readTarget(connection: EditorConnection): IO[ReadTargetResult]                   = manager.readTarget(connection)
    override def authorizeTarget(connection: EditorConnection, target: EditingTarget, grant: GrantId): IO[AuthorizationResult] =
      manager.authorizeTarget(connection, target, grant)
    override def authorizeAffected(
        connection: EditorConnection,
        targets: Set[EditingTarget],
        maybeGrant: Option[GrantId]
    ): IO[AuthorizationResult] = manager.authorizeAffected(connection, targets, maybeGrant)

  private def buildService(refs: Refs, session: EditorSession, registration: RegisterResult, binding: BindResult) =
    new EditorSessionManager[IO]:
      override def rename(connection: EditorConnection, alias: EditorAlias): IO[RenameResult] =
        refs.calls.update(calls => calls.copy(reads = calls.reads :+ connection)).as(RenameResult.Renamed(session.copy(alias = alias)))
      override def authorizeConnection(connection: EditorConnection): IO[ConnectionAuthorizationResult] =
        new AssertionError("Unexpected connection admission").raiseError[IO, ConnectionAuthorizationResult]
      override def register(owner: EditorId, alias: EditorAlias, maybeSession: Option[SessionId]): IO[RegisterResult] =
        refs.calls.update(calls => calls.copy(registrations = calls.registrations :+ (owner, alias, maybeSession))).as(registration)
      override def bind(session: SessionId, tab: TabId): IO[BindResult] =
        refs.calls.update(calls => calls.copy(bindings = calls.bindings :+ (session, tab))).as(binding)
      override def unbind(connection: EditorConnection): IO[UnbindResult] =
        refs.calls.update(calls => calls.copy(releases = calls.releases :+ connection)).as(UnbindResult.Released)
      override def recordHeartbeat(connection: EditorConnection): IO[HeartbeatResult] =
        refs.calls.update(calls => calls.copy(heartbeats = calls.heartbeats :+ connection)).as(HeartbeatResult.Alive(session))
      override def read(connection: EditorConnection): IO[ReadResult] =
        refs.calls.update(calls => calls.copy(reads = calls.reads :+ connection)).as(ReadResult.Current(session))
      override def subscribeToOwnershipChanges(connection: EditorConnection): Stream[IO, OwnershipChangeResult] =
        Stream.emit(OwnershipChangeResult.Changed) ++ Stream.never[IO]
      override def select(connection: EditorConnection, revision: TargetRevision, target: EditingTarget): IO[SelectResult] =
        new AssertionError("Unexpected target selection").raiseError[IO, SelectResult]
      override def release(connection: EditorConnection, revision: TargetRevision, grant: GrantId): IO[ReleaseResult] =
        new AssertionError("Unexpected target release").raiseError[IO, ReleaseResult]
      override def renewTarget(connection: EditorConnection, grant: GrantId): IO[RenewTargetResult] =
        new AssertionError("Unexpected target renewal").raiseError[IO, RenewTargetResult]
      override def readTarget(connection: EditorConnection): IO[ReadTargetResult] =
        new AssertionError("Unexpected target read").raiseError[IO, ReadTargetResult]
      override def authorizeTarget(connection: EditorConnection, target: EditingTarget, grant: GrantId): IO[AuthorizationResult] =
        new AssertionError("Unexpected target admission").raiseError[IO, AuthorizationResult]
      override def authorizeAffected(
          connection: EditorConnection,
          targets: Set[EditingTarget],
          maybeGrant: Option[GrantId]
      ): IO[AuthorizationResult] = new AssertionError("Unexpected shared admission").raiseError[IO, AuthorizationResult]
