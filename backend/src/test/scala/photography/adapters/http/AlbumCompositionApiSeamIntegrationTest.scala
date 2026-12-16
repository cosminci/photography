package photography.adapters.http

import cats.data.NonEmptyList
import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import munit.CatsEffectSuite
import org.http4s.CacheDirective
import org.http4s.Method
import org.http4s.Request
import org.http4s.Status
import org.http4s.Uri
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.`Cache-Control`
import photography.domain.album.AlbumId
import photography.domain.album.ChapterId
import photography.domain.layout.SpreadId
import photography.ports.album.AlbumCompositionRepository
import photography.ports.album.AlbumCompositionRepository.CompositionResult
import photography.ports.album.AlbumCompositionRepository.Failure
import photography.ports.album.AlbumCompositionRepository.Member

import java.util.UUID

final class AlbumCompositionApiSeamIntegrationTest extends CatsEffectSuite:
  private val album          = AlbumId(new UUID(0L, 1L))
  private val chapter        = ChapterId(new UUID(0L, 2L))
  private val opening        = Member(SpreadId(new UUID(0L, 3L)), maybeChapter = none[ChapterId])
  private val chapterOpening = Member(SpreadId(new UUID(0L, 4L)), maybeChapter = chapter.some)
  private val request        = Request[IO](uri = Uri.unsafeFromString(s"/api/albums/${album.value}/composition"))

  test("should expose ordered membership without acquiring spread geometry"):
    val members      = NonEmptyList.of(opening, chapterOpening)
    val spreadsField = "spreads" -> Json.arr(
      Json.obj("id" -> Json.fromString(opening.id.value.toString), "chapter"        -> Json.Null),
      Json.obj("id" -> Json.fromString(chapterOpening.id.value.toString), "chapter" -> Json.fromString(chapter.value.toString))
    )
    val expectedComposition = Json.obj(spreadsField)
    val app                 = PublicRoutes(buildApi(CompositionResult.Found(members))).orNotFound

    for
      response <- app.run(request)
      body     <- response.as[Json]
    yield
      assertEquals(response.status, Status.Ok)
      assertEquals(body, expectedComposition)
      assertEquals(response.headers.get[`Cache-Control`], `Cache-Control`(CacheDirective.`no-store`).some)

  test("should distinguish missing albums and noncanonical IDs from unavailable composition"):
    val unavailable = CompositionResult.Failed(Failure.Unavailable)
    val malformed   = Request[IO](Method.GET, Uri.unsafeFromString("/api/albums/1-1-1-1-1/composition"))
    val cases       = Vector(
      (input = request, membership = CompositionResult.AlbumNotFound, status = Status.NotFound, code = "album_not_found"),
      (input = malformed, membership = unavailable, status = Status.NotFound, code = "album_not_found"),
      (input = request, membership = unavailable, status = Status.InternalServerError, code = "service_failure")
    )
    cases.traverse_ { case (input, membership, status, code) =>
      val app = PublicRoutes(buildApi(membership)).orNotFound

      for
        response <- app.run(input)
        body     <- response.as[Json]
      yield
        assertEquals(response.status, status)
        assertEquals(body, Json.obj("code" -> Json.fromString(code)))
    }

  private def buildApi(compositionResult: CompositionResult) =
    val membership = new AlbumCompositionRepository.MembershipReader[IO]:
      override def readComposition(id: AlbumId): IO[CompositionResult] =
        if id.value === album.value then compositionResult.pure[IO]
        else new AssertionError(s"Unexpected membership read for ${id.value}").raiseError[IO, CompositionResult]
      override def readOpening(id: AlbumId, maybeChapter: Option[ChapterId]): IO[AlbumCompositionRepository.OpeningResult] =
        new AssertionError("Unexpected targeted opening read").raiseError[IO, AlbumCompositionRepository.OpeningResult]

    AlbumCompositionApi.make(membership)
