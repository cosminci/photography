package photography.adapters.http

import cats.effect.{Deferred, IO, Ref}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import io.circe.Json
import munit.CatsEffectSuite
import org.http4s.{Header, Headers, Method, Request, Response, Status, Uri}
import org.http4s.circe.CirceEntityCodec.*
import org.typelevel.ci.CIString
import photography.capabilities.{IdGenerator, MutationLock}
import photography.domain.album.{AlbumId, ChapterId, PhotoId}
import photography.domain.editing.*
import photography.domain.layout.SpreadId
import photography.ports.album.AlbumCompositionRepository.{CompositionResult, MembershipRead, OpeningResult}
import photography.ports.photo.PhotoPlacementRepository.{TargetRead, TargetResult}
import photography.usecases.editing.EditingAccess
import photography.usecases.editing.EditingAccess.{Protection, Result}
import photography.usecases.editing.EditorSessionManager
import photography.usecases.editing.EditorSessionManager.{BindResult, Failure, RegisterResult, ReleaseResult, SelectResult}

import java.util.UUID
import scala.concurrent.duration.*

final class RoutesSeamIntegrationTest extends CatsEffectSuite:
  private val connection         = EditorConnection(SessionId(new UUID(0L, 1L)), TabId(new UUID(0L, 2L)), ConnectionGeneration(new UUID(0L, 3L)))
  private val grant              = GrantId(new UUID(0L, 4L))
  private val albumOpening       = Protection.OwnAlbumOpening(AlbumId(new UUID(0L, 5L)))
  private val chapterOpening     = Protection.OwnChapterOpening(AlbumId(new UUID(0L, 5L)), ChapterId(new UUID(0L, 6L)))
  private val photoSpread        = Protection.OwnPhotoSpread(ChapterId(new UUID(0L, 5L)), PhotoId(new UUID(0L, 6L)))
  private val maybeSuppliedGrant = grant.value.toString.some
  private val headers            = Vector(
    Header.Raw(CIString("X-Editor-Session"), connection.session.value.toString),
    Header.Raw(CIString("X-Editor-Tab"), connection.tab.value.toString),
    Header.Raw(CIString("X-Editor-Generation"), connection.generation.value.toString),
    Header.Raw(CIString("X-Editor-Grant"), grant.value.toString)
  )
  private val request     = Request[IO](Method.PUT, Uri.unsafeFromString("/api/write")).withHeaders(Headers(headers))
  private val blockedBody = Json.obj(
    "code"    -> Json.fromString("target_locked"),
    "ownerId" -> Json.fromString(new UUID(0L, 6L).toString),
    "alias"   -> Json.fromString("Other")
  )

  test("should keep a real target grant until the admitted HTTP write finishes"):
    TestControl.executeEmbed:
      MutationLock.create[IO].flatMap: mutationLock =>
        given IdGenerator[IO] = IdGenerator.make[IO]
        val target            = EditingTarget.Spread(SpreadId(new UUID(0L, 5L)))
        val membership        = new MembershipRead[IO]:
          override def readComposition(album: AlbumId): IO[CompositionResult] =
            new AssertionError("Unexpected composition read").raiseError[IO, CompositionResult]
          override def readOpening(album: AlbumId, maybeChapter: Option[ChapterId]): IO[OpeningResult] =
            new AssertionError("Unexpected opening read").raiseError[IO, OpeningResult]
        val targets = new TargetRead[IO]:
          override def findTarget(chapter: ChapterId, photo: PhotoId): IO[TargetResult] =
            new AssertionError("Unexpected photo target read").raiseError[IO, TargetResult]

        for
          sessions  <- EditorSessionManager.make[IO](lease = 30L, mutationLock)
          editor    <- registerAndBind(sessions)
          selection <- sessions.select(editor, TargetRevision.initial, target).map(requireOwnedTarget)
          _         <- checkGrantLifetime(EditingAccess.make(sessions, membership, targets, mutationLock), sessions, editor, selection)
        yield ()

  test("should validate canonical headers and decoding before forwarding an admission"):
    val invalid = headers.flatMap { header =>
      val remaining = headers.filterNot(_.name === header.name)
      Vector(
        (remaining, "missing_credentials"),
        (remaining :+ header.copy(value = "invalid"), "invalid_credentials"),
        (remaining :+ header.copy(value = "00000000-0000-0000-0000-00000000000A"), "invalid_credentials"),
        (remaining ++ Vector(header, header), "invalid_credentials"),
        (remaining :+ header.copy(value = s"${header.value},${header.value}"), "invalid_credentials")
      )
    }
    val accessObservations = (Ref.of[IO, Int](0), Ref.of[IO, Vector[Admission]](Vector.empty)).tupled
    accessObservations.flatMap: (decoded, calls) =>
      val protection       = Protection.OwnSpread(EditingTarget.Spread(SpreadId(new UUID(0L, 5L))))
      val access           = buildAccess(calls, Result.Completed(()))
      val server           = Routes.make(access)(buildRoutes(protection, decoded.update(_ + 1).as(().asRight[Response[IO]]))).orNotFound
      val invalidBody      = Routes.make(access)(buildRoutes(protection, Response[IO](Status.UnprocessableContent).asLeft[Unit].pure[IO])).orNotFound
      val checkCredentials = invalid.traverse_ { case (values, code) =>
        for
          response <- server.run(request.withHeaders(Headers(values)))
          body     <- response.as[Json]
        yield
          assertEquals(response.status, Status.BadRequest)
          assertEquals(body, Json.obj("code" -> Json.fromString(code)))
          assertEquals(response.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
      }

      for
        _         <- checkCredentials
        before    <- decoded.get
        rejected  <- invalidBody.run(request)
        untouched <- calls.get
        saved     <- server.run(request)
        admitted  <- calls.get
      yield
        assertEquals(before, 0)
        assertEquals(rejected.status, Status.UnprocessableContent)
        assertEquals(untouched, Vector.empty)
        assertEquals(saved.status, Status.Ok)
        assertEquals(admitted, Vector((editor = connection, protection = protection, maybeGrant = grant.some)))
        assertEquals(rejected.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
        assertEquals(saved.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)

  Vector(
    (protection = Protection.ActiveTab, maybeGrant = none[GrantId], maybeSupplied = "invalid".some, status = Status.Ok),
    (protection = Protection.ChangeSpreads(Set.empty), maybeGrant = grant.some, maybeSupplied = grant.value.toString.some, status = Status.Ok),
    (protection = Protection.ChangeSpreads(Set.empty), maybeGrant = none[GrantId], maybeSupplied = none[String], status = Status.Ok),
    (protection = Protection.ChangeSpreads(Set.empty), maybeGrant = none[GrantId], maybeSupplied = "invalid".some, status = Status.BadRequest),
    (protection = albumOpening, maybeGrant = grant.some, maybeSupplied = maybeSuppliedGrant, status = Status.Ok),
    (protection = chapterOpening, maybeGrant = grant.some, maybeSupplied = maybeSuppliedGrant, status = Status.Ok),
    (protection = chapterOpening, maybeGrant = none[GrantId], maybeSupplied = none[String], status = Status.BadRequest),
    (protection = photoSpread, maybeGrant = grant.some, maybeSupplied = maybeSuppliedGrant, status = Status.Ok),
    (protection = photoSpread, maybeGrant = none[GrantId], maybeSupplied = none[String], status = Status.Ok)
  ).foreach { row =>
    test(s"should forward ${row.protection} with grant header ${row.maybeSupplied} without implementing its authorization policy"):
      Ref.of[IO, Vector[Admission]](Vector.empty).flatMap { calls =>
        val server = Routes.make(buildAccess(calls, Result.Completed(())))(buildRoutes(row.protection, ().asRight[Response[IO]].pure[IO])).orNotFound
        val withoutGrant = request.withHeaders(Headers(headers.filterNot(_.name === CIString("X-Editor-Grant"))))

        for
          response <- server.run(row.maybeSupplied.fold(withoutGrant)(value => withoutGrant.putHeaders("X-Editor-Grant" -> value)))
          admitted <- calls.get
        yield
          assertEquals(response.status, row.status)
          val expectedAdmissions =
            if row.status === Status.Ok then Vector((editor = connection, protection = row.protection, maybeGrant = row.maybeGrant))
            else Vector.empty[(EditorConnection, Protection, Option[GrantId])]
          assertEquals(admitted, expectedAdmissions)
      }
  }

  Vector(
    (result = Result.Rejected[Unit](Failure.StaleSession), status = Status.Conflict, body = encodeCode("stale_session")),
    (result = Result.Rejected[Unit](Failure.ObsoleteConnection), status = Status.Conflict, body = encodeCode("obsolete_connection")),
    (result = Result.Rejected[Unit](Failure.StaleGrant), status = Status.Conflict, body = encodeCode("stale_grant")),
    (result = Result.Rejected[Unit](Failure.StaleTransition), status = Status.Conflict, body = encodeCode("stale_transition")),
    (result = Result.AlbumNotFound[Unit](), status = Status.NotFound, body = encodeCode("album_not_found")),
    (result = Result.ChapterNotFound[Unit](), status = Status.NotFound, body = encodeCode("chapter_not_found")),
    (result = Result.PhotoNotFound[Unit](), status = Status.NotFound, body = encodeCode("photo_not_found")),
    (result = Result.Failed[Unit](), status = Status.InternalServerError, body = encodeCode("service_failure")),
    (result = Result.Blocked[Unit](EditorId(new UUID(0L, 6L)), "Other"), status = Status.Conflict, body = blockedBody)
  ).foreach { row =>
    test(s"should encode ${row.result} without executing its handler"):
      Ref.of[IO, Vector[Admission]](Vector.empty).flatMap { calls =>
        val definitions = new Routes[IO]:
          override def routes: PartialFunction[Request[IO], Routes.Route[IO, ?]] =
            case value if value.uri.path.renderString === "/api/write" =>
              Routes.Route.write(Protection.ActiveTab)(fail("Rejected admission constructed its handler"))
        val server = Routes.make(buildAccess(calls, row.result))(definitions).orNotFound

        for
          response <- server.run(request)
          body     <- response.as[Json]
        yield
          assertEquals(response.status, row.status)
          assertEquals(body, row.body)
          assertEquals(response.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
      }
  }

  test("should leave public and unmatched routes outside admission, preserving public decode failures"):
    Ref.of[IO, Vector[Admission]](Vector.empty).flatMap { calls =>
      val definitions = new Routes[IO]:
        override def routes: PartialFunction[Request[IO], Routes.Route[IO, ?]] =
          case value if value.uri.path.renderString === "/api/read"    => Routes.Route.public(Response[IO](Status.Ok).pure[IO])
          case value if value.uri.path.renderString === "/api/invalid" =>
            Routes.Route(
              Routes.Access.Public,
              Response[IO](Status.BadRequest).asLeft[Unit].pure[IO],
              (_: Unit) => new AssertionError("Invalid body reached handler").raiseError[IO, Response[IO]]
            )
      val server = Routes.make(buildAccess(calls, Result.Failed[Unit]()))(definitions).orNotFound

      for
        read     <- server.run(Request[IO](uri = Uri.unsafeFromString("/api/read")))
        invalid  <- server.run(Request[IO](uri = Uri.unsafeFromString("/api/invalid")))
        absent   <- server.run(request)
        admitted <- calls.get
      yield
        assertEquals(read.status, Status.Ok)
        assertEquals(invalid.status, Status.BadRequest)
        assertEquals(absent.status, Status.NotFound)
        assertEquals(admitted, Vector.empty)
    }

  private type Admission = (editor: EditorConnection, protection: Protection, maybeGrant: Option[GrantId])

  private def registerAndBind(sessions: EditorSessionManager[IO]): IO[EditorConnection] =
    def requireSession(result: RegisterResult): EditorSession = result match
      case RegisterResult.Ready(session) => session
      case other                         => fail(s"Expected registration, got $other")
    def requireConnection(result: BindResult): EditorConnection = result match
      case BindResult.Active(editor) => editor
      case other                     => fail(s"Expected connection, got $other")
    sessions.register(EditorId(new UUID(0L, 6L)), "Test editor", maybeSession = None)
      .map(requireSession).flatMap(session => sessions.bind(session.id, connection.tab).map(requireConnection))

  private def requireOwnedTarget(result: SelectResult): SelectResult.Owned = result match
    case owned: SelectResult.Owned => owned
    case other                     => fail(s"Expected target grant, got $other")

  private def checkGrantLifetime(
      access: EditingAccess[IO],
      sessions: EditorSessionManager[IO],
      editor: EditorConnection,
      selection: SelectResult.Owned
  ): IO[Unit] =
    val protectedRequest = request.putHeaders(
      "X-Editor-Session"    -> editor.session.value.toString,
      "X-Editor-Tab"        -> editor.tab.value.toString,
      "X-Editor-Generation" -> editor.generation.value.toString,
      "X-Editor-Grant"      -> selection.lock.grant.value.toString
    )
    (Deferred[IO, Unit], Deferred[IO, Unit], Deferred[IO, ReleaseResult], Ref.of[IO, Int](0)).tupled.flatMap {
      (entered, finishWrite, released, writes) =>
        val definitions = new Routes[IO]:
          override def routes: PartialFunction[Request[IO], Routes.Route[IO, ?]] =
            case value if value.uri.path.renderString === "/api/write" =>
              Routes.Route.write(Protection.OwnSpread(selection.lock.target)):
                entered.complete(()) >> finishWrite.get >> writes.update(_ + 1).as(Response[IO](Status.NoContent))
        val server        = Routes.make(access)(definitions).orNotFound
        val releaseTarget = sessions.release(editor, selection.revision, selection.lock.grant).flatMap(released.complete)
        for
          writing           <- server.run(protectedRequest).start
          _                 <- entered.get
          releasing         <- releaseTarget.start
          _                 <- IO.sleep(1.second)
          maybeEarlyRelease <- released.tryGet
          _                 <- finishWrite.complete(())
          saved             <- writing.joinWithNever
          _                 <- releasing.joinWithNever
          release           <- released.get
          rejected          <- server.run(protectedRequest)
          rejection         <- rejected.as[Json]
          writeCount        <- writes.get
        yield
          assertEquals(maybeEarlyRelease, none[ReleaseResult])
          assertEquals(saved.status, Status.NoContent)
          assertEquals(release, ReleaseResult.Released(selection.revision.next))
          assertEquals(rejected.status, Status.Conflict)
          assertEquals(rejection, Json.obj("code" -> Json.fromString("stale_grant")))
          assertEquals(writeCount, 1)
    }

  private def encodeCode(code: String) = Json.obj("code" -> Json.fromString(code))

  private def buildRoutes(protection: Protection, decode: IO[Either[Response[IO], Unit]]) = new Routes[IO]:
    override def routes: PartialFunction[Request[IO], Routes.Route[IO, ?]] =
      case value if value.uri.path.renderString === "/api/write" =>
        Routes.Route(Routes.Access.Editor(protection), decode, (_: Unit) => Response[IO](Status.Ok).pure[IO])

  private def buildAccess(calls: Ref[IO, Vector[Admission]], result: Result[Unit]) = new EditingAccess[IO]:
    override def run[A](editor: EditorConnection, protection: Protection, maybeGrant: Option[GrantId])(write: IO[A]): IO[Result[A]] =
      def handleAdmission = result match
        case Result.Completed(_)          => write.map(Result.Completed(_))
        case Result.Rejected(reason)      => Result.Rejected[A](reason).pure[IO]
        case Result.Blocked(owner, alias) => Result.Blocked[A](owner, alias).pure[IO]
        case Result.AlbumNotFound()       => Result.AlbumNotFound[A]().pure[IO]
        case Result.ChapterNotFound()     => Result.ChapterNotFound[A]().pure[IO]
        case Result.PhotoNotFound()       => Result.PhotoNotFound[A]().pure[IO]
        case Result.Failed()              => Result.Failed[A]().pure[IO]
      calls.update(_.appended((editor = editor, protection = protection, maybeGrant = maybeGrant))) >> handleAdmission
