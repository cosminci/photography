package photography.adapters.sqlite

import cats.effect.Async
import cats.effect.Resource
import cats.syntax.all.*
import fly4s.Fly4s
import fly4s.data.Fly4sConfig
import fly4s.data.Location
import org.typelevel.doobie.util.ExecutionContexts

import java.nio.file.Path

object FlywayMigrator:

  def make[F[_]: Async](configuredPath: Path): Resource[F, Fly4s[F]] =
    val jdbcUrl = s"jdbc:sqlite:${configuredPath.toAbsolutePath.normalize()}"
    val config  = Fly4sConfig(table = "flyway", locations = List(Location("db")), connectRetries = 3)
    ExecutionContexts.fixedThreadPool[F](size = 1).flatMap: blockingExecutionContext =>
      Fly4s.make[F](jdbcUrl, user = none[String], password = none[Array[Char]], config).evalOn(blockingExecutionContext)
