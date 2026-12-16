package photography.app.config

import cats.effect.IO
import cats.syntax.all.*
import com.comcast.ip4s.Host
import com.comcast.ip4s.Port
import io.github.iltotore.iron.pureconfig.given
import photography.adapters.sqlite.SqliteConnection
import photography.domain.album.PhotoSource
import photography.domain.album.ThumbnailQuality
import photography.usecases.album.AlbumPageSize
import pureconfig.ConfigReader
import pureconfig.ConfigSource
import pureconfig.generic.semiauto.deriveEnumerationReader
import pureconfig.module.catseffect.syntax.*
import pureconfig.module.ip4s.*

import java.nio.file.Path

final case class AppConfig(sqlite: SqliteConnection.Settings, albums: AlbumsConfig, thumbnails: ThumbnailsConfig, http: HttpServerConfig)
    derives ConfigReader

object AppConfig:
  private given ConfigReader[SqliteConnection.Settings] = ConfigReader.derived

  def make: IO[AppConfig] =
    ConfigSource.defaultApplication.at("photography").loadF[IO, AppConfig]()

final case class AlbumsConfig(pageSize: AlbumPageSize, photoRoot: PhotoSource) derives ConfigReader

final case class ThumbnailsConfig(root: Path, quality: ThumbnailQuality)

object ThumbnailsConfig:
  // $COVERAGE-OFF$
  given ConfigReader[ThumbnailsConfig] =
    val rootReader = ConfigReader[Path].ensure(
      root => root.isAbsolute && root.normalize().toString === root.toString,
      _ => "Expected an absolute normalized thumbnail root"
    )
    ConfigReader.forProduct2("root", "quality")(ThumbnailsConfig.apply)(using rootReader, deriveEnumerationReader[ThumbnailQuality])
  // $COVERAGE-ON$

final case class HttpServerConfig(host: Host, port: Port) derives ConfigReader
