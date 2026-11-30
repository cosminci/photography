package photography.adapters.http

import cats.effect.{IO, Ref}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import fs2.{Stream, text}
import io.circe.Json
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.http4s.{HttpApp, Method, Request, Status, Uri}
import org.http4s.circe.CirceEntityCodec.*
import org.typelevel.ci.CIString
import photography.domain.album.AlbumId
import photography.domain.editing.*
import photography.domain.layout.SpreadId
import photography.usecases.editing.EditorSessionManager
import photography.usecases.editing.EditorSessionManager.*

import java.util.UUID
import scala.concurrent.duration.*

final class EditorTargetApiSeamIntegrationTest extends CatsEffectSuite:
  private val connection = EditorConnection(SessionId(new UUID(0L, 1L)), TabId(new UUID(0L, 2L)), ConnectionGeneration(new UUID(0L, 3L)))
  private val grant      = GrantId(new UUID(0L, 4L))
  private val owner      = EditorId(new UUID(0L, 5L))
  private val targetId   = new UUID(0L, 6L)
  private val base       = "/api/editor-session/target"

  List(
    ("spread", EditingTarget.Spread(SpreadId(targetId))),
    ("cover", EditingTarget.Cover(AlbumId(targetId)))
  ).foreach { case (kind, target) =>
    test(s"should carry exact credentials and $kind identity across target selection, reconciliation, renewal and release"):
      val lock                = EditingLock(target, connection.session, grant, 30.seconds)
      val revision            = TargetRevision.initial.next
      val expectedTargetState = Json.obj(
        "revision" -> Json.fromString("1"),
        "grant"    -> encodeGrant(kind, grant.value, remainingMillis = 30000L)
      )
      val releaseRequest = buildRequest(Method.DELETE).putHeaders("X-Editor-Grant" -> grant.value.toString)
        .withEntity(Json.obj("revision" -> Json.fromString("1")))

      TestControl.executeEmbed {
        val refs           = Refs()
        val sessionManager = buildOwningSessionManager(refs, lock, revision, revision)
        val app            = PublicRoutes(EditorSessionApi.make(sessionManager)).orNotFound

        for
          selectionResponse <- app.run(buildRequest(Method.PUT).withEntity(encodeSelection(kind, revision = "0")))
          selectedTarget    <- selectionResponse.as[Json]
          readResponse      <- app.run(buildRequest(Method.GET))
          currentTarget     <- readResponse.as[Json]
          renewalResponse   <- app.run(buildRequest(Method.POST).putHeaders("X-Editor-Grant" -> grant.value.toString))
          renewedGrant      <- renewalResponse.as[Json]
          releaseResponse   <- app.run(releaseRequest)
          releasedTarget    <- releaseResponse.as[Json]
          calls             <- refs.calls.get
        yield
          val targetOperationStatuses = Vector(selectionResponse.status, readResponse.status, renewalResponse.status, releaseResponse.status)
          assertEquals(targetOperationStatuses, Vector.fill(4)(Status.Ok))
          assertEquals(selectedTarget, expectedTargetState)
          assertEquals(currentTarget, expectedTargetState)
          assertEquals(renewedGrant, encodeGrant(kind, grant.value, remainingMillis = 30000L))
          assertEquals(releasedTarget, Json.obj("revision" -> Json.fromString("2")))
          val expectedCalls = Calls(
            Vector((connection, TargetRevision.initial, target)),
            Vector(connection),
            Vector((connection, grant)),
            Vector((connection, revision, grant))
          )
          assertEquals(calls, expectedCalls)
          assertEquals(selectionResponse.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
      }
  }

  test("should expose public contention and the advanced transition without another owner's private grant"):
    val revision = TargetRevision.initial.next
    val blocked  = SelectResult.Blocked(owner, alias = "Other browser", 12.seconds, revision)
    val current  = ReadTargetResult.Current(revision, maybeLock = None)
    val renewal  = RenewTargetResult.Rejected(Failure.StaleGrant)
    val release  = ReleaseResult.Rejected(Failure.StaleTransition)
    TestControl.executeEmbed {
      val refs           = Refs()
      val sessionManager = buildSessionManager(refs, blocked, current, renewal, release)
      val app            = PublicRoutes(EditorSessionApi.make(sessionManager)).orNotFound

      for
        selectionResponse <- app.run(buildRequest(Method.PUT).withEntity(encodeSelection("spread", revision = "0")))
        selectionConflict <- selectionResponse.as[Json]
        readResponse      <- app.run(buildRequest(Method.GET))
        currentTarget     <- readResponse.as[Json]
      yield
        assertEquals(selectionResponse.status, Status.Conflict)
        val expectedConflict = Json.obj(
          "code"            -> Json.fromString("target_locked"),
          "ownerId"         -> Json.fromString(owner.value.toString),
          "alias"           -> Json.fromString("Other browser"),
          "remainingMillis" -> Json.fromLong(12000L),
          "revision"        -> Json.fromString("1")
        )
        assertEquals(selectionConflict, expectedConflict)
        assertEquals(currentTarget, Json.obj("revision" -> Json.fromString("1"), "grant" -> Json.Null))
    }

  List(
    (Failure.StaleSession, "stale_session"),
    (Failure.ObsoleteConnection, "obsolete_connection"),
    (Failure.StaleTransition, "stale_transition"),
    (Failure.StaleGrant, "stale_grant")
  ).foreach { case (failure, code) =>
    test(s"should preserve $failure for every target operation"):
      val requests = Vector(
        buildRequest(Method.GET),
        buildRequest(Method.PUT).withEntity(encodeSelection("cover", revision = "0")),
        buildRequest(Method.POST).putHeaders("X-Editor-Grant" -> grant.value.toString),
        buildRequest(Method.DELETE).putHeaders("X-Editor-Grant" -> grant.value.toString).withEntity(Json.obj("revision" -> Json.fromString("0")))
      )
      def submitTargetRequests(app: HttpApp[IO]) =
        requests.traverse { request =>
          app.run(request).flatMap { response =>
            val maybeCacheControl = response.headers.get(CIString("Cache-Control")).map(_.head.value)
            response.as[Json].map(body => (response.status, body, maybeCacheControl))
          }
        }

      val refs           = Refs()
      val sessionManager = buildRejectingSessionManager(refs, failure)
      val app            = PublicRoutes(EditorSessionApi.make(sessionManager)).orNotFound

      submitTargetRequests(app).map: responses =>
        assertEquals(responses, Vector.fill(4)((Status.Conflict, Json.obj("code" -> Json.fromString(code)), "no-store".some)))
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
    val malformedSelection = buildRequest(Method.PUT).withBodyStream(Stream.emit("{").covary[IO].through(text.utf8.encode))
      .putHeaders("Content-Type" -> "application/json")
    val invalidRelease = buildRequest(Method.DELETE).putHeaders("X-Editor-Grant" -> grant.value.toString)
      .withEntity(Json.obj("revision" -> Json.fromString("0"), "extra" -> Json.True))

    val refs           = Refs()
    val sessionManager = buildRejectingSessionManager(refs, Failure.StaleSession)
    val app            = PublicRoutes(EditorSessionApi.make(sessionManager)).orNotFound

    for
      invalid           <- invalidBodies.traverse(body => app.run(buildRequest(Method.PUT).withEntity(body)).flatMap(_.as[Json]))
      malformed         <- app.run(malformedSelection)
      malformedBody     <- malformed.as[Json]
      missing           <- app.run(Request[IO](uri = Uri.unsafeFromString(base)))
      missingBody       <- missing.as[Json]
      invalidHeader     <- app.run(buildRequest(Method.GET).putHeaders("X-Editor-Generation" -> "invalid"))
      invalidHeaderBody <- invalidHeader.as[Json]
      missingGrant      <- app.run(buildRequest(Method.POST))
      missingGrantBody  <- missingGrant.as[Json]
      invalidGrant      <- app.run(buildRequest(Method.POST).putHeaders("X-Editor-Grant" -> "invalid"))
      invalidGrantBody  <- invalidGrant.as[Json]
      badRelease        <- app.run(invalidRelease)
      badReleaseBody    <- badRelease.as[Json]
      calls             <- refs.calls.get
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
      assertEquals(calls, Calls(Vector.empty, Vector.empty, Vector.empty, Vector.empty))

  test("should preserve unbounded revisions and report elapsed leases as zero rather than exposing backend deadlines"):
    val decimal = "1234567890123456789012345678901234567890"
    val target  = EditingTarget.Cover(AlbumId(targetId))
    val lock    = EditingLock(target, connection.session, grant, 1.second)

    TestControl.executeEmbed {
      val refs = Refs()
      TargetRevision.from(BigInt(decimal)).liftTo[IO](new AssertionError("Expected valid revision")).flatMap { revision =>
        val sessionManager = buildOwningSessionManager(refs, lock, revision.next, revision)
        val app            = PublicRoutes(EditorSessionApi.make(sessionManager)).orNotFound

        for
          _                 <- IO.sleep(2.seconds)
          selectionResponse <- app.run(buildRequest(Method.PUT).withEntity(encodeSelection("cover", revision = decimal)))
          selectedTarget    <- selectionResponse.as[Json]
          calls             <- refs.calls.get
        yield
          assertEquals(selectionResponse.status, Status.Ok)
          val expectedTargetState = Json.obj(
            "revision" -> Json.fromString((BigInt(decimal) + 1).toString),
            "grant"    -> encodeGrant("cover", grant.value, remainingMillis = 0L)
          )
          assertEquals(selectedTarget, expectedTargetState)
          assertEquals(calls, Calls(Vector((connection, revision, target)), Vector.empty, Vector.empty, Vector.empty))
      }
    }

  final private case class Refs():
    val calls: Ref[IO, Calls] = Ref.unsafe(Calls(Vector.empty, Vector.empty, Vector.empty, Vector.empty))

  private case class Calls(
      selections: Vector[(EditorConnection, TargetRevision, EditingTarget)],
      reads: Vector[EditorConnection],
      renewals: Vector[(EditorConnection, GrantId)],
      releases: Vector[(EditorConnection, TargetRevision, GrantId)]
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

  private def buildRequest(method: Method) = buildConnectedRequest(method, connection)

  private def buildConnectedRequest(method: Method, active: EditorConnection) =
    Request[IO](method, Uri.unsafeFromString(base)).putHeaders(
      "X-Editor-Session"    -> active.session.value.toString,
      "X-Editor-Tab"        -> active.tab.value.toString,
      "X-Editor-Generation" -> active.generation.value.toString
    )

  private def buildOwningSessionManager(refs: Refs, lock: EditingLock, selected: TargetRevision, current: TargetRevision) =
    buildSessionManager(
      refs,
      SelectResult.Owned(lock, selected),
      ReadTargetResult.Current(current, lock.some),
      RenewTargetResult.Renewed(lock),
      ReleaseResult.Released(current.next)
    )

  private def buildRejectingSessionManager(refs: Refs, failure: Failure) =
    buildSessionManager(
      refs,
      SelectResult.Rejected(failure),
      ReadTargetResult.Rejected(failure),
      RenewTargetResult.Rejected(failure),
      ReleaseResult.Rejected(failure)
    )

  private def buildSessionManager(
      refs: Refs,
      selected: SelectResult,
      current: ReadTargetResult,
      renewed: RenewTargetResult,
      released: ReleaseResult
  ) = new EditorSessionManager[IO]:
    override def authorizeConnection(connection: EditorConnection): IO[ConnectionAuthorizationResult] =
      new AssertionError("Unexpected connection admission").raiseError[IO, ConnectionAuthorizationResult]
    override def select(connection: EditorConnection, revision: TargetRevision, target: EditingTarget): IO[SelectResult] =
      refs.calls.update(calls => calls.copy(selections = calls.selections :+ (connection, revision, target))).as(selected)
    override def readTarget(connection: EditorConnection): IO[ReadTargetResult] =
      refs.calls.update(calls => calls.copy(reads = calls.reads :+ connection)).as(current)
    override def renewTarget(connection: EditorConnection, grant: GrantId): IO[RenewTargetResult] =
      refs.calls.update(calls => calls.copy(renewals = calls.renewals :+ (connection, grant))).as(renewed)
    override def release(connection: EditorConnection, revision: TargetRevision, grant: GrantId): IO[ReleaseResult] =
      refs.calls.update(calls => calls.copy(releases = calls.releases :+ (connection, revision, grant))).as(released)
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
