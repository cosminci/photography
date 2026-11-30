package photography.app.config

import munit.CatsEffectSuite
import cats.syntax.all.*
import pureconfig.ConfigSource
import java.nio.file.Path

final class AppConfigSeamIntegrationTest extends CatsEffectSuite:

  test("should load application configuration"):
    AppConfig.make.map(_ => ())

  test("should accept only normalized absolute thumbnail roots before startup"):
    Vector("/thumbnails", "thumbnails", "/thumbnails/child/../managed", "/thumbnails/./managed").foreach { root =>
      val loaded        = ConfigSource.string(s"""root = "$root"\nquality = standard""").load[ThumbnailsConfig]
      val maybeExpected = Option.when(root === "/thumbnails")(Path.of(root))

      assertEquals(loaded.toOption.map(_.root), maybeExpected)
    }

  test("should reject nonpositive SQLite pool limits before startup"):
    val invalidLimits = Vector((threads = 0, sessions = 1), (threads = 1, sessions = -1))
    invalidLimits.foreach { limits =>
      val config = s"""path = "/photos.sqlite"
                      |connection-acquisition-threads = ${limits.threads}
                      |max-sessions = ${limits.sessions}""".stripMargin
      assert(ConfigSource.string(config).load[SqliteConfig].isLeft)
    }
