package photography.app.runtime

import cats.effect.Async
import cats.effect.Resource
import fly4s.Fly4s
import org.typelevel.doobie.Transactor
import photography.adapters.sqlite.FlywayMigrator
import photography.adapters.sqlite.SqliteConnection

trait AppResourcesBuilder:
  def build[F[_]: Async]: Resource[F, AppResourcesBuilder.AppResources[F]]

object AppResourcesBuilder:

  def make(settings: SqliteConnection.Settings): AppResourcesBuilder =
    new LiveAppResourcesBuilder(settings)

  final private class LiveAppResourcesBuilder(settings: SqliteConnection.Settings) extends AppResourcesBuilder:

    override def build[F[_]: Async]: Resource[F, AppResourcesBuilder.AppResources[F]] =
      for
        sqlite <- SqliteConnection.make[F](settings).buildTransactor
        flyway <- FlywayMigrator.make[F](settings.path)
      yield AppResources(sqlite, flyway)

  final case class AppResources[F[_]](sqlite: Transactor[F], flyway: Fly4s[F])
