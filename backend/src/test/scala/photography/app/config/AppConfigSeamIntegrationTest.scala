package photography.app.config

import munit.CatsEffectSuite
import cats.syntax.all.*
import pureconfig.ConfigSource
import java.nio.file.Path

// Keep this suite focused on startup loading and validation. Defaults belong in application.conf; do not copy them into assertions.
final class AppConfigSeamIntegrationTest extends CatsEffectSuite:

  test("should load application configuration"):
    AppConfig.make.map(_ => ())

  test("should accept only normalized absolute thumbnail roots before startup"):
    Vector("/thumbnails", "thumbnails", "/thumbnails/child/../managed", "/thumbnails/./managed").foreach { root =>
      val loaded            = ConfigSource.string(s"""root = "$root"\nquality = standard""").load[ThumbnailsConfig]
      val maybeExpectedRoot = Option.when(root === "/thumbnails")(Path.of(root))

      assertEquals(loaded.toOption.map(_.root), maybeExpectedRoot)
    }
