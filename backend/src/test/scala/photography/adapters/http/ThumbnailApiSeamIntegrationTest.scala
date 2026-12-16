package photography.adapters.http

import cats.effect.IO
import cats.syntax.all.*
import io.github.iltotore.iron.*
import io.github.iltotore.iron.autoRefine
import io.github.iltotore.iron.constraint.all.*
import munit.CatsEffectSuite
import org.http4s.MediaType
import org.http4s.Method
import org.http4s.Request
import org.http4s.Status
import org.http4s.Uri
import org.typelevel.ci.CIString
import photography.domain.album.EncodedThumbnail
import photography.domain.album.ThumbnailBytesConstraint
import photography.domain.album.ThumbnailLocation
import photography.ports.photo.ThumbnailStorage

import java.util.UUID

final class ThumbnailApiSeamIntegrationTest extends CatsEffectSuite:
  private val location                      = ThumbnailLocation(new UUID(0L, 1L))
  private val version: String :| Not[Blank] = "a12871fee210fb8619291eaea194581cbd2531e4b23759d225f6806923f63222"
  private val bytes                         = Vector(1.toByte, 2.toByte).refineUnsafe[ThumbnailBytesConstraint]
  private val uri                           = Uri.unsafeFromString(s"/thumbnails/${location.value}/$version.jpg")

  test("should translate versioned delivery into immutable JPEG responses and honor conditional GET and HEAD"):
    val app              = PublicRoutes(buildApi(ThumbnailStorage.ReadResult.Read(bytes).pure[IO])).orNotFound
    val conditions       = Vector("*" -> Status.NotModified, s"""W/"$version"""" -> Status.NotModified, """"different"""" -> Status.Ok)
    val conditionalReads = conditions.traverse { case (condition, expected) =>
      app.run(Request[IO](Method.GET, uri).putHeaders("If-None-Match" -> condition)).flatMap: response =>
        response.body.compile.toVector.map(body => (response.status, expected, body))
    }

    for
      response <- app.run(Request[IO](Method.GET, uri))
      body     <- response.body.compile.toVector
      head     <- app.run(Request[IO](Method.HEAD, uri))
      headBody <- head.body.compile.toVector
      cached   <- conditionalReads
    yield
      assertEquals(response.status, Status.Ok)
      assertEquals(body, bytes: Vector[Byte])
      assertEquals(response.contentType.map(_.mediaType), MediaType.image.jpeg.some)
      assertEquals(response.headers.get(CIString("Cache-Control")).map(_.head.value), "private, max-age=31536000, immutable".some)
      assertEquals(response.headers.get(CIString("ETag")).map(_.head.value), s""""$version"""".some)
      assertEquals(head.status, Status.Ok)
      assertEquals(headBody, Vector.empty[Byte])
      cached.foreach { case (status, expected, body) =>
        assertEquals(status, expected)
        assertEquals(body, if expected === Status.NotModified then Vector.empty[Byte] else bytes: Vector[Byte])
      }

  test("should reject traversal and malformed paths without invoking delivery and translate missing and failed reads"):
    val unexpectedRead = new AssertionError("Malformed path reached thumbnail storage").raiseError[IO, ThumbnailStorage.ReadResult]
    val invalidApp     = PublicRoutes(buildApi(unexpectedRead)).orNotFound
    val paths          = Vector(
      "/thumbnails/../original.jpg",
      s"/thumbnails/${location.value}/../original.jpg",
      "/thumbnails/%2e%2e/original.jpg",
      "/thumbnails/invalid",
      s"/thumbnails/invalid/${"0" * 64}.jpg",
      s"/thumbnails/${location.value}/bad.jpg",
      "/unrelated"
    )
    val failures = Vector(ThumbnailStorage.ReadResult.NotFound, ThumbnailStorage.ReadResult.Failed)

    val rejectInvalidPaths = paths.traverse_ { path =>
      val request = Request[IO](uri = Uri.unsafeFromString(path))
      invalidApp.run(request).map: response =>
        assertEquals(response.status, Status.NotFound)
    }
    val failedReads = failures.traverse { result =>
      val app = PublicRoutes(buildApi(result.pure[IO])).orNotFound
      app.run(Request[IO](uri = uri)).map(_.status)
    }
    for
      _        <- rejectInvalidPaths
      statuses <- failedReads
    yield assertEquals(statuses, Vector(Status.NotFound, Status.InternalServerError))

  private def buildApi(thumbnailRead: IO[ThumbnailStorage.ReadResult]) =
    val thumbnails = new ThumbnailStorage[IO]:
      override def read(id: ThumbnailLocation, requestedVersion: String :| Not[Blank]) =
        if id.value === location.value && (requestedVersion: String) === (version: String) then thumbnailRead
        else new AssertionError("Thumbnail read did not preserve location and version").raiseError[IO, ThumbnailStorage.ReadResult]
      override def store(id: ThumbnailLocation, image: EncodedThumbnail): IO[ThumbnailStorage.StoreResult] =
        new AssertionError("Unexpected write").raiseError[IO, ThumbnailStorage.StoreResult]
      override def remove(id: ThumbnailLocation): IO[ThumbnailStorage.RemoveResult] =
        new AssertionError("Unexpected removal").raiseError[IO, ThumbnailStorage.RemoveResult]
    ThumbnailApi.make(thumbnails)
