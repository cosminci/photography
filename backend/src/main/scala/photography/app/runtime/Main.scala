package photography.app.runtime

import cats.effect.{IO, IOApp}
import cats.syntax.all.*
import fs2.io.net.Network
import org.http4s.HttpApp
import org.http4s.ember.server.EmberServerBuilder
import org.typelevel.doobie.ConnectionIO
import org.typelevel.doobie.implicits.*
import org.typelevel.log4cats.slf4j.Slf4jLogger
import org.typelevel.log4cats.{Logger, StructuredLogger}
import photography.adapters.filesystem.FileThumbnailStorage
import photography.adapters.sqlite.photo.SqlitePhotoRepository
import photography.app.config.{AppConfig, HttpServerConfig}
import photography.capabilities.{Clock, IdGenerator, Transaction}
import photography.usecases.photo.PhotoWriteReconciler

import scala.concurrent.duration.*

object Main extends IOApp.Simple:

  implicit val logger: StructuredLogger[IO] = Slf4jLogger.getLoggerFromName("[Photography]")
  private given Logger[ConnectionIO]        = Slf4jLogger.getLoggerFromName("[Photography]")
  private given IdGenerator[IO]             = IdGenerator.make[IO]
  private given Clock[IO]                   = Clock.make[IO]

  override def run: IO[Unit] =
    AppConfig.make.flatMap: config =>
      AppResourcesBuilder.make(config.sqlite).build[IO].use: resources =>
        given Transaction[ConnectionIO, IO] with
          override def run[A](program: ConnectionIO[A]): IO[A]     = program.transact(resources.sqlite)
          override def resolve[A](program: ConnectionIO[A]): IO[A] = program.transact(resources.sqlite)
        val photos                    = SqlitePhotoRepository.make
        val thumbnails                = FileThumbnailStorage.make[IO](config.thumbnails.root)
        val reconciler                = PhotoWriteReconciler.make(photos, thumbnails)
        val reconcileUnfinishedWrites = reconciler.reconcileUnfinished.flatMap:
          case PhotoWriteReconciler.ReconcileResult.Reconciled      => IO.unit
          case failure: PhotoWriteReconciler.ReconcileResult.Failed =>
            new IllegalStateException(s"Photo write reconciliation failed: ${failure.issues}").raiseError[IO, Unit]
        val httpApp = HttpAppBuilder.make[IO](resources.sqlite, config.albums, photos, thumbnails, config.thumbnails.quality).build
        val serve   = httpApp.use(app => buildHttpServer(config.http, app).useForever.void)
        for
          _ <- resources.flyway.migrate
          _ <- reconcileUnfinishedWrites
          _ <- logger.info(s"Migrations applied; serving on ${config.http.host}:${config.http.port}")
          _ <- serve
        yield ()

  private def buildHttpServer(config: HttpServerConfig, app: HttpApp[IO]) =
    EmberServerBuilder.default[IO].withHost(config.host).withPort(config.port).withIdleTimeout(60.seconds).withHttpApp(app).build
