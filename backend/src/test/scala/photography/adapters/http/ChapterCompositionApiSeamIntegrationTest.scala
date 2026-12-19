package photography.adapters.http

import cats.data.NonEmptyList
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import io.circe.jawn.parse
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.typelevel.ci.CIString
import photography.domain.album.{AlbumId, ChapterId}
import photography.domain.editing.*
import photography.domain.layout.SpreadId
import photography.usecases.editing.EditingGuard
import photography.usecases.spread.ChapterComposer
import photography.usecases.spread.ChapterComposer.{AddResult, Conflict as AddConflict, ReplacementResult}

import java.util.UUID

final class ChapterCompositionApiSeamIntegrationTest extends CatsEffectSuite:
  private val album       = AlbumId(new UUID(0L, 1L))
  private val chapter     = ChapterId(new UUID(0L, 2L))
  private val opening     = SpreadId(new UUID(0L, 3L))
  private val inserted    = SpreadId(new UUID(0L, 4L))
  private val connection  = EditorConnection(SessionId(new UUID(0L, 10L)), TabId(new UUID(0L, 11L)), ConnectionGeneration(new UUID(0L, 12L)))
  private val credentials = Headers(
    Header.Raw(CIString("X-Editor-Session"), connection.session.value.toString),
    Header.Raw(CIString("X-Editor-Tab"), connection.tab.value.toString),
    Header.Raw(CIString("X-Editor-Generation"), connection.generation.value.toString)
  )
  private val basePath = s"/api/albums/${album.value}/chapters/${chapter.value}"

  test("should replace chapter order with the observed membership"):
    val refs        = Refs()
    val expected    = NonEmptyList.one(opening)
    val proposed    = NonEmptyList.one(opening)
    val requestBody = Json.obj(
      "expectedSpreadIds" -> Json.arr(Json.fromString(opening.value.toString)),
      "spreadIds"         -> Json.arr(Json.fromString(opening.value.toString))
    )
    val request = Request[IO](Method.PUT, Uri.unsafeFromString(s"$basePath/composition"), headers = credentials)
      .withEntity(requestBody)
    val routes = buildApi(refs, ReplacementResult.Saved)

    for
      response <- send(routes, request)
      orders   <- refs.orders.get
    yield
      assertEquals(response, Status.NoContent -> none[Json])
      assertEquals(orders, Vector(OrderCall(album, chapter, expected, proposed)))
      assertEquals(routes.routes.lift(request).map(_.access), Routes.Access.Editor(EditingGuard.Protection.ActiveTab).some)

  test("should add a spread after the requested member and return its identity"):
    val refs    = Refs()
    val request = Request[IO](Method.POST, Uri.unsafeFromString(s"$basePath/spreads"), headers = credentials)
      .withEntity(Json.obj("afterSpreadId" -> Json.fromString(opening.value.toString)))
    val routes = buildApi(refs, addResult = AddResult.Added(inserted))

    for
      response  <- send(routes, request)
      additions <- refs.additions.get
    yield
      assertEquals(response, Status.Created -> Json.obj("id" -> Json.fromString(inserted.value.toString)).some)
      assertEquals(additions, Vector(Addition(album, chapter, opening)))

  test("should map every chapter-order outcome to its HTTP result"):
    val cases = Vector(
      (ReplacementResult.Invalid, Status.BadRequest, Json.obj("message" -> Json.fromString("Retain the opening and every spread exactly once"))),
      (ReplacementResult.NotFound, Status.NotFound, Json.obj("code" -> Json.fromString("chapter_not_found"))),
      (ReplacementResult.Stale, Status.Conflict, Json.obj("code" -> Json.fromString("composition_changed"))),
      (ReplacementResult.Failed, Status.InternalServerError, Json.obj("code" -> Json.fromString("service_failure"))),
      (ReplacementResult.Uncertain, Status.InternalServerError, Json.obj("code" -> Json.fromString("write_uncertain")))
    )
    val requestBody = Json.obj(
      "expectedSpreadIds" -> Json.arr(Json.fromString(opening.value.toString)),
      "spreadIds"         -> Json.arr(Json.fromString(opening.value.toString))
    )
    val request = Request[IO](Method.PUT, Uri.unsafeFromString(s"$basePath/composition"), headers = credentials).withEntity(requestBody)

    cases.traverse_ { case (result, expectedStatus, expectedBody) =>
      send(buildApi(Refs(), replacementResult = result), request).map { response =>
        assertEquals(response, expectedStatus -> expectedBody.some)
      }
    }

  test("should map every spread-addition outcome to its HTTP result"):
    final case class Expected(result: AddResult, status: Status, body: Json)

    val targetBody   = Json.obj("message" -> Json.fromString("Add a spread after a chapter opening or photo spread"))
    val capacityBody = Json.obj("message" -> Json.fromString("An album can contain at most 65 interior spreads"))
    val cases        = Vector(
      Expected(AddResult.Rejected(AddConflict.AddTarget), Status.BadRequest, targetBody),
      Expected(AddResult.Rejected(AddConflict.AtCapacity), Status.BadRequest, capacityBody),
      Expected(AddResult.AlbumNotFound, Status.NotFound, Json.obj("code" -> Json.fromString("album_not_found"))),
      Expected(AddResult.ChapterNotFound, Status.NotFound, Json.obj("code" -> Json.fromString("chapter_not_found"))),
      Expected(AddResult.SpreadNotFound, Status.NotFound, Json.obj("code" -> Json.fromString("spread_not_found"))),
      Expected(AddResult.Failed, Status.InternalServerError, Json.obj("code" -> Json.fromString("service_failure")))
    )
    val request = Request[IO](Method.POST, Uri.unsafeFromString(s"$basePath/spreads"), headers = credentials)
      .withEntity(Json.obj("afterSpreadId" -> Json.fromString(opening.value.toString)))

    cases.traverse_ { case Expected(result, expectedStatus, expectedBody) =>
      send(buildApi(Refs(), addResult = result), request).map { response =>
        assertEquals(response, expectedStatus -> expectedBody.some)
      }
    }

  test("should reject invalid composition and addition requests before invoking the composer"):
    val refs               = Refs()
    val routes             = buildApi(refs, ReplacementResult.Failed, AddResult.Failed)
    val invalidComposition = Request[IO](Method.PUT, Uri.unsafeFromString(s"$basePath/composition"), headers = credentials)
      .withEntity(Json.obj("expectedSpreadIds" -> Json.arr(), "spreadIds" -> Json.arr()))
    val invalidAddition = Request[IO](Method.POST, Uri.unsafeFromString(s"$basePath/spreads"), headers = credentials)
      .withEntity(Json.obj("afterSpreadId" -> Json.fromString("not-a-uuid")))
    val requests = Vector(
      invalidComposition,
      invalidAddition
    )

    for
      responses <- requests.traverse(send(routes, _))
      orders    <- refs.orders.get
      additions <- refs.additions.get
    yield
      responses.foreach { case (status, _) => assertEquals(status, Status.BadRequest) }
      assertEquals(orders, Vector.empty)
      assertEquals(additions, Vector.empty)

  final private case class OrderCall(album: AlbumId, chapter: ChapterId, expected: NonEmptyList[SpreadId], proposed: NonEmptyList[SpreadId])
  final private case class Addition(album: AlbumId, chapter: ChapterId, after: SpreadId)
  final private case class Refs():
    val orders: Ref[IO, Vector[OrderCall]]   = Ref.unsafe(Vector.empty)
    val additions: Ref[IO, Vector[Addition]] = Ref.unsafe(Vector.empty)

  private def buildApi(
      refs: Refs,
      replacementResult: ReplacementResult = ReplacementResult.Failed,
      addResult: AddResult = AddResult.Failed
  ) =
    val composer = new ChapterComposer[IO]:
      override def replaceChapterOrder(
          album: AlbumId,
          chapter: ChapterId,
          expected: NonEmptyList[SpreadId],
          order: NonEmptyList[SpreadId]
      ): IO[ReplacementResult] =
        refs.orders.update(_ :+ OrderCall(album, chapter, expected, order)).as(replacementResult)
      override def add(album: AlbumId, chapter: ChapterId, after: SpreadId): IO[AddResult] =
        refs.additions.update(_ :+ Addition(album, chapter, after)).as(addResult)
      override def delete(album: AlbumId, spread: SpreadId, confirmPlacements: Boolean): IO[ChapterComposer.DeleteResult] =
        new AssertionError("Unexpected spread deletion").raiseError[IO, ChapterComposer.DeleteResult]
    ChapterCompositionApi.make(composer)

  private def send(routes: Routes[IO], request: Request[IO]) =
    mount(routes).run(request).flatMap: response =>
      response.bodyText.compile.string.map: text =>
        (response.status, parse(text).toOption)

  private def mount(routes: Routes[IO]) =
    val guard = new EditingGuard[IO]:
      override def runAuthorized[A](
          editor: EditorConnection,
          protection: EditingGuard.Protection,
          maybeGrant: Option[GrantId]
      )(write: IO[A]): IO[EditingGuard.Result[A]] =
        write.map(EditingGuard.Result.Completed(_))
    Routes.make(guard)(routes).orNotFound
