package photography.adapters.http

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import io.circe.Json
import munit.CatsEffectSuite
import org.http4s.{Header, Headers, HttpApp, Method, Request, Response, Status, Uri}
import org.http4s.circe.CirceEntityCodec.*
import org.typelevel.ci.CIString
import photography.domain.album.{AlbumId, ChapterId, PhotoId}
import photography.domain.editing.*
import photography.domain.layout.SpreadId
import photography.usecases.editing.EditingAccess
import photography.usecases.editing.EditingAccess.{Protection, Result}
import photography.usecases.editing.EditorSessionManager.Failure

import java.util.UUID

final class RoutesSeamIntegrationTest extends CatsEffectSuite:
  private val connection = EditorConnection(SessionId(new UUID(0L, 1L)), TabId(new UUID(0L, 2L)), ConnectionGeneration(new UUID(0L, 3L)))
  private val grant      = GrantId(new UUID(0L, 4L))
  private val headers    = Vector(
    Header.Raw(CIString("X-Editor-Session"), connection.session.value.toString),
    Header.Raw(CIString("X-Editor-Tab"), connection.tab.value.toString),
    Header.Raw(CIString("X-Editor-Generation"), connection.generation.value.toString),
    Header.Raw(CIString("X-Editor-Grant"), grant.value.toString)
  )
  private val request = Request[IO](Method.PUT, Uri.unsafeFromString("/api/write")).withHeaders(Headers(headers))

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
    def verifyInvalidHeaders(server: HttpApp[IO]) =
      invalid.traverse_ { case (values, code) =>
        for
          response <- server.run(request.withHeaders(Headers(values)))
          body     <- response.as[Json]
        yield
          assertEquals(response.status, Status.BadRequest)
          assertEquals(body, Json.obj("code" -> Json.fromString(code)))
          assertEquals(response.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
      }

    (
      Ref.of[IO, Int](0),
      Ref.of[IO, Vector[(EditorConnection, Protection, Option[GrantId])]](Vector.empty)
    ).flatMapN { (decoded, calls) =>
      val protection  = Protection.OwnSpread(EditingTarget.Spread(SpreadId(new UUID(0L, 5L))))
      val access      = buildAccess(calls, Result.Completed(()))
      val server      = Routes.make(access)(buildRoutes(protection, decoded.update(_ + 1).as(().asRight[Response[IO]]))).orNotFound
      val invalidBody = Routes.make(access)(buildRoutes(protection, Response[IO](Status.UnprocessableContent).asLeft[Unit].pure[IO])).orNotFound

      for
        _         <- verifyInvalidHeaders(server)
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
        assertEquals(admitted, Vector((connection, protection, grant.some)))
        assertEquals(rejected.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
        assertEquals(saved.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
    }

  Vector(
    (Protection.ActiveTab, none[GrantId], "invalid".some, Status.Ok),
    (Protection.ChangeSpreads(Set.empty), grant.some, grant.value.toString.some, Status.Ok),
    (Protection.ChangeSpreads(Set.empty), none[GrantId], none[String], Status.Ok),
    (Protection.ChangeSpreads(Set.empty), none[GrantId], "invalid".some, Status.BadRequest),
    (Protection.OwnAlbumOpening(AlbumId(new UUID(0L, 5L))), grant.some, grant.value.toString.some, Status.Ok),
    (Protection.OwnChapterOpening(AlbumId(new UUID(0L, 5L)), ChapterId(new UUID(0L, 6L))), grant.some, grant.value.toString.some, Status.Ok),
    (Protection.OwnChapterOpening(AlbumId(new UUID(0L, 5L)), ChapterId(new UUID(0L, 6L))), none[GrantId], none[String], Status.BadRequest),
    (Protection.OwnPhotoSpread(ChapterId(new UUID(0L, 5L)), PhotoId(new UUID(0L, 6L))), grant.some, grant.value.toString.some, Status.Ok),
    (Protection.OwnPhotoSpread(ChapterId(new UUID(0L, 5L)), PhotoId(new UUID(0L, 6L))), none[GrantId], none[String], Status.Ok)
  ).foreach { case (protection, maybeGrant, maybeSuppliedGrant, status) =>
    test(s"should forward $protection with grant header $maybeSuppliedGrant without implementing its authorization policy"):
      Ref.of[IO, Vector[(EditorConnection, Protection, Option[GrantId])]](Vector.empty).flatMap: calls =>
        val server = Routes.make(buildAccess(calls, Result.Completed(())))(buildRoutes(protection, ().asRight[Response[IO]].pure[IO])).orNotFound
        val withoutGrant = request.withHeaders(Headers(headers.filterNot(_.name === CIString("X-Editor-Grant"))))

        for
          response <- server.run(maybeSuppliedGrant.fold(withoutGrant)(value => withoutGrant.putHeaders("X-Editor-Grant" -> value)))
          admitted <- calls.get
        yield
          assertEquals(response.status, status)
          val expectedAdmissions =
            if status === Status.Ok then Vector((connection, protection, maybeGrant))
            else Vector.empty[(EditorConnection, Protection, Option[GrantId])]
          assertEquals(admitted, expectedAdmissions)
  }

  private def obsoleteConnection = (
    result = Result.Rejected[Unit](Failure.ObsoleteConnection),
    status = Status.Conflict,
    body = Json.obj("code" -> Json.fromString("obsolete_connection"))
  )
  private def staleTransition = (
    result = Result.Rejected[Unit](Failure.StaleTransition),
    status = Status.Conflict,
    body = Json.obj("code" -> Json.fromString("stale_transition"))
  )
  private def blockedTarget =
    val owner = new UUID(0L, 6L)
    val body  = Json.obj(
      "code"    -> Json.fromString("target_locked"),
      "ownerId" -> Json.fromString(owner.toString),
      "alias"   -> Json.fromString("Other")
    )
    (result = Result.Blocked[Unit](EditorId(owner), "Other"), status = Status.Conflict, body = body)
  Vector(
    (result = Result.Rejected[Unit](Failure.StaleSession), status = Status.Conflict, body = Json.obj("code" -> Json.fromString("stale_session"))),
    obsoleteConnection,
    (result = Result.Rejected[Unit](Failure.StaleGrant), status = Status.Conflict, body = Json.obj("code" -> Json.fromString("stale_grant"))),
    staleTransition,
    (result = Result.AlbumNotFound[Unit](), status = Status.NotFound, body = Json.obj("code" -> Json.fromString("album_not_found"))),
    (result = Result.ChapterNotFound[Unit](), status = Status.NotFound, body = Json.obj("code" -> Json.fromString("chapter_not_found"))),
    (result = Result.PhotoNotFound[Unit](), status = Status.NotFound, body = Json.obj("code" -> Json.fromString("photo_not_found"))),
    (result = Result.Failed[Unit](), status = Status.InternalServerError, body = Json.obj("code" -> Json.fromString("service_failure"))),
    blockedTarget
  ).foreach { case (result, status, expected) =>
    test(s"should encode $result without executing its handler"):
      val definitions = new Routes[IO]:
        override def routes: PartialFunction[Request[IO], Routes.Route[IO, ?]] =
          case value if value.uri.path.renderString === "/api/write" =>
            Routes.Route.write(Protection.ActiveTab)(fail("Rejected admission constructed its handler"))
      Ref.of[IO, Vector[(EditorConnection, Protection, Option[GrantId])]](Vector.empty).flatMap: calls =>
        val server = Routes.make(buildAccess(calls, result))(definitions).orNotFound

        for
          response <- server.run(request)
          body     <- response.as[Json]
        yield
          assertEquals(response.status, status)
          assertEquals(body, expected)
          assertEquals(response.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
  }

  test("should leave public and unmatched routes outside admission, preserving public decode failures"):
    val definitions = new Routes[IO]:
      override def routes: PartialFunction[Request[IO], Routes.Route[IO, ?]] =
        case value if value.uri.path.renderString === "/api/read"    => Routes.Route.public(Response[IO](Status.Ok).pure[IO])
        case value if value.uri.path.renderString === "/api/invalid" =>
          Routes.Route(
            Routes.Access.Public,
            Response[IO](Status.BadRequest).asLeft[Unit].pure[IO],
            (_: Unit) => new AssertionError("Invalid body reached handler").raiseError[IO, Response[IO]]
          )
    Ref.of[IO, Vector[(EditorConnection, Protection, Option[GrantId])]](Vector.empty).flatMap: calls =>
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

  private def buildRoutes(protection: Protection, decode: IO[Either[Response[IO], Unit]]) = new Routes[IO]:
    override def routes: PartialFunction[Request[IO], Routes.Route[IO, ?]] =
      case value if value.uri.path.renderString === "/api/write" =>
        Routes.Route(Routes.Access.Editor(protection), decode, (_: Unit) => Response[IO](Status.Ok).pure[IO])

  private def buildAccess(calls: Ref[IO, Vector[(EditorConnection, Protection, Option[GrantId])]], result: Result[Unit]) = new EditingAccess[IO]:
    override def run[A](editor: EditorConnection, protection: Protection, maybeGrant: Option[GrantId])(write: IO[A]): IO[Result[A]] =
      calls.update(_ :+ (editor, protection, maybeGrant)) >> {
        result match
          case Result.Completed(_)          => write.map(Result.Completed(_))
          case Result.Rejected(reason)      => Result.Rejected[A](reason).pure[IO]
          case Result.Blocked(owner, alias) => Result.Blocked[A](owner, alias).pure[IO]
          case Result.AlbumNotFound()       => Result.AlbumNotFound[A]().pure[IO]
          case Result.ChapterNotFound()     => Result.ChapterNotFound[A]().pure[IO]
          case Result.PhotoNotFound()       => Result.PhotoNotFound[A]().pure[IO]
          case Result.Failed()              => Result.Failed[A]().pure[IO]
      }
