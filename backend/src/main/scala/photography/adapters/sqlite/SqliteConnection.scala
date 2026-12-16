package photography.adapters.sqlite

import cats.effect.Async
import cats.effect.Resource
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteDataSource
import org.typelevel.doobie.Transactor
import org.typelevel.doobie.util.ExecutionContexts

import java.nio.file.Path
import scala.util.chaining.*

trait SqliteConnection[F[_]]:
  def buildTransactor: Resource[F, Transactor[F]]

object SqliteConnection:

  final case class Settings(path: Path, connectionAcquisitionThreads: Int, maxSessions: Int)

  def make[F[_]: Async](settings: Settings): SqliteConnection[F] =
    new LiveSqliteConnection(settings)

  final private class LiveSqliteConnection[F[_]: Async](settings: Settings) extends SqliteConnection[F]:
    override def buildTransactor: Resource[F, Transactor[F]] =
      for
        connectExecutionContext <- ExecutionContexts.fixedThreadPool[F](size = settings.connectionAcquisitionThreads)
        dataSource              <- Resource.make(Async[F].blocking(createDataSource()))(dataSource => Async[F].blocking(dataSource.close()))
      yield Transactor.fromDataSource[F](dataSource, connectExecutionContext)

    private def createDataSource() =
      val driverConfig     = new SQLiteConfig().tap(_.enforceForeignKeys(true))
      val sqliteDataSource = new SQLiteDataSource(driverConfig).tap(_.setUrl(s"jdbc:sqlite:${settings.path.toAbsolutePath.normalize()}"))
      new HikariConfig()
        .tap(_.setDataSource(sqliteDataSource))
        .tap(_.setMaximumPoolSize(settings.maxSessions))
        .tap(_.setPoolName("photography-sqlite"))
        .pipe(new HikariDataSource(_))
