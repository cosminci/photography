package photography.app.config

import munit.CatsEffectSuite
import cats.syntax.all.*
import photography.adapters.sqlite.SqliteConnection
import pureconfig.ConfigSource
import java.nio.file.Path

final class AppConfigSeamIntegrationTest extends CatsEffectSuite:

  test("should load SQLite settings from application configuration"):
    val path     = Path.of(sys.env.getOrElse("PHOTOGRAPHY_SQLITE_PATH", "/data/photography.db"))
    val expected = SqliteConnection.Settings(path, connectionAcquisitionThreads = 2, maxSessions = 8)

    AppConfig.make.map(config => assertEquals(config.sqlite, expected))

  test("should accept only normalized absolute thumbnail roots before startup"):
    Vector("/thumbnails", "thumbnails", "/thumbnails/child/../managed", "/thumbnails/./managed").foreach { root =>
      val loaded            = ConfigSource.string(s"""root = "$root"\nquality = standard""").load[ThumbnailsConfig]
      val maybeExpectedRoot = Option.when(root === "/thumbnails")(Path.of(root))

      assertEquals(loaded.toOption.map(_.root), maybeExpectedRoot)
    }
