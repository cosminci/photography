package photography.adapters.http

import cats.syntax.all.*
import cats.effect.IO
import munit.CatsEffectSuite
import org.http4s.{MediaType, Method, Request, Status, Uri}

final class HealthRoutesSeamIntegrationTest extends CatsEffectSuite:

  test("should serve readiness that matches the OpenAPI response schema"):
    val healthRoutes = PublicRoutes(HealthRoutes.make[IO]).orNotFound
    val health       = Request[IO](Method.GET, Uri.unsafeFromString("/health"))

    for
      response <- healthRoutes.run(health)
      _        <- OpenApiContract.checkFiniteResponse("/health", Method.GET, response)
    yield
      assertEquals(response.status, Status.Ok)
      assertEquals(response.contentType.map(_.mediaType), MediaType.application.json.some)

  test("should return not found for an unknown readiness path"):
    val healthRoutes = PublicRoutes(HealthRoutes.make[IO]).orNotFound
    val unknown      = Request[IO](Method.GET, Uri.unsafeFromString("/unknown"))

    healthRoutes.run(unknown).map(response => assertEquals(response.status, Status.NotFound))
