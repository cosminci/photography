package photography.adapters.http

import cats.effect.{IO, Ref}
import cats.data.NonEmptyList
import cats.syntax.all.*
import io.circe.Json
import munit.CatsEffectSuite
import org.http4s.{CacheDirective, Method, Request, Status, Uri}
import org.http4s.headers.`Cache-Control`
import org.http4s.circe.CirceEntityCodec.*
import photography.domain.album.{AlbumId, ChapterId}
import photography.domain.layout.SpreadId
import photography.ports.album.AlbumCompositionRepository
import photography.ports.album.AlbumCompositionRepository.{CompositionResult, Failure, Member}
import java.util.UUID

final class AlbumCompositionApiSeamIntegrationTest extends CatsEffectSuite:
  private val album          = AlbumId(new UUID(0L, 1L))
  private val chapter        = ChapterId(new UUID(0L, 2L))
  private val opening        = Member(SpreadId(new UUID(0L, 3L)), maybeChapter = none[ChapterId])
  private val chapterOpening = Member(SpreadId(new UUID(0L, 4L)), maybeChapter = chapter.some)
  private val path           = s"/api/albums/${album.value}/composition"
  private val contractPath   = "/api/albums/{id}/composition"

  test("should expose ordered membership without acquiring spread geometry"):
    val calls        = Ref.unsafe[IO, Vector[AlbumId]](Vector.empty)
    val members      = NonEmptyList.of(opening, chapterOpening)
    val savedSpreads = Json.arr(
      Json.obj("id" -> Json.fromString(opening.id.value.toString), "chapter"        -> Json.Null),
      Json.obj("id" -> Json.fromString(chapterOpening.id.value.toString), "chapter" -> Json.fromString(chapter.value.toString))
    )
    val expected = Json.obj("spreads" -> savedSpreads)

    for
      response  <- readComposition(buildRepository(calls, CompositionResult.Found(members).pure[IO]), path)
      body      <- response.as[Json]
      requested <- calls.get
    yield
      assertEquals(response.status, Status.Ok)
      assertEquals(body, expected)
      assertEquals(response.headers.get[`Cache-Control`], `Cache-Control`(CacheDirective.`no-store`).some)
      assertEquals(requested, Vector(album))

  test("should preserve absent ownership and reject noncanonical IDs before reading"):
    val calls  = Ref.unsafe[IO, Vector[AlbumId]](Vector.empty)
    val absent = buildRepository(calls, CompositionResult.AlbumNotFound.pure[IO])

    for
      missing     <- readComposition(absent, path)
      missingBody <- missing.as[Json]
      invalid     <- readComposition(absent, "/api/albums/1-1-1-1-1/composition")
      invalidBody <- invalid.as[Json]
      requested   <- calls.get
    yield
      val expected = Json.obj("code" -> Json.fromString("album_not_found"))
      assertEquals(missing.status, Status.NotFound)
      assertEquals(invalid.status, Status.NotFound)
      assertEquals(missingBody, expected)
      assertEquals(invalidBody, expected)
      assertEquals(requested, Vector(album))

  test("should expose unavailable composition rather than successful empty membership"):
    val calls      = Ref.unsafe[IO, Vector[AlbumId]](Vector.empty)
    val repository = buildRepository(calls, CompositionResult.Failed(Failure.Unavailable).pure[IO])

    for
      response <- readComposition(repository, path)
      body     <- response.as[Json]
    yield
      assertEquals(response.status, Status.InternalServerError)
      assertEquals(body, Json.obj("code" -> Json.fromString("service_failure")))

  private def buildRepository(calls: Ref[IO, Vector[AlbumId]], result: IO[CompositionResult]): AlbumCompositionRepository.MembershipRead[IO] =
    new AlbumCompositionRepository.MembershipRead[IO]:
      override def readComposition(id: AlbumId): IO[CompositionResult] =
        calls.update(_ :+ id) >> result
      override def readOpening(id: AlbumId, maybeChapter: Option[ChapterId]): IO[AlbumCompositionRepository.OpeningResult] =
        new AssertionError("Unexpected targeted opening read").raiseError[IO, AlbumCompositionRepository.OpeningResult]

  private def readComposition(repository: AlbumCompositionRepository.MembershipRead[IO], requestPath: String) =
    PublicRoutes(AlbumCompositionApi.make(repository)).orNotFound.run(Request[IO](Method.GET, Uri.unsafeFromString(requestPath)))
      .flatTap(response => OpenApiContract.checkFiniteResponse(contractPath, Method.GET, response))
