package photography.app.runtime

import cats.effect.IO
import cats.effect.IOApp
import cats.syntax.all.*
import fs2.io.net.Network
import org.http4s.HttpApp
import org.http4s.HttpRoutes
import org.http4s.ember.server.EmberServerBuilder
import org.typelevel.doobie.ConnectionIO
import org.typelevel.doobie.implicits.*
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.StructuredLogger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.adapters.filesystem.FileThumbnailStorage
import photography.adapters.http.AlbumApi
import photography.adapters.http.AlbumCompositionApi
import photography.adapters.http.AlbumPhotoEventsApi
import photography.adapters.http.AlbumSpreadApi
import photography.adapters.http.BookExportApi
import photography.adapters.http.ChapterApi
import photography.adapters.http.ChapterCompositionApi
import photography.adapters.http.CountryApi
import photography.adapters.http.EditorSessionApi
import photography.adapters.http.GearApi
import photography.adapters.http.HealthRoutes
import photography.adapters.http.PhotoPlacementApi
import photography.adapters.http.PhotoSourceApi
import photography.adapters.http.PhotosApi
import photography.adapters.http.Routes
import photography.adapters.http.SpreadTemplateApi
import photography.adapters.http.StaticSite
import photography.adapters.http.ThumbnailApi
import photography.adapters.sqlite.photo.SqlitePhotoRepository
import photography.app.config.AppConfig
import photography.app.config.HttpServerConfig
import photography.capabilities.Clock
import photography.capabilities.IdGenerator
import photography.capabilities.Transaction
import photography.ports.photo.ThumbnailStorage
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
        val pageSize      = config.albums.pageSize
        val photoRoot     = config.albums.photoRoot
        val quality       = config.thumbnails.quality
        val buildPrograms = ProgramsBuilder.make[IO](resources.sqlite, pageSize, photos, thumbnails, quality).build
        val serve         = buildPrograms.use: programs =>
          val server = buildHttpApp(programs, thumbnails, photoRoot).flatMap(httpApp => buildHttpServer(config.http, httpApp))
          server.useForever.void
        for
          _ <- resources.flyway.migrate
          _ <- reconcileUnfinishedWrites
          _ <- logger.info(s"Migrations applied; serving on ${config.http.host}:${config.http.port}")
          _ <- serve
        yield ()

  private def buildHttpApp(programs: Programs[IO], thumbnails: ThumbnailStorage[IO], photoRoot: photography.domain.album.PhotoSource) =
    val definitions: List[Routes[IO]] = List(
      HealthRoutes.make[IO],
      EditorSessionApi.make(programs.editorSessions),
      AlbumApi.make(programs.albums, programs.albumMetadata),
      BookExportApi.make(programs.exporter),
      ChapterApi.make(programs.chapters, programs.albumChapters, programs.chapterGear),
      PhotosApi.make(programs.inventory, programs.photos),
      ThumbnailApi.make(thumbnails),
      AlbumPhotoEventsApi.make(programs.eventPublisher),
      AlbumCompositionApi.make(programs.membership),
      CountryApi.make(programs.countries),
      PhotoSourceApi.make(photoRoot),
      SpreadTemplateApi.make(programs.templates),
      GearApi.make(programs.gear),
      ChapterCompositionApi.make(programs.spreads),
      AlbumSpreadApi.make(programs.spreads),
      PhotoPlacementApi.make(programs.spreads, programs.coverPlacements)
    )
    val api = definitions.map(Routes.make(programs.guard)).foldLeft(HttpRoutes.empty[IO])(_ <+> _)
    StaticSite.make(api, assetRoot = "frontend").map(_.app)

  private def buildHttpServer(config: HttpServerConfig, app: HttpApp[IO]) =
    EmberServerBuilder.default[IO].withHost(config.host).withPort(config.port).withIdleTimeout(60.seconds).withHttpApp(app).build
