package photography.adapters.http

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.http4s.CacheDirective
import org.http4s.Method
import org.http4s.Request
import org.http4s.Status
import org.http4s.Uri
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.`Cache-Control`

final class PhotoSourceApiSeamIntegrationTest extends CatsEffectSuite:
  test("should supply the configured photo-folder suggestion root as an independent uncached resource"):
    for
      response <- PublicRoutes(PhotoSourceApi.make[IO]("/photos")).orNotFound.run(Request[IO](Method.GET, Uri.unsafeFromString("/api/photo-source")))
      body     <- response.as[Json]
    yield
      assertEquals(response.status, Status.Ok)
      assertEquals(body, Json.obj("photoRoot" -> Json.fromString("/photos")))
      assertEquals(response.headers.get[`Cache-Control`], `Cache-Control`(CacheDirective.`no-store`).some)
