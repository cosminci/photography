package photography.adapters.sqlite

import cats.effect.{Async, Resource}
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import org.sqlite.{SQLiteConfig, SQLiteDataSource}
import org.typelevel.doobie.Transactor
import org.typelevel.doobie.util.ExecutionContexts

import java.nio.file.Path
import scala.util.chaining.*

trait SqliteConnection[F[_]]:
  def buildTransactor: Resource[F, Transactor[F]]

object SqliteConnection:

  def make[F[_]: Async](path: Path, connectionAcquisitionThreads: Int, maxSessions: Int): SqliteConnection[F] =
    new LiveSqliteConnection(path, connectionAcquisitionThreads, maxSessions)

  final private class LiveSqliteConnection[F[_]: Async](path: Path, connectionAcquisitionThreads: Int, maxSessions: Int) extends SqliteConnection[F]:
    override def buildTransactor: Resource[F, Transactor[F]] =
      for
        connectExecutionContext <- ExecutionContexts.fixedThreadPool[F](size = connectionAcquisitionThreads)
        dataSource              <- Resource.make(Async[F].blocking(createDataSource()))(dataSource => Async[F].blocking(dataSource.close()))
      yield Transactor.fromDataSource[F](dataSource, connectExecutionContext)

    private def createDataSource() =
      val driverConfig     = new SQLiteConfig().tap(_.enforceForeignKeys(true))
      val sqliteDataSource = new SQLiteDataSource(driverConfig).tap(_.setUrl(s"jdbc:sqlite:${path.toAbsolutePath.normalize()}"))
      new HikariConfig()
        .tap(_.setDataSource(sqliteDataSource))
        .tap(_.setMaximumPoolSize(maxSessions))
        .tap(_.setPoolName("photography-sqlite"))
        .pipe(new HikariDataSource(_))
