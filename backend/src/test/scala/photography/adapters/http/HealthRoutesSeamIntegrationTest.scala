package photography.adapters.http

import cats.effect.IO
import cats.syntax.all.*
import munit.CatsEffectSuite
import org.http4s.MediaType
import org.http4s.Method
import org.http4s.Request
import org.http4s.Status
import org.http4s.Uri

final class HealthRoutesSeamIntegrationTest extends CatsEffectSuite:

  test("should serve JSON readiness at /health and not found for unknown paths"):
    val healthRoutes = PublicRoutes(HealthRoutes.make[IO]).orNotFound
    val health       = Request[IO](Method.GET, Uri.unsafeFromString("/health"))
    val unknown      = Request[IO](Method.GET, Uri.unsafeFromString("/unknown"))

    for
      response <- healthRoutes.run(health)
      body     <- response.as[String]
      missing  <- healthRoutes.run(unknown)
    yield
      assertEquals(response.status, Status.Ok)
      assertEquals(response.contentType.map(_.mediaType), MediaType.application.json.some)
      assertEquals(body, """{"status":"ok"}""")
      assertEquals(missing.status, Status.NotFound)
