package photography.adapters.http

import cats.data.NonEmptyList
import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.jawn.parse
import io.github.iltotore.iron.*
import munit.CatsEffectSuite
import org.http4s.MediaType
import org.http4s.Method
import org.http4s.Request
import org.http4s.Status
import org.http4s.Uri
import org.http4s.circe.CirceEntityCodec.*
import photography.domain.layout.*
import photography.ports.spread.SpreadTemplateRepository
import photography.ports.spread.SpreadTemplateRepository.FindTemplateResult
import photography.ports.spread.SpreadTemplateRepository.ListAlbumStartTemplatesResult
import photography.ports.spread.SpreadTemplateRepository.ListChapterStartTemplatesResult
import photography.ports.spread.SpreadTemplateRepository.ListPhotosOnlyTemplatesResult

import java.util.UUID

final class SpreadTemplateApiSeamIntegrationTest extends CatsEffectSuite:
  private val photoBox      = SlotBox(x = 0.0.refineUnsafe, y = 0.0.refineUnsafe, width = 21.0.refineUnsafe, height = 28.0.refineUnsafe)
  private val synopsisBox   = SlotBox(x = 21.0.refineUnsafe, y = 0.0.refineUnsafe, width = 21.0.refineUnsafe, height = 28.0.refineUnsafe)
  private val firstTemplate =
    SpreadTemplate.AlbumStart(SpreadTemplateId(new UUID(0L, 2L)), name = "Synopsis right".refineUnsafe, Vector(photoBox), synopsisBox)
  private val secondTemplate = firstTemplate.copy(id = SpreadTemplateId(new UUID(0L, 4L)), name = "Second".refineUnsafe)
  private val catalog        = NonEmptyList.of(firstTemplate, secondTemplate)

  test("should list album opening templates with ordered geometry and report catalog failures"):
    val missingCatalog  = ListAlbumStartTemplatesResult.Failed(SpreadTemplateRepository.Failure.DatabaseFailure)
    val catalogApp      = PublicRoutes(buildApi(albumStarts = ListAlbumStartTemplatesResult.Listed(catalog))).orNotFound
    val unavailableApp  = PublicRoutes(buildApi(albumStarts = missingCatalog)).orNotFound
    val request         = Request[IO](Method.GET, Uri.unsafeFromString("/api/templates/album-start"))
    val expectedPhoto   = """{"kind":"photo","x":0.0,"y":0.0,"width":21.0,"height":28.0}"""
    val expectedText    = """{"kind":"text","x":21.0,"y":0.0,"width":21.0,"height":28.0}"""
    val expectedFirst   = s"""{"id":"${firstTemplate.id.value}","name":"Synopsis right","slots":[$expectedPhoto,$expectedText]}"""
    val expectedSecond  = s"""{"id":"${secondTemplate.id.value}","name":"Second","slots":[$expectedPhoto,$expectedText]}"""
    val expectedCatalog = parse(s"""{"templates":[$expectedFirst,$expectedSecond]}""").fold(error => fail(error.message), identity)
    val expectedFailure = Json.obj("code" -> Json.fromString("service_failure"))

    for
      listed      <- catalogApp.run(request)
      catalogBody <- listed.as[Json]
      unavailable <- unavailableApp.run(request)
      failureBody <- unavailable.as[Json]
    yield
      assertEquals(listed.status -> catalogBody, Status.Ok -> expectedCatalog)
      assertEquals(listed.contentType.map(_.mediaType), MediaType.application.json.some)
      assertEquals(unavailable.status -> failureBody, Status.InternalServerError -> expectedFailure)
      assertEquals(unavailable.contentType.map(_.mediaType), MediaType.application.json.some)

  private def photoLayout   = SpreadTemplate.PhotosOnly(SpreadTemplateId(new UUID(0L, 30L)), name = "Single".refineUnsafe, NonEmptyList.one(photoBox))
  private def chapterLayout =
    SpreadTemplate.ChapterStart(SpreadTemplateId(new UUID(0L, 31L)), name = "Opening".refineUnsafe, Vector(photoBox), synopsisBox)

  test("should list photo layouts and chapter openings with ordered geometry and report catalog failures"):
    val unavailableRoutes = buildApi(
      photoLayouts = ListPhotosOnlyTemplatesResult.Failed(SpreadTemplateRepository.Failure.DatabaseFailure),
      chapterStarts = ListChapterStartTemplatesResult.Failed(SpreadTemplateRepository.Failure.DatabaseFailure)
    )
    val catalogApp                     = PublicRoutes(buildApi()).orNotFound
    val unavailableApp                 = PublicRoutes(unavailableRoutes).orNotFound
    val photosRequest                  = Request[IO](Method.GET, Uri.unsafeFromString("/api/templates/photos-only"))
    val chapterRequest                 = Request[IO](Method.GET, Uri.unsafeFromString("/api/templates/chapter-start"))
    val expectedPhoto                  = """{"kind":"photo","x":0.0,"y":0.0,"width":21.0,"height":28.0}"""
    val expectedText                   = """{"kind":"text","x":21.0,"y":0.0,"width":21.0,"height":28.0}"""
    val expectedPhotoTemplatesResult   = parse(s"""{"templates":[{"id":"${photoLayout.id.value}","name":"Single","slots":[$expectedPhoto]}]}""")
    val expectedChapterTemplatesResult =
      parse(s"""{"templates":[{"id":"${chapterLayout.id.value}","name":"Opening","slots":[$expectedPhoto,$expectedText]}]}""")

    for
      photos            <- catalogApp.run(photosRequest)
      photoBody         <- photos.as[Json]
      chapters          <- catalogApp.run(chapterRequest)
      chapterBody       <- chapters.as[Json]
      failed            <- unavailableApp.run(photosRequest)
      failedBody        <- failed.as[Json]
      failedChapters    <- unavailableApp.run(chapterRequest)
      failedChapterBody <- failedChapters.as[Json]
    yield
      assertEquals(photos.status   -> photoBody, Status.Ok   -> expectedPhotoTemplatesResult.fold(error => fail(error.message), identity))
      assertEquals(chapters.status -> chapterBody, Status.Ok -> expectedChapterTemplatesResult.fold(error => fail(error.message), identity))
      assertEquals(failed.status         -> failedBody, Status.InternalServerError        -> Json.obj("code" -> Json.fromString("service_failure")))
      assertEquals(failedChapters.status -> failedChapterBody, Status.InternalServerError -> Json.obj("code" -> Json.fromString("service_failure")))

  private def unexpected[A]: IO[A] = new AssertionError("Unexpected template operation").raiseError[IO, A]

  private def buildApi(
      albumStarts: ListAlbumStartTemplatesResult = ListAlbumStartTemplatesResult.Listed(catalog),
      photoLayouts: ListPhotosOnlyTemplatesResult = ListPhotosOnlyTemplatesResult.Listed(NonEmptyList.one(photoLayout)),
      chapterStarts: ListChapterStartTemplatesResult = ListChapterStartTemplatesResult.Listed(NonEmptyList.one(chapterLayout))
  ) =
    val templates = new SpreadTemplateRepository[IO]:
      override def listAlbumStartTemplates: IO[ListAlbumStartTemplatesResult]     = albumStarts.pure[IO]
      override def listChapterStartTemplates: IO[ListChapterStartTemplatesResult] = chapterStarts.pure[IO]
      override def listPhotosOnlyTemplates: IO[ListPhotosOnlyTemplatesResult]     = photoLayouts.pure[IO]
      override def findTemplate(id: SpreadTemplateId): IO[FindTemplateResult]     = unexpected
    SpreadTemplateApi.make(templates)
