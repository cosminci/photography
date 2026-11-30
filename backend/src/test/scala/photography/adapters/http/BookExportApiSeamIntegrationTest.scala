package photography.adapters.http

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import io.circe.jawn.parse
import munit.CatsEffectSuite
import org.http4s.{Method, Request, Status, Uri}
import org.http4s.circe.CirceEntityCodec.*
import org.typelevel.ci.CIString
import photography.domain.album.AlbumId
import photography.domain.album.{ChapterId, PhotoId}
import photography.domain.layout.{SpreadId, PhotoSpreadSlotId, CoverSlotId}
import photography.usecases.album.BookExport
import photography.usecases.album.BookExport.*
import java.util.UUID

final class BookExportApiSeamIntegrationTest extends CatsEffectSuite:
  private val album = AlbumId(new UUID(0L, 1L))
  private val path  = s"/api/albums/${album.value}/indesign-export"

  test("should download the validated artifact returned by export without regenerating it"):
    val json     = buildExportArtifact
    val filename = "album-2025-indesign.json"

    for
      calls     <- Ref.of[IO, Vector[AlbumId]](Vector.empty)
      response  <- read(calls, Result.Ready(json.noSpaces, filename), path)
      body      <- response.as[Json]
      requested <- calls.get
    yield
      assertEquals(response.status, Status.Ok)
      assertEquals(body, json)
      assertEquals(response.headers.get(CIString("Content-Disposition")).map(_.head.value), s"""attachment; filename="$filename"""".some)
      assertEquals(response.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
      assertEquals(requested, Vector(album))

  private def buildExportArtifact =
    val photo     = new UUID(0L, 2L)
    val backPhoto = new UUID(0L, 3L)
    val spread    = new UUID(0L, 4L)
    val front     = new UUID(0L, 5L)
    val back      = new UUID(0L, 6L)
    val frame     = """{"xPt":0,"yPt":0,"widthPt":100,"heightPt":100}"""
    val backFrame = """{"xPt":105,"yPt":0,"widthPt":100,"heightPt":100}"""
    val transform = """{"xPt":0,"yPt":0,"zoom":1,"mirrored":false}"""
    val artifact  = s"""{
      "formatVersion":1,
      "album":{"id":"${album.value}","title":"Exact Ș Hội An","year":2025,"synopsis":"An opening.","authors":["Mara"]},
      "sources":[
        {"id":"$photo","source":"/photos","filename":"front.jpg","hash":"front","width":1200,"height":1200,"caption":null},
        {"id":"$backPhoto","source":"/photos","filename":"back.jpg","hash":"back","width":1200,"height":1200,"caption":null}
      ],
      "interior":{"widthPt":2381.102,"heightPt":765.354,"pageCount":2,"spreads":[
        {"id":"$spread","kind":"synopsis","textFrame":$frame,"slots":[],"placements":[]}
      ]},
      "chapters":[],
      "cover":{"widthPt":205,"heightPt":100,"spineStartPt":100,"spineWidthPt":5,"spineOwner":"front",
        "frontSlot":"$front","backSlot":"$back","frontFrame":$frame,"backFrame":$backFrame,"placements":[
          {"slot":"$front","photo":"$photo","transform":$transform},
          {"slot":"$back","photo":"$backPhoto","transform":$transform}
        ]
      },
      "gear":{"cameras":[],"lenses":[]},"warnings":[]
    }"""
    parse(artifact).fold(error => fail(error.message), identity)

  test("should report scoped blocking issues without an attachment"):
    val chapter       = ChapterId(new UUID(0L, 2L))
    val spread        = SpreadId(new UUID(0L, 3L))
    val slot          = PhotoSpreadSlotId(new UUID(0L, 4L))
    val cover         = CoverSlotId(new UUID(0L, 5L))
    val photo         = PhotoId(new UUID(0L, 6L))
    val emptySynopsis = (
      issue = Issue(Code.EmptySynopsis, Severity.Blocking, Target.Album, "Album synopsis is empty."),
      code = "empty_synopsis",
      severity = "blocking",
      target = Json.obj("kind" -> Json.fromString("album"))
    )
    val emptyDescription = (
      issue = Issue(Code.EmptyDescription, Severity.Blocking, Target.Chapter(chapter), "Chapter description is empty."),
      code = "empty_description",
      severity = "blocking",
      target = Json.obj("kind" -> Json.fromString("chapter"), "chapter" -> Json.fromString(chapter.value.toString))
    )
    val spreadSlotTarget = Json.obj(
      "kind"   -> Json.fromString("slot"),
      "spread" -> Json.fromString(spread.value.toString),
      "slot"   -> Json.fromString(slot.value.toString)
    )
    val emptySpreadSlot = (
      issue = Issue(Code.EmptyPhotoSlot, Severity.Blocking, Target.Slot(spread, slot), "Spread photograph is missing."),
      code = "empty_photo_slot",
      severity = "blocking",
      target = spreadSlotTarget
    )
    val emptyCoverSlot = (
      issue = Issue(Code.EmptyPhotoSlot, Severity.Blocking, Target.CoverSlot(cover), "Cover photograph is missing."),
      code = "empty_photo_slot",
      severity = "blocking",
      target = Json.obj("kind" -> Json.fromString("cover"), "slot" -> Json.fromString(cover.value.toString))
    )
    val lowResolution = (
      issue = Issue(Code.LowResolution, Severity.Warning, Target.Photo(photo), "Photograph has low resolution."),
      code = "low_resolution",
      severity = "warning",
      target = Json.obj("kind" -> Json.fromString("photo"), "photo" -> Json.fromString(photo.value.toString))
    )
    val issues = Vector(
      emptySynopsis,
      emptyDescription,
      emptySpreadSlot,
      emptyCoverSlot,
      lowResolution
    )
    val encodedIssues = issues.map { entry =>
      Json.obj(
        "code"     -> Json.fromString(entry.code),
        "severity" -> Json.fromString(entry.severity),
        "target"   -> entry.target,
        "message"  -> Json.fromString(entry.issue.message)
      )
    }
    val expected = Json.obj("code" -> Json.fromString("export_blocked"), "issues" -> Json.fromValues(encodedIssues))

    for
      calls    <- Ref.of[IO, Vector[AlbumId]](Vector.empty)
      response <- read(calls, Result.Blocked(issues.map(_.issue)), path)
      body     <- response.as[Json]
    yield
      assertEquals(response.status, Status.UnprocessableContent)
      assertEquals(body, expected)
      assertEquals(response.headers.get(CIString("Content-Disposition")), none)
      assertEquals(response.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)

  test("should distinguish an absent album from export failure without offering a download"):
    val results = Vector(
      (result = Result.NotFound, status = Status.NotFound, code = "album_not_found"),
      (result = Result.Failed, status = Status.InternalServerError, code = "service_failure")
    )

    results.traverse_ { row =>
      for
        calls    <- Ref.of[IO, Vector[AlbumId]](Vector.empty)
        response <- read(calls, row.result, path)
        body     <- response.as[Json]
      yield
        assertEquals(response.status, row.status)
        assertEquals(body, Json.obj("code" -> Json.fromString(row.code)))
        assertEquals(response.headers.get(CIString("Content-Disposition")), none)
        assertEquals(response.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
    }

  test("should reject a noncanonical album identity without invoking export"):
    val forbidden = new BookExport[IO]:
      override def exportBook(id: AlbumId): IO[Result] = fail("Invalid IDs must not trigger acquisition")

    def requestExportWithoutAuthority =
      PublicRoutes(BookExportApi.make(forbidden)).orNotFound.run {
        Request[IO](
          Method.GET,
          Uri.unsafeFromString("/api/albums/1-1-1-1-1/indesign-export")
        )
      }

    for
      response <- requestExportWithoutAuthority
      body     <- response.as[Json]
    yield
      assertEquals(response.status, Status.NotFound)
      assertEquals(body, Json.obj("code" -> Json.fromString("album_not_found")))

  private def read(calls: Ref[IO, Vector[AlbumId]], result: Result, path: String) =
    val exports = new BookExport[IO]:
      override def exportBook(id: AlbumId): IO[Result] = calls.update(_ :+ id).as(result)
    PublicRoutes(BookExportApi.make(exports)).orNotFound.run(Request[IO](Method.GET, Uri.unsafeFromString(path)))
