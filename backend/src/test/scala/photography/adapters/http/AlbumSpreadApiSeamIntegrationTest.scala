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
import org.http4s.MediaType
import org.http4s.Method
import org.http4s.Request
import org.http4s.Status
import org.http4s.Uri
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.`Content-Type`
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

final class AlbumSpreadApiSeamIntegrationTest extends CatsEffectSuite:
  private val album       = UUID.fromString("00000000-0000-0000-0000-000000000001")
  private val chapter     = UUID.fromString("00000000-0000-0000-0000-000000000002")
  private val spread      = UUID.fromString("00000000-0000-0000-0000-000000000003")
  private val layout      = UUID.fromString("00000000-0000-0000-0000-000000000113")
  private val albumUrl    = s"/api/albums/$album"
  private val connection  = EditorConnection(SessionId(new UUID(0L, 10L)), TabId(new UUID(0L, 11L)), ConnectionGeneration(new UUID(0L, 12L)))
  private val grant       = GrantId(new UUID(0L, 13L))
  private val credentials = Headers(
    Header.Raw(CIString("X-Editor-Session"), connection.session.value.toString),
    Header.Raw(CIString("X-Editor-Tab"), connection.tab.value.toString),
    Header.Raw(CIString("X-Editor-Generation"), connection.generation.value.toString),
    Header.Raw(CIString("X-Editor-Grant"), grant.value.toString)
  )

  test("should create a spread after the target and answer with the inserted identity"):
    val refs   = Refs()
    val routes = buildApi(refs, additionResult = AddResult.Added(SpreadId(spread)))

    for
      result    <- send(routes, buildPost(s"$albumUrl/chapters/$chapter/spreads", Json.obj("afterSpreadId" -> Json.fromString(spread.toString))))
      additions <- refs.additions.get
    yield
      assertEquals(result, Status.Created -> parseJson(s"""{"id":"$spread"}""").some)
      assertEquals(additions, Vector(Addition(AlbumId(album), ChapterId(chapter), after = SpreadId(spread))))

  test("should explain rejected or unavailable additions and malformed targets"):
    val invalidAddTarget = (
      AddResult.Rejected(Conflict.AddTarget),
      Status.BadRequest,
      parseJson("""{"message":"Add a spread after a chapter opening or photo spread"}""")
    )
    Vector(
      (AddResult.Rejected(Conflict.AtCapacity), Status.BadRequest, parseJson("""{"message":"An album can contain at most 65 interior spreads"}""")),
      invalidAddTarget,
      (AddResult.AlbumNotFound, Status.NotFound, parseJson("""{"code":"album_not_found"}""")),
      (AddResult.ChapterNotFound, Status.NotFound, parseJson("""{"code":"chapter_not_found"}""")),
      (AddResult.SpreadNotFound, Status.NotFound, parseJson("""{"code":"spread_not_found"}""")),
      (AddResult.Failed, Status.InternalServerError, parseJson("""{"code":"service_failure"}"""))
    ).traverse_ { case (outcome, status, expected) =>
      val routes = buildApi(Refs(), additionResult = outcome)

      send(routes, buildPost(s"$albumUrl/chapters/$chapter/spreads", Json.obj("afterSpreadId" -> Json.fromString(spread.toString)))).map: result =>
        assertEquals(result, status -> expected.some)
    } >> {
      val malformed = Request[IO](Method.POST, Uri.unsafeFromString(s"$albumUrl/chapters/$chapter/spreads"))
        .withHeaders(credentials).withBodyStream(buildRawJson).putHeaders(`Content-Type`(MediaType.application.json))

      val refs   = Refs()
      val routes = buildApi(refs)

      for
        invalid   <- send(routes, buildPost(s"$albumUrl/chapters/$chapter/spreads", Json.obj("afterSpreadId" -> Json.fromString("not-a-uuid"))))
        notJson   <- send(routes, malformed)
        additions <- refs.additions.get
      yield
        assertEquals(invalid, Status.BadRequest -> parseJson("""{"message":"Spread IDs must be canonical UUIDs"}""").some)
        assertEquals(notJson, Status.BadRequest -> parseJson("""{"message":"Supply a valid JSON spread request"}""").some)
        assertEquals(additions, Vector.empty)
    }

  test("should change templates with explicit confirmation and report occupied and invalid targets"):
    val body     = Json.obj("templateId" -> Json.fromString(layout.toString))
    val declined = buildPut(s"$albumUrl/spreads/$spread/template?confirmPlacements=false", body)

    val refs     = Refs()
    val routes   = buildApi(refs, templateChangeResult = ChangeTemplateResult.Changed(SpreadId(spread), SpreadTemplateId(layout)))
    val occupied = buildApi(refs, templateChangeResult = ChangeTemplateResult.Occupied(2))

    for
      changed         <- send(routes, buildPut(s"$albumUrl/spreads/$spread/template?confirmPlacements=true", body))
      warned          <- send(occupied, buildPut(s"$albumUrl/spreads/$spread/template", body))
      rejected        <- send(occupied, declined)
      templateChanges <- refs.templateChanges.get
    yield
      val confirmed        = TemplateChange(AlbumId(album), SpreadId(spread), SpreadTemplateId(layout), confirmPlacements = true)
      val unconfirmed      = confirmed.copy(confirmPlacements = false)
      assertEquals(changed, Status.Ok      -> parseJson(s"""{"id":"$spread","templateId":"$layout"}""").some)
      assertEquals(warned, Status.Conflict -> parseJson("""{"code":"spread_occupied","placements":2}""").some)
      assertEquals(rejected, warned)
      assertEquals(templateChanges, Vector(confirmed, unconfirmed, unconfirmed))

  test("should explain rejected template changes, unknown identities and invalid template requests"):
    val body = Json.obj("templateId" -> Json.fromString(layout.toString))

    val mismatchedTemplate = (
      ChangeTemplateResult.Rejected(Conflict.ContextMismatch),
      Status.BadRequest,
      parseJson("""{"message":"Choose a layout for this spread's context"}""")
    )
    Vector(
      mismatchedTemplate,
      (ChangeTemplateResult.Rejected(Conflict.UnknownTemplate), Status.BadRequest, parseJson("""{"message":"Choose a layout from the catalog"}""")),
      (ChangeTemplateResult.SpreadNotFound, Status.NotFound, parseJson("""{"code":"spread_not_found"}""")),
      (ChangeTemplateResult.AlbumNotFound, Status.NotFound, parseJson("""{"code":"album_not_found"}""")),
      (ChangeTemplateResult.Failed, Status.InternalServerError, parseJson("""{"code":"service_failure"}"""))
    ).traverse_ { case (outcome, status, expected) =>
      send(buildApi(Refs(), templateChangeResult = outcome), buildPut(s"$albumUrl/spreads/$spread/template", body))
        .map(result => assertEquals(result, status -> expected.some))
    } >> send(
      buildApi(Refs()),
      buildPut(s"$albumUrl/spreads/$spread/template", Json.obj("templateId" -> Json.fromString("layout")))
    )
      .map(result => assertEquals(result, Status.BadRequest -> parseJson("""{"message":"Template IDs must be canonical UUIDs"}""").some))

  test("should delete spreads with explicit confirmation and explain occupied, opening, and missing targets"):
    val refs              = Refs()
    val confirmedDelete   = buildDelete(s"$albumUrl/spreads/$spread?confirmPlacements=true")
    val unconfirmedDelete = buildDelete(s"$albumUrl/spreads/$spread?confirmPlacements=false")
    val defaultDelete     = buildDelete(s"$albumUrl/spreads/$spread")

    for
      deleted   <- send(buildApi(refs, deletionResult = DeleteResult.Deleted), confirmedDelete)
      occupied  <- send(buildApi(refs, deletionResult = DeleteResult.Occupied(3)), unconfirmedDelete)
      opening   <- send(buildApi(refs, deletionResult = DeleteResult.Rejected(Conflict.OpeningDelete)), defaultDelete)
      missing   <- send(buildApi(refs, deletionResult = DeleteResult.SpreadNotFound), defaultDelete)
      unknown   <- send(buildApi(refs, deletionResult = DeleteResult.AlbumNotFound), defaultDelete)
      failed    <- send(buildApi(refs, deletionResult = DeleteResult.Failed), defaultDelete)
      deletions <- refs.deletions.get
    yield
      assertEquals(deleted, Status.NoContent -> None)
      val confirmed   = Deletion(AlbumId(album), SpreadId(spread), confirmPlacements = true)
      val unconfirmed = confirmed.copy(confirmPlacements = false)
      assertEquals(deletions, Vector(confirmed, unconfirmed, unconfirmed, unconfirmed, unconfirmed, unconfirmed))
      assertEquals(occupied, Status.Conflict          -> parseJson("""{"code":"spread_occupied","placements":3}""").some)
      assertEquals(opening, Status.BadRequest         -> parseJson("""{"message":"Openings cannot be deleted"}""").some)
      assertEquals(missing, Status.NotFound           -> parseJson("""{"code":"spread_not_found"}""").some)
      assertEquals(unknown, Status.NotFound           -> parseJson("""{"code":"album_not_found"}""").some)
      assertEquals(failed, Status.InternalServerError -> parseJson("""{"code":"service_failure"}""").some)

  test("should reject malformed placement confirmation without invoking spread actions"):
    val body = Json.obj("templateId" -> Json.fromString(layout.toString))

    val refs   = Refs()
    val routes = buildApi(refs)

    for
      changed         <- send(routes, buildPut(s"$albumUrl/spreads/$spread/template?confirmPlacements=yes", body))
      deleted         <- send(routes, buildDelete(s"$albumUrl/spreads/$spread?confirmPlacements=yes"))
      templateChanges <- refs.templateChanges.get
      deletions       <- refs.deletions.get
    yield
      val expected = Status.BadRequest -> parseJson("""{"message":"confirmPlacements must be true or false"}""").some
      assertEquals(changed, expected)
      assertEquals(deleted, expected)
      assertEquals(templateChanges, Vector.empty)
      assertEquals(deletions, Vector.empty)

  test("should declare the editing target for every structural spread write"):
    val routes       = buildApi(Refs())
    val spreadTarget = EditingTarget.Spread(SpreadId(spread))
    val protections  = Vector(
      Request[IO](Method.POST, Uri.unsafeFromString(s"$albumUrl/chapters/$chapter/spreads")) -> EditingGuard.Protection.ActiveTab,
      Request[IO](Method.PUT, Uri.unsafeFromString(s"$albumUrl/spreads/$spread/template"))   -> EditingGuard.Protection.OwnSpread(spreadTarget),
      Request[IO](Method.DELETE, Uri.unsafeFromString(s"$albumUrl/spreads/$spread")) -> EditingGuard.Protection.ChangeSpreads(Set(spreadTarget))
    )
    protections.foreach { case (request, protection) =>
      assertEquals(routes.routes.lift(request).map(_.access), Routes.Access.Editor(protection).some)
    }

  private def buildRawJson = Stream.emits("{".getBytes(StandardCharsets.UTF_8).toSeq).covary[IO]

  private def buildPost(path: String, body: Json) =
    Request[IO](Method.POST, Uri.unsafeFromString(path))
      .withHeaders(Headers(credentials.headers.filterNot(_.name === CIString("X-Editor-Grant")))).withEntity(body)

  private def buildPut(path: String, body: Json) =
    Request[IO](Method.PUT, Uri.unsafeFromString(path), headers = credentials).withEntity(body)

  private def buildDelete(path: String) = Request[IO](Method.DELETE, Uri.unsafeFromString(path), headers = credentials)

  private def parseJson(text: String) = parse(text).fold(error => fail(error.message), identity)

  private def send(routes: Routes[IO], request: Request[IO]) =
    mount(routes).run(request).flatMap: response =>
      response.bodyText.compile.toList.map(chunks => (response.status, parse(chunks.mkString).toOption))

  final private case class Addition(album: AlbumId, chapter: ChapterId, after: SpreadId)
  final private case class TemplateChange(album: AlbumId, spread: SpreadId, template: SpreadTemplateId, confirmPlacements: Boolean)
  final private case class Deletion(album: AlbumId, spread: SpreadId, confirmPlacements: Boolean)

  private def mount(routes: Routes[IO]) =
    val guard = new EditingGuard[IO]:
      override def runAuthorized[A](
          editor: EditorConnection,
          protection: EditingGuard.Protection,
          maybeGrant: Option[GrantId]
      )(write: IO[A]): IO[EditingGuard.Result[A]] =
        write.map(EditingGuard.Result.Completed(_))
    Routes.make(guard)(routes).orNotFound

  final private case class Refs():
    val additions: Ref[IO, Vector[Addition]]             = Ref.unsafe(Vector.empty)
    val templateChanges: Ref[IO, Vector[TemplateChange]] = Ref.unsafe(Vector.empty)
    val deletions: Ref[IO, Vector[Deletion]]             = Ref.unsafe(Vector.empty)

  private def buildApi(
      refs: Refs,
      additionResult: AddResult = AddResult.Failed,
      templateChangeResult: ChangeTemplateResult = ChangeTemplateResult.Failed,
      deletionResult: DeleteResult = DeleteResult.Failed
  ) =
    val spreads = new SpreadManager[IO]:
      override def setBleed(album: AlbumId, spread: SpreadId, enabled: Boolean): IO[SpreadManager.SetBleedResult] =
        new AssertionError("Unexpected bleed change").raiseError[IO, SpreadManager.SetBleedResult]
      override def replaceChapterOrder(
          album: AlbumId,
          chapter: ChapterId,
          expected: NonEmptyList[SpreadId],
          order: NonEmptyList[SpreadId]
      ): IO[ReplacementResult] =
        new AssertionError("Unexpected chapter order replacement").raiseError[IO, ReplacementResult]
      override def readPlacements(album: AlbumId, spread: SpreadId): IO[PlacementReadResult] =
        new AssertionError("Unexpected placement read").raiseError[IO, PlacementReadResult]
      override def editPlacements(
          album: AlbumId,
          spread: SpreadId,
          request: Edit
      ): IO[PlacementResult] =
        new AssertionError("Unexpected placement edit").raiseError[IO, PlacementResult]
      override def add(album: AlbumId, chapter: ChapterId, after: SpreadId): IO[AddResult] =
        refs.additions.update(_ :+ Addition(album, chapter, after)).as(additionResult)
      override def changeTemplate(
          album: AlbumId,
          spread: SpreadId,
          template: SpreadTemplateId,
          confirmPlacements: Boolean
      ): IO[ChangeTemplateResult] =
        refs.templateChanges.update(_ :+ TemplateChange(album, spread, template, confirmPlacements = confirmPlacements)).as(templateChangeResult)
      override def delete(
          album: AlbumId,
          spread: SpreadId,
          confirmPlacements: Boolean
      ): IO[DeleteResult] =
        refs.deletions.update(_ :+ Deletion(album, spread, confirmPlacements = confirmPlacements)).as(deletionResult)
    AlbumSpreadApi.make(spreads)
