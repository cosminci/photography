package photography.app.config

import munit.CatsEffectSuite
import cats.syntax.all.*

// Keep this suite focused on startup loading and validation. Defaults belong in application.conf; do not copy them into assertions.
final class AppConfigSeamIntegrationTest extends CatsEffectSuite:

  test("should load application configuration"):
    AppConfig.make.map(_ => ())
