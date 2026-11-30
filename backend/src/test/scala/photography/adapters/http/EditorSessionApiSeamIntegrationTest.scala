package photography.adapters.http

import cats.effect.{IO, Ref}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import fs2.{Stream, text}
import io.circe.Json
import io.circe.jawn.parse
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.http4s.{Header, Headers, MediaType, Method, Request, ServerSentEvent, Status, Uri}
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

  private val targetConnection = EditorConnection(SessionId(new UUID(0L, 1L)), TabId(new UUID(0L, 2L)), ConnectionGeneration(new UUID(0L, 3L)))
  private val grant            = GrantId(new UUID(0L, 4L))
  private val competingOwner   = EditorId(new UUID(0L, 5L))
  private val targetId         = new UUID(0L, 6L)
  private val targetPath       = "/api/editor-session/target"

  test("should encode registration contention and binding rejection from the session port"):
    Ref.of[IO, Calls](Calls()).flatMap { refs =>
      val service = buildService(refs, registeredSession, RegisterResult.CredentialRequired, BindResult.StaleSession)
      val app     = PublicRoutes(EditorSessionApi.make(service)).orNotFound

      for
        registration <- app.run(register("Cosmin"))
        _            <- OpenApiContract.checkFiniteResponse(base, Method.POST, registration)
        body         <- registration.as[Json]
        stream       <- app.run(bind(activeConnection.session, tab))
        _            <- OpenApiContract.checkEventStream(s"$base/events", Method.GET, stream)
        events       <- stream.body.through(ServerSentEvent.decoder[IO]).compile.toVector
        _            <- OpenApiContract.checkEventPayloads(s"$base/events", events)
      yield
        assertEquals(registration.status, Status.Conflict)
        assertEquals(body, Json.obj("code" -> Json.fromString("credential_required")))
        val typedEvents    = events.filter(_.eventType.nonEmpty)
        val expectedEvents = Vector(ServerSentEvent(data = """{"code":"stale_session"}""".some, eventType = "session_lost".some))
        assertEquals(typedEvents, expectedEvents)
    }

  test("should encode a blocked binding without exposing credentials or acquiring a stream"):
    Ref.of[IO, Calls](Calls()).flatMap { refs =>
      val service = buildService(
        refs,
        registeredSession,
        RegisterResult.Ready(registeredSession),
        BindResult.Blocked(registeredSession.owner, registeredSession.alias)
      )

      for
        stream <- PublicRoutes(EditorSessionApi.make(service)).orNotFound.run(bind(activeConnection.session, tab))
        _      <- OpenApiContract.checkEventStream(s"$base/events", Method.GET, stream)
        events <- stream.body.through(ServerSentEvent.decoder[IO]).compile.toVector
        _      <- OpenApiContract.checkEventPayloads(s"$base/events", events)
        calls  <- refs.get
      yield
        assertEquals(events.flatMap(_.eventType), Vector("tab_blocked"))
        assertEquals(events.flatMap(_.data), Vector(s"""{"ownerId":"$owner","alias":"Cosmin"}"""))
        assertEquals(calls.bindings, Vector((session = activeConnection.session, tab = activeConnection.tab)))
        assertEquals(calls.reads, Vector.empty)
        assertEquals(calls.releases, Vector.empty)
    }

  test("should reject malformed identity, blank alias and malformed or duplicate private headers"):
    val invalidBodies = Vector(
      Json.obj("editorId" -> Json.fromString("invalid"), "alias"                              -> Json.fromString("Cosmin")),
      Json.obj("editorId" -> Json.fromString("00000000-0000-0000-0000-00000000000A"), "alias" -> Json.fromString("Cosmin")),
      Json.obj("editorId" -> Json.fromString(owner), "alias"                                  -> Json.fromString("  ")),
      Json.obj("editorId" -> Json.fromString(owner), "alias"                                  -> Json.fromInt(1)),
      Json.obj("editorId" -> Json.fromString(owner)),
      Json.obj("editorId" -> Json.fromString(owner), "alias"                                  -> Json.fromString("Cosmin"), "extra" -> Json.True)
    )

    buildManager.flatMap { manager =>
      val app = PublicRoutes(EditorSessionApi.make(manager)).orNotFound

      def registerInvalidBodies =
        invalidBodies.traverse { body =>
          app.run(Request[IO](Method.POST, Uri.unsafeFromString(base)).withEntity(body)).flatMap { response =>
            response.as[Json].tupleLeft(response.status)
          }
        }

      def requestMalformedRegistration =
        app.run {
          Request[IO](Method.POST, Uri.unsafeFromString(base))
            .withBodyStream(Stream.emit("{").covary[IO].through(text.utf8.encode)).putHeaders("Content-Type" -> "application/json")
        }

      def requestDuplicateSessionHeaders =
        val duplicateSessions = Headers(Header.Raw(CIString("X-Editor-Session"), owner), Header.Raw(CIString("X-Editor-Session"), owner))
        app.run(register("Cosmin").withHeaders(duplicateSessions))

      for
        results           <- registerInvalidBodies
        malformed         <- app.run(register("Cosmin").putHeaders("X-Editor-Session" -> "invalid"))
        malformedJson     <- malformed.as[Json]
        malformedBody     <- requestMalformedRegistration
        missingStream     <- app.run(Request[IO](uri = Uri.unsafeFromString(s"$base/events")))
        malformedBodyJson <- malformedBody.as[Json]
        missingStreamJson <- missingStream.as[Json]
        duplicate         <- requestDuplicateSessionHeaders
        duplicateJson     <- duplicate.as[Json]
      yield
        val invalidRegistration = Json.obj("code" -> Json.fromString("invalid_registration"))
        val invalidCredentials  = Json.obj("code" -> Json.fromString("invalid_credentials"))
        assertEquals(results, Vector.fill(invalidBodies.size)((Status.BadRequest, invalidRegistration)))
        assertEquals(malformed.status, Status.BadRequest)
        assertEquals(malformedJson, invalidCredentials)
        assertEquals(malformedBody.status, Status.BadRequest)
        assertEquals(malformedBodyJson, Json.obj("code" -> Json.fromString("invalid_registration")))
        assertEquals(missingStream.status, Status.BadRequest)
        assertEquals(missingStreamJson, Json.obj("code" -> Json.fromString("missing_credentials")))
        assertEquals(missingStream.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
        assertEquals(duplicate.status, Status.BadRequest)
        assertEquals(duplicateJson, invalidCredentials)
    }

  Vector(
    Failure.StaleSession       -> "stale_session",
    Failure.ObsoleteConnection -> "obsolete_connection",
    Failure.StaleTransition    -> "stale_transition",
    Failure.StaleGrant         -> "stale_grant"
  ).foreach { case (failure, code) =>
    test(s"should preserve $failure from the session port in readback, heartbeat and stream loss"):
      TestControl.executeEmbed {
        buildManager.flatMap { manager =>
          registerSession(manager).flatMap { session =>
            val service = rejectRequests(manager, failure)
            val app     = PublicRoutes(EditorSessionApi.make(service)).orNotFound

            for
              response  <- app.run(bind(session.id, tab))
              events    <- response.body.through(ServerSentEvent.decoder[IO]).compile.toVector
              _         <- OpenApiContract.checkEventPayloads(s"$base/events", events)
              bound     <- events.flatMap(_.data).headOption.toRight[Throwable](new AssertionError("Missing bound event")).flatMap(parse).liftTo[IO]
              read      <- app.run(buildConnectedRequest(Method.GET, suffix = "", bound))
              _         <- OpenApiContract.checkFiniteResponse(base, Method.GET, read)
              readBody  <- read.as[Json]
              heartbeat <- app.run(buildConnectedRequest(Method.POST, "/heartbeat", bound))
              _         <- OpenApiContract.checkFiniteResponse(s"$base/heartbeat", Method.POST, heartbeat)
              heartbeatBody <- heartbeat.as[Json]
              rename     <- app.run(buildConnectedRequest(Method.PATCH, suffix = "", bound).withEntity(Json.obj("alias" -> Json.fromString("Mara"))))
              _          <- OpenApiContract.checkFiniteResponse(base, Method.PATCH, rename)
              renameBody <- rename.as[Json]
              departure  <- app.run(buildConnectedRequest(Method.DELETE, "/binding", bound))
              _          <- OpenApiContract.checkFiniteResponse(s"$base/binding", Method.DELETE, departure)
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
      val aliasChange = Json.obj("alias" -> Json.fromString("Mara"))

      Ref.of[IO, Calls](Calls()).flatMap { refs =>
        val app =
          PublicRoutes(EditorSessionApi.make(buildService(refs, session, RegisterResult.Ready(session), BindResult.Active(connection)))).orNotFound

        def renameWithInvalidAliases =
          Vector(Json.obj("alias" -> Json.fromString(" ")), Json.obj("alias" -> Json.fromInt(1)), Json.obj("extra" -> Json.True)).traverse { body =>
            app.run(buildConnectedRequest(Method.PATCH, suffix = "", binding).withEntity(body)).map(_.status)
          }

        for
          _              <- OpenApiContract.checkRequestBody(base, Method.POST, buildRegistration("Cosmin"))
          registered     <- app.run(register("Cosmin").putHeaders("X-Editor-Session" -> sessionId.value.toString))
          _              <- OpenApiContract.checkFiniteResponse(base, Method.POST, registered)
          registeredBody <- registered.as[Json]
          response       <- app.run(bind(sessionId, tab))
          _              <- OpenApiContract.checkEventStream(s"$base/events", Method.GET, response)
          before         <- refs.get
          events         <- response.body.through(ServerSentEvent.decoder[IO]).take(3).compile.toVector
          _              <- OpenApiContract.checkEventPayloads(s"$base/events", events)
          elapsed        <- IO.monotonic
          read           <- app.run(buildConnectedRequest(Method.GET, suffix = "", binding))
          _              <- OpenApiContract.checkFiniteResponse(base, Method.GET, read)
          heartbeat      <- app.run(buildConnectedRequest(Method.POST, "/heartbeat", binding))
          _              <- OpenApiContract.checkFiniteResponse(s"$base/heartbeat", Method.POST, heartbeat)
          _              <- OpenApiContract.checkRequestBody(base, Method.PATCH, aliasChange)
          renamed        <- app.run(buildConnectedRequest(Method.PATCH, suffix = "", binding).withEntity(aliasChange))
          _              <- OpenApiContract.checkFiniteResponse(base, Method.PATCH, renamed)
          renamedBody    <- renamed.as[Json]
          invalidNames   <- renameWithInvalidAliases
          departure      <- app.run(buildConnectedRequest(Method.DELETE, "/binding", binding))
          _              <- OpenApiContract.checkFiniteResponse(s"$base/binding", Method.DELETE, departure)
          departureBody  <- departure.as[Json]
          after          <- refs.get
        yield
          val expectedBefore = Calls(registrations = Vector((owner = session.owner, alias = session.alias, maybeSession = sessionId.some)))
          val expectedAfter  = expectedBefore.copy(
            bindings = Vector((session = sessionId, tab = connection.tab)),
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
          assertEquals(invalidNames, Vector.fill(3)(Status.BadRequest))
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
    }

  List(
    ("spread", EditingTarget.Spread(SpreadId(targetId))),
    ("cover", EditingTarget.Cover(AlbumId(targetId)))
  ).foreach { case (kind, target) =>
    test(s"should carry exact credentials and $kind identity across target selection, reconciliation, renewal and release"):
      val lock     = EditingLock(target, targetConnection.session, grant, 30.seconds)
      val revision = TargetRevision.initial.next
      val expected = Json.obj(
        "revision" -> Json.fromString("1"),
        "grant"    -> encodeGrant(kind, grant.value, remainingMillis = 30000L)
      )

      TestControl.executeEmbed {
        Ref.of[IO, TargetCalls](TargetCalls()).flatMap { refs =>
          val service = buildTargetService(
            refs,
            SelectResult.Owned(lock, revision),
            ReadTargetResult.Current(revision, lock.some),
            RenewTargetResult.Renewed(lock),
            ReleaseResult.Released(revision.next)
          )
          val app = PublicRoutes(EditorSessionApi.make(service)).orNotFound

          def requestTargetRelease =
            app.run {
              buildTargetRequest(Method.DELETE).putHeaders("X-Editor-Grant" -> grant.value.toString)
                .withEntity(Json.obj("revision" -> Json.fromString("1")))
            }

          for
            selected     <- app.run(buildTargetRequest(Method.PUT).withEntity(encodeSelection(kind, revision = "0")))
            selectedBody <- selected.as[Json]
            read         <- app.run(buildTargetRequest(Method.GET))
            readBody     <- read.as[Json]
            renewed      <- app.run(buildTargetRequest(Method.POST).putHeaders("X-Editor-Grant" -> grant.value.toString))
            renewedBody  <- renewed.as[Json]
            released     <- requestTargetRelease
            releasedBody <- released.as[Json]
            calls        <- refs.get
          yield
            assertEquals(Vector(selected.status, read.status, renewed.status, released.status), Vector.fill(4)(Status.Ok))
            assertEquals(selectedBody, expected)
            assertEquals(readBody, expected)
            assertEquals(renewedBody, encodeGrant(kind, grant.value, remainingMillis = 30000L))
            assertEquals(releasedBody, Json.obj("revision" -> Json.fromString("2")))
            val expectedCalls = TargetCalls(
              selections = Vector((connection = targetConnection, revision = TargetRevision.initial, target = target)),
              reads = Vector(targetConnection),
              renewals = Vector((connection = targetConnection, grant = grant)),
              releases = Vector((connection = targetConnection, revision = revision, grant = grant))
            )
            assertEquals(calls, expectedCalls)
            assertEquals(selected.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
        }
      }
  }

  test("should expose public contention and the advanced transition without another owner's private grant"):
    TestControl.executeEmbed {
      Ref.of[IO, TargetCalls](TargetCalls()).flatMap { refs =>
        val service = buildTargetService(
          refs,
          SelectResult.Blocked(competingOwner, alias = "Other browser", 12.seconds, TargetRevision.initial.next),
          ReadTargetResult.Current(TargetRevision.initial.next, maybeLock = None),
          RenewTargetResult.Rejected(Failure.StaleGrant),
          ReleaseResult.Rejected(Failure.StaleTransition)
        )
        val app = PublicRoutes(EditorSessionApi.make(service)).orNotFound

        for
          response <- app.run(buildTargetRequest(Method.PUT).withEntity(encodeSelection("spread", revision = "0")))
          body     <- response.as[Json]
          read     <- app.run(buildTargetRequest(Method.GET))
          current  <- read.as[Json]
        yield
          assertEquals(response.status, Status.Conflict)
          val expectedConflict = Json.obj(
            "code"            -> Json.fromString("target_locked"),
            "ownerId"         -> Json.fromString(competingOwner.value.toString),
            "alias"           -> Json.fromString("Other browser"),
            "remainingMillis" -> Json.fromLong(12000L),
            "revision"        -> Json.fromString("1")
          )
          assertEquals(body, expectedConflict)
          assertEquals(current, Json.obj("revision" -> Json.fromString("1"), "grant" -> Json.Null))
      }
    }

  List(
    (Failure.StaleSession, "stale_session"),
    (Failure.ObsoleteConnection, "obsolete_connection"),
    (Failure.StaleTransition, "stale_transition"),
    (Failure.StaleGrant, "stale_grant")
  ).foreach { case (failure, code) =>
    test(s"should preserve $failure for every target operation"):
      Ref.of[IO, TargetCalls](TargetCalls()).flatMap { refs =>
        val service = buildTargetService(
          refs,
          SelectResult.Rejected(failure),
          ReadTargetResult.Rejected(failure),
          RenewTargetResult.Rejected(failure),
          ReleaseResult.Rejected(failure)
        )
        val app = PublicRoutes(EditorSessionApi.make(service)).orNotFound

        val releaseRequest = buildTargetRequest(Method.DELETE)
          .putHeaders("X-Editor-Grant" -> grant.value.toString)
          .withEntity(Json.obj("revision" -> Json.fromString("0")))
        val requests = Vector(
          buildTargetRequest(Method.GET),
          buildTargetRequest(Method.PUT).withEntity(encodeSelection("cover", revision = "0")),
          buildTargetRequest(Method.POST).putHeaders("X-Editor-Grant" -> grant.value.toString),
          releaseRequest
        )
        val responses = requests.traverse: request =>
          app.run(request).flatMap: response =>
            response.as[Json].map: body =>
              (response.status, body, response.headers.get(CIString("Cache-Control")).map(_.head.value))
        val expected = (Status.Conflict, Json.obj("code" -> Json.fromString(code)), "no-store".some)

        responses.map: actual =>
          assertEquals(actual, Vector.fill(4)(expected))
      }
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

    Ref.of[IO, TargetCalls](TargetCalls()).flatMap { refs =>
      val service = buildTargetService(
        refs,
        SelectResult.Rejected(Failure.StaleSession),
        ReadTargetResult.Rejected(Failure.StaleSession),
        RenewTargetResult.Rejected(Failure.StaleSession),
        ReleaseResult.Rejected(Failure.StaleSession)
      )
      val app = PublicRoutes(EditorSessionApi.make(service)).orNotFound

      def requestMalformedTarget =
        app.run {
          buildTargetRequest(Method.PUT).withBodyStream(Stream.emit("{").covary[IO].through(text.utf8.encode))
            .putHeaders("Content-Type" -> "application/json")
        }

      def requestInvalidTargetRelease =
        app.run {
          buildTargetRequest(Method.DELETE).putHeaders("X-Editor-Grant" -> grant.value.toString)
            .withEntity(Json.obj("revision" -> Json.fromString("0"), "extra" -> Json.True))
        }

      for
        invalid           <- invalidBodies.traverse(body => app.run(buildTargetRequest(Method.PUT).withEntity(body)).flatMap(_.as[Json]))
        malformed         <- requestMalformedTarget
        malformedBody     <- malformed.as[Json]
        missing           <- app.run(Request[IO](uri = Uri.unsafeFromString(targetPath)))
        missingBody       <- missing.as[Json]
        invalidHeader     <- app.run(buildTargetRequest(Method.GET).putHeaders("X-Editor-Generation" -> "invalid"))
        invalidHeaderBody <- invalidHeader.as[Json]
        missingGrant      <- app.run(buildTargetRequest(Method.POST))
        missingGrantBody  <- missingGrant.as[Json]
        invalidGrant      <- app.run(buildTargetRequest(Method.POST).putHeaders("X-Editor-Grant" -> "invalid"))
        invalidGrantBody  <- invalidGrant.as[Json]
        badRelease        <- requestInvalidTargetRelease
        badReleaseBody    <- badRelease.as[Json]
        calls             <- refs.get
      yield
        assertEquals(invalid, Vector.fill(invalidBodies.size)(Json.obj("code" -> Json.fromString("invalid_target_request"))))
        assertEquals(malformedBody, Json.obj("code" -> Json.fromString("invalid_target_request")))
        assertEquals(missingBody, Json.obj("code" -> Json.fromString("missing_credentials")))
        assertEquals(invalidHeaderBody, Json.obj("code" -> Json.fromString("invalid_credentials")))
        assertEquals(missingGrantBody, Json.obj("code" -> Json.fromString("missing_credentials")))
        assertEquals(invalidGrantBody, Json.obj("code" -> Json.fromString("invalid_credentials")))
        assertEquals(badReleaseBody, Json.obj("code" -> Json.fromString("invalid_target_request")))
        val statuses = Vector(malformed.status, missing.status, invalidHeader.status, missingGrant.status, invalidGrant.status, badRelease.status)
        val expectedStatuses = Vector.fill(6)(Status.BadRequest)
        assertEquals(statuses, expectedStatuses)
        assertEquals(calls, TargetCalls())
    }

  test("should preserve unbounded revisions and report elapsed leases as zero rather than exposing backend deadlines"):
    val decimal = "1234567890123456789012345678901234567890"
    val target  = EditingTarget.Cover(AlbumId(targetId))
    val lock    = EditingLock(target, targetConnection.session, grant, 1.second)

    TestControl.executeEmbed {
      TargetRevision.from(BigInt(decimal)).liftTo[IO](new AssertionError("Expected valid revision")).flatMap { revision =>
        Ref.of[IO, TargetCalls](TargetCalls()).flatMap { refs =>
          val service = buildTargetService(
            refs,
            SelectResult.Owned(lock, revision.next),
            ReadTargetResult.Current(revision, lock.some),
            RenewTargetResult.Renewed(lock),
            ReleaseResult.Released(revision.next)
          )
          val app = PublicRoutes(EditorSessionApi.make(service)).orNotFound

          for
            _        <- IO.sleep(2.seconds)
            response <- app.run(buildTargetRequest(Method.PUT).withEntity(encodeSelection("cover", revision = decimal)))
            body     <- response.as[Json]
            calls    <- refs.get
          yield
            assertEquals(response.status, Status.Ok)
            val expectedRenewal = Json.obj(
              "revision" -> Json.fromString((BigInt(decimal) + 1).toString),
              "grant"    -> encodeGrant("cover", grant.value, remainingMillis = 0L)
            )
            assertEquals(body, expectedRenewal)
            assertEquals(calls, TargetCalls(selections = Vector((connection = targetConnection, revision = revision, target = target))))
        }
      }
    }

  private case class Calls(
      registrations: Vector[(owner: EditorId, alias: EditorAlias, maybeSession: Option[SessionId])] = Vector.empty,
      bindings: Vector[(session: SessionId, tab: TabId)] = Vector.empty,
      reads: Vector[EditorConnection] = Vector.empty,
      heartbeats: Vector[EditorConnection] = Vector.empty,
      releases: Vector[EditorConnection] = Vector.empty
  )

  private def register(alias: String) =
    Request[IO](Method.POST, Uri.unsafeFromString(base))
      .withEntity(buildRegistration(alias))

  private def buildRegistration(alias: String) =
    Json.obj("editorId" -> Json.fromString(owner), "alias" -> Json.fromString(alias))

  private def bind(session: SessionId, document: String) =
    Request[IO](uri = Uri.unsafeFromString(s"$base/events"))
      .putHeaders("X-Editor-Session" -> session.value.toString, "X-Editor-Tab" -> document)

  private def buildConnectedRequest(method: Method, suffix: String, binding: Json) =
    val cursor        = binding.hcursor
    val headersResult =
      for
        session    <- cursor.get[String]("sessionId")
        document   <- cursor.get[String]("tabId")
        generation <- cursor.get[String]("generation")
      yield Headers(
        Header.Raw(CIString("X-Editor-Session"), session),
        Header.Raw(CIString("X-Editor-Tab"), document),
        Header.Raw(CIString("X-Editor-Generation"), generation)
      )
    Request[IO](method, Uri.unsafeFromString(base + suffix)).withHeaders(headersResult.fold(error => fail(error.message), identity))

  private def registerSession(manager: EditorSessionManager[IO]) =
    manager.register(EditorId(UUID.fromString(owner)), alias = "Cosmin", maybeSession = None).flatMap {
      case RegisterResult.Ready(session) => session.pure[IO]
      case _                             => new AssertionError("Expected registered session").raiseError[IO, EditorSession]
    }

  private def buildManager =
    Ref.of[IO, Calls](Calls())
      .map(refs => buildService(refs, registeredSession, RegisterResult.Ready(registeredSession), BindResult.Active(activeConnection)))

  private def rejectRequests(manager: EditorSessionManager[IO], failure: Failure) = new EditorSessionManager[IO]:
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

  private def buildService(refs: Ref[IO, Calls], session: EditorSession, registration: RegisterResult, binding: BindResult) =
    new EditorSessionManager[IO]:
      override def rename(connection: EditorConnection, alias: EditorAlias): IO[RenameResult] =
        refs.update(calls => calls.copy(reads = calls.reads :+ connection)).as(RenameResult.Renamed(session.copy(alias = alias)))
      override def authorizeConnection(connection: EditorConnection): IO[ConnectionAuthorizationResult] =
        new AssertionError("Unexpected connection admission").raiseError[IO, ConnectionAuthorizationResult]
      override def register(owner: EditorId, alias: EditorAlias, maybeSession: Option[SessionId]): IO[RegisterResult] =
        val registered = (owner = owner, alias = alias, maybeSession = maybeSession)
        refs.update(calls => calls.copy(registrations = calls.registrations.appended(registered))).as(registration)
      override def bind(session: SessionId, tab: TabId): IO[BindResult] =
        refs.update(calls => calls.copy(bindings = calls.bindings.appended((session = session, tab = tab)))).as(binding)
      override def unbind(connection: EditorConnection): IO[UnbindResult] =
        refs.update(calls => calls.copy(releases = calls.releases :+ connection)).as(UnbindResult.Released)
      override def recordHeartbeat(connection: EditorConnection): IO[HeartbeatResult] =
        refs.update(calls => calls.copy(heartbeats = calls.heartbeats :+ connection)).as(HeartbeatResult.Alive(session))
      override def read(connection: EditorConnection): IO[ReadResult] =
        refs.update(calls => calls.copy(reads = calls.reads :+ connection)).as(ReadResult.Current(session))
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

  private case class TargetCalls(
      selections: Vector[(connection: EditorConnection, revision: TargetRevision, target: EditingTarget)] = Vector.empty,
      reads: Vector[EditorConnection] = Vector.empty,
      renewals: Vector[(connection: EditorConnection, grant: GrantId)] = Vector.empty,
      releases: Vector[(connection: EditorConnection, revision: TargetRevision, grant: GrantId)] = Vector.empty
  )

  private def encodeSelection(kind: String, revision: String) = Json.obj(
    "revision" -> Json.fromString(revision),
    "target"   -> Json.obj("kind" -> Json.fromString(kind), "id" -> Json.fromString(targetId.toString))
  )

  private def encodeGrant(kind: String, credential: UUID, remainingMillis: Long) = Json.obj(
    "target"          -> Json.obj("kind" -> Json.fromString(kind), "id" -> Json.fromString(targetId.toString)),
    "grantId"         -> Json.fromString(credential.toString),
    "remainingMillis" -> Json.fromLong(remainingMillis)
  )

  private def buildTargetRequest(method: Method) =
    Request[IO](method, Uri.unsafeFromString(targetPath)).putHeaders(
      "X-Editor-Session"    -> targetConnection.session.value.toString,
      "X-Editor-Tab"        -> targetConnection.tab.value.toString,
      "X-Editor-Generation" -> targetConnection.generation.value.toString
    )

  private def buildTargetService(
      refs: Ref[IO, TargetCalls],
      selected: SelectResult,
      current: ReadTargetResult,
      renewed: RenewTargetResult,
      released: ReleaseResult
  ) = new EditorSessionManager[IO]:
    override def authorizeConnection(connection: EditorConnection): IO[ConnectionAuthorizationResult] =
      new AssertionError("Unexpected connection admission").raiseError[IO, ConnectionAuthorizationResult]
    override def select(connection: EditorConnection, revision: TargetRevision, target: EditingTarget): IO[SelectResult] =
      refs.update(calls => calls.copy(selections = calls.selections.appended((connection = connection, revision = revision, target = target)))).as(
        selected
      )
    override def readTarget(connection: EditorConnection): IO[ReadTargetResult] =
      refs.update(calls => calls.copy(reads = calls.reads :+ connection)).as(current)
    override def renewTarget(connection: EditorConnection, grant: GrantId): IO[RenewTargetResult] =
      refs.update(calls => calls.copy(renewals = calls.renewals.appended((connection = connection, grant = grant)))).as(renewed)
    override def release(connection: EditorConnection, revision: TargetRevision, grant: GrantId): IO[ReleaseResult] =
      refs.update(calls => calls.copy(releases = calls.releases.appended((connection = connection, revision = revision, grant = grant)))).as(released)
    override def register(owner: EditorId, alias: EditorAlias, maybeSession: Option[SessionId]): IO[RegisterResult] =
      new AssertionError("Unexpected registration").raiseError[IO, RegisterResult]
    override def bind(session: SessionId, tab: TabId): IO[BindResult] =
      new AssertionError("Unexpected binding").raiseError[IO, BindResult]
    override def unbind(connection: EditorConnection): IO[UnbindResult] =
      new AssertionError("Unexpected unbind").raiseError[IO, UnbindResult]
    override def read(connection: EditorConnection): IO[ReadResult] =
      new AssertionError("Unexpected session read").raiseError[IO, ReadResult]
    override def rename(connection: EditorConnection, alias: EditorAlias): IO[RenameResult] =
      new AssertionError("Unexpected alias change").raiseError[IO, RenameResult]
    override def subscribeToOwnershipChanges(connection: EditorConnection): Stream[IO, OwnershipChangeResult] =
      Stream.raiseError[IO](new AssertionError("Unexpected ownership subscription"))
    override def recordHeartbeat(connection: EditorConnection): IO[HeartbeatResult] =
      new AssertionError("Unexpected heartbeat").raiseError[IO, HeartbeatResult]
    override def authorizeTarget(connection: EditorConnection, target: EditingTarget, grant: GrantId): IO[AuthorizationResult] =
      new AssertionError("Unexpected authorization").raiseError[IO, AuthorizationResult]
    override def authorizeAffected(
        connection: EditorConnection,
        targets: Set[EditingTarget],
        maybeGrant: Option[GrantId]
    ): IO[AuthorizationResult] = new AssertionError("Unexpected authorization").raiseError[IO, AuthorizationResult]
