package photography.adapters.http

import cats.data.NonEmptyList
import cats.effect.IO
import cats.effect.Ref
import cats.syntax.all.*
import fs2.Stream
import io.circe.Json
import io.circe.jawn.parse
import munit.CatsEffectSuite
import org.http4s.Header
import org.http4s.Headers
import org.http4s.Method
import org.http4s.Request
import org.http4s.Status
import org.http4s.Uri
import org.http4s.circe.CirceEntityCodec.*
import org.typelevel.ci.CIString
import photography.domain.album.AlbumId
import photography.domain.album.ChapterId
import photography.domain.editing.*
import photography.domain.layout.SpreadId
import photography.domain.layout.SpreadTemplateId
import photography.usecases.editing.EditingGuard
import photography.usecases.spread.SpreadManager
import photography.usecases.spread.SpreadManager.*

import java.nio.charset.StandardCharsets
import java.util.UUID

final class ChapterCompositionApiSeamIntegrationTest extends CatsEffectSuite:
  private val album       = AlbumId(new UUID(0L, 1L))
  private val chapter     = ChapterId(new UUID(0L, 2L))
  private val opening     = SpreadId(new UUID(0L, 3L))
  private val connection  = EditorConnection(SessionId(new UUID(0L, 10L)), TabId(new UUID(0L, 11L)), ConnectionGeneration(new UUID(0L, 12L)))
  private val credentials = Headers(
    Header.Raw(CIString("X-Editor-Session"), connection.session.value.toString),
    Header.Raw(CIString("X-Editor-Tab"), connection.tab.value.toString),
    Header.Raw(CIString("X-Editor-Generation"), connection.generation.value.toString)
  )
  private val path = s"/api/albums/${album.value}/chapters/${chapter.value}/composition"
  private val body = Json.obj(
    "expectedSpreadIds" -> Json.arr(Json.fromString(opening.value.toString)),
    "spreadIds"         -> Json.arr(Json.fromString(opening.value.toString))
  )

  private def invalidMembership = Scenario(
    "reject invalid membership",
    ReplacementResult.Invalid,
    Status.BadRequest,
    Json.obj("message" -> Json.fromString("Retain the opening and every spread exactly once")).some
  )
  private def missingComposition = Scenario(
    "report missing scoped composition",
    ReplacementResult.NotFound,
    Status.NotFound,
    Json.obj("code" -> Json.fromString("chapter_not_found")).some
  )
  private def staleOrder = Scenario(
    "reject stale observed order",
    ReplacementResult.Stale,
    Status.Conflict,
    Json.obj("code" -> Json.fromString("composition_changed")).some
  )
  private def failedAcquisition = Scenario(
    "distinguish failed pre-write acquisition",
    ReplacementResult.Failed,
    Status.InternalServerError,
    Json.obj("code" -> Json.fromString("service_failure")).some
  )
  private def uncertainWrite = Scenario(
    "preserve an uncertain write outcome",
    ReplacementResult.Uncertain,
    Status.InternalServerError,
    Json.obj("code" -> Json.fromString("write_uncertain")).some
  )
  private val scenarios = Vector(
    Scenario("save the observed order", ReplacementResult.Saved, Status.NoContent, none[Json]),
    invalidMembership,
    missingComposition,
    staleOrder,
    failedAcquisition,
    uncertainWrite
  )
  scenarios.foreach { scenario =>
    test(s"should ${scenario.name}"):
      val refs        = Refs()
      val routes      = buildApi(refs, scenario.result)
      val replacement = Request[IO](Method.PUT, Uri.unsafeFromString(path), headers = credentials).withEntity(body)
      for
        response <- mount(routes).run(replacement)
        text     <- response.bodyText.compile.string
        orders   <- refs.orders.get
      yield
        assertEquals(routes.routes.lift(replacement).map(_.access), Routes.Access.Editor(EditingGuard.Protection.ActiveTab).some)
        assertEquals(response.status, scenario.status)
        assertEquals(parse(text).toOption, scenario.maybeBody)
        assertEquals(orders, Vector(OrderCall(album, chapter, NonEmptyList.one(opening), NonEmptyList.one(opening))))
  }

  test("should reject malformed JSON, empty orders and noncanonical member IDs before mutation"):
    val refs    = Refs()
    val app     = PublicRoutes(buildApi(refs, ReplacementResult.Failed)).orNotFound
    val invalid = Vector(
      "{}",
      "{",
      """{"expectedSpreadIds":[],"spreadIds":[]}""",
      """{"expectedSpreadIds":["1-1-1-1-1"],"spreadIds":["invalid"]}"""
    )
    val malformed = invalid.traverse_ { value =>
      app.run {
        Request[IO](
          Method.PUT,
          Uri.unsafeFromString(path),
          headers = credentials
        ).withEntity(value).putHeaders(org.http4s.headers.`Content-Type`(org.http4s.MediaType.application.json))
      }
        .map(response => assertEquals(response.status, Status.BadRequest))
    } *> app.run {
      Request[IO](Method.PUT, Uri.unsafeFromString(path), headers = credentials)
        .withBodyStream(Stream.emits("{".getBytes(StandardCharsets.UTF_8)).covary[IO])
        .putHeaders(org.http4s.headers.`Content-Type`(org.http4s.MediaType.application.json))
    }.flatMap: response =>
      response.as[Json].map: body =>
        assertEquals(response.status, Status.BadRequest)
        assertEquals(body, Json.obj("message" -> Json.fromString("Supply a valid composition")))
    *> app.run(Request[IO](Method.PUT, Uri.unsafeFromString("/api/albums/1-1-1-1-1/chapters/bad/composition")))
      .map(response => assertEquals(response.status, Status.NotFound))
    for
      _      <- malformed
      orders <- refs.orders.get
    yield assertEquals(orders, Vector.empty[OrderCall])

  final private case class Scenario(name: String, result: ReplacementResult, status: Status, maybeBody: Option[Json])
  final private case class OrderCall(album: AlbumId, chapter: ChapterId, expected: NonEmptyList[SpreadId], order: NonEmptyList[SpreadId])
  final private case class Refs():
    val orders: Ref[IO, Vector[OrderCall]] = Ref.unsafe(Vector.empty)

  private def mount(routes: Routes[IO]) =
    val guard = new EditingGuard[IO]:
      override def runAuthorized[A](
          editor: EditorConnection,
          protection: EditingGuard.Protection,
          maybeGrant: Option[GrantId]
      )(write: IO[A]): IO[EditingGuard.Result[A]] =
        write.map(EditingGuard.Result.Completed(_))
    Routes.make(guard)(routes).orNotFound

  private def buildApi(refs: Refs, replacementResult: ReplacementResult) =
    val manager = new SpreadManager[IO]:
      override def setBleed(album: AlbumId, spread: SpreadId, enabled: Boolean): IO[SpreadManager.SetBleedResult] =
        new AssertionError("Unexpected bleed change").raiseError[IO, SpreadManager.SetBleedResult]
      override def replaceChapterOrder(
          id: AlbumId,
          target: ChapterId,
          previous: NonEmptyList[SpreadId],
          order: NonEmptyList[SpreadId]
      ): IO[ReplacementResult] =
        refs.orders.update(_ :+ OrderCall(id, target, previous, order)).as(replacementResult)
      override def add(album: AlbumId, chapter: ChapterId, after: SpreadId): IO[AddResult] =
        new AssertionError("Unexpected add").raiseError[IO, AddResult]
      override def changeTemplate(
          album: AlbumId,
          spread: SpreadId,
          template: SpreadTemplateId,
          confirmPlacements: Boolean
      ): IO[ChangeTemplateResult] =
        new AssertionError("Unexpected template change").raiseError[IO, ChangeTemplateResult]
      override def delete(
          album: AlbumId,
          spread: SpreadId,
          confirmPlacements: Boolean
      ): IO[DeleteResult] =
        new AssertionError("Unexpected deletion").raiseError[IO, DeleteResult]
      override def readPlacements(album: AlbumId, spread: SpreadId): IO[PlacementReadResult] =
        new AssertionError("Unexpected placement read").raiseError[IO, PlacementReadResult]
      override def editPlacements(album: AlbumId, spread: SpreadId, request: Edit): IO[PlacementResult] =
        new AssertionError("Unexpected placement edit").raiseError[IO, PlacementResult]
    ChapterCompositionApi.make(manager)
