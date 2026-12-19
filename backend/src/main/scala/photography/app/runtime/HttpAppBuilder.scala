package photography.app.runtime

import cats.effect.std.Mutex
import cats.effect.{Async, Resource}
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import org.http4s.{HttpApp, HttpRoutes}
import org.typelevel.doobie.implicits.*
import org.typelevel.doobie.{ConnectionIO, Transactor}
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.adapters.filesystem.FilePhotoStorage
import photography.adapters.http.*
import photography.adapters.imageio.ImageIoPhotoThumbnailGenerator
import photography.adapters.sqlite.album.{SqliteAlbumCompositionRepository, SqliteAlbumRepository, SqliteCountryRepository}
import photography.adapters.sqlite.chapter.SqliteChapterRepository
import photography.adapters.sqlite.cover.SqliteCoverRepository
import photography.adapters.sqlite.gear.SqliteGearRepository
import photography.adapters.sqlite.photo.SqlitePhotoPlacementRepository
import photography.adapters.sqlite.spread.{SqliteSpreadRepository, SqliteSpreadTemplateRepository}
import photography.app.config.AlbumsConfig
import photography.capabilities.{Clock, IdGenerator, Transaction}
import photography.domain.album.*
import photography.domain.layout.SpreadTemplateId
import photography.ports.photo.{PhotoRepository, ThumbnailStorage}
import photography.usecases.album.{AlbumManager, BookExporter, SavedAlbumReader}
import photography.usecases.chapter.*
import photography.usecases.cover.CoverManager
import photography.usecases.editing.{EditingGuard, EditorSessionManager}
import photography.usecases.gear.GearManager
import photography.usecases.photo.*
import photography.usecases.spread.{ChapterComposer, SpreadEditor}

import java.util.UUID

trait HttpAppBuilder[F[_]]:
  def build: Resource[F, HttpApp[F]]

object HttpAppBuilder:
  def make[F[_]: Async: Logger: Clock: IdGenerator](
      sqlite: Transactor[F],
      albums: AlbumsConfig,
      photos: PhotoRepository[ConnectionIO],
      thumbnails: ThumbnailStorage[F],
      quality: ThumbnailQuality
  ): HttpAppBuilder[F] = new LiveHttpAppBuilder(sqlite, albums, photos, thumbnails, quality)

  final private class LiveHttpAppBuilder[F[_]: Async: Logger: Clock: IdGenerator](
      sqlite: Transactor[F],
      albums: AlbumsConfig,
      photos: PhotoRepository[ConnectionIO],
      thumbnails: ThumbnailStorage[F],
      quality: ThumbnailQuality
  ) extends HttpAppBuilder[F]:
    private given Logger[ConnectionIO] = Slf4jLogger.getLogger[ConnectionIO]
    private given Transaction[ConnectionIO, F] with
      override def run[A](program: ConnectionIO[A]): F[A]     = program.transact(sqlite)
      override def resolve[A](program: ConnectionIO[A]): F[A] = program.transact(sqlite)

    private val templates        = SqliteSpreadTemplateRepository.make[F](sqlite)
    private val composition      = SqliteAlbumCompositionRepository.make
    private val chapters         = SqliteChapterRepository.make
    private val savedAlbums      = SqliteAlbumRepository.make[F](sqlite)
    private val placements       = SqlitePhotoPlacementRepository.make
    private val spreads          = SqliteSpreadRepository.make
    private val covers           = SqliteCoverRepository.make
    private val coverPlacements  = CoverManager.make(covers, placements)
    private val inventory        = PhotoInventoryReader.make[F, ConnectionIO](photos, placements, chapters)
    private val planner          = ChapterPlanner.make(savedAlbums, templates)
    private val gear             = SqliteGearRepository.make[F](sqlite)
    private val originals        = FilePhotoStorage.make[F]
    private val generator        = ImageIoPhotoThumbnailGenerator.make[F](quality)
    private val membership       = SqliteAlbumCompositionRepository.makeMembershipReader[F](sqlite)
    private val placementTargets = SqlitePhotoPlacementRepository.makeTargetReader[F](sqlite)
    private val reconciler       = PhotoWriteReconciler.make(photos, thumbnails)
    private val albumReader      = SavedAlbumReader.make(savedAlbums, composition, chapters)

    override def build: Resource[F, HttpApp[F]] =
      Resource.eval(Mutex[F]).flatMap(mutex => buildSite(using mutex))

    private def buildSite(using Mutex[F]) =
      for
        sessions       <- Resource.eval(buildSessionManager)
        eventPublisher <- Resource.eval(AlbumPhotoEventPublisher.make(savedAlbums))
        importer       <- buildImporter(eventPublisher)
        exporter       <- Resource.eval(BookExporter.make(albumReader, coverPlacements, photos, gear))
        site           <- StaticSite.make(buildApi(sessions, eventPublisher, exporter, buildChapterRoutes(importer)), assetRoot = "frontend")
      yield site.app

    private def buildApi(
        sessions: EditorSessionManager[F] & EditorSessionManager.Authorizer[F],
        eventPublisher: AlbumPhotoEventPublisher[F],
        exporter: BookExporter[F],
        chapterRoutes: List[Routes[F]]
    )(using Mutex[F]) =
      val albumManager                 = AlbumManager.make(savedAlbums, templates, albums.pageSize)
      val countries                    = SqliteCountryRepository.make[F](sqlite)
      val gearManager                  = GearManager.make(gear, chapters)
      val composer                     = ChapterComposer.make(templates, composition, spreads, defaultPhotoLayout)
      val editor                       = SpreadEditor.make(templates, composition, spreads, placements)
      val guard                        = EditingGuard.make(sessions, membership, placementTargets)
      val definitions: List[Routes[F]] = List(
        HealthRoutes.make[F],
        EditorSessionApi.make(sessions),
        AlbumApi.make(albumManager, savedAlbums),
        BookExportApi.make(exporter)
      ) ++ chapterRoutes ++ List(
        ThumbnailApi.make(thumbnails),
        AlbumPhotoEventsApi.make(eventPublisher),
        AlbumCompositionApi.make(membership),
        CountryApi.make(countries),
        PhotoSourceApi.make(albums.photoRoot),
        SpreadTemplateApi.make(templates),
        GearApi.make(gearManager),
        ChapterCompositionApi.make(composer),
        SpreadApi.make(composer, editor),
        CoverApi.make(coverPlacements)
      )
      definitions.map(Routes.make(guard)).foldLeft(HttpRoutes.empty[F])(_ <+> _)

    private def buildChapterRoutes(importer: ChapterPhotoImporter[F])(using Mutex[F]) =
      val chapterManager = ChapterMetadataManager.make(chapters, planner, importer, photos)
      val chapterGear    = ChapterGearManager.make(chapters, gear)
      val photoInventory = ChapterPhotoInventoryReader.make(inventory, importer)
      val photoManager   = PhotoManager.make(originals, thumbnails, photos, generator, reconciler)
      List[Routes[F]](ChapterApi.make(chapterManager, savedAlbums, chapterGear), PhotosApi.make(photoInventory, photoManager))

    private def buildImporter(eventPublisher: AlbumPhotoEventPublisher[F])(using Mutex[F]) =
      val buildManager = (guarded: Transaction[ConnectionIO, F]) =>
        given Transaction[ConnectionIO, F] = guarded
        PhotoManager.make(originals, thumbnails, photos, generator, reconciler)
      ChapterPhotoImporter.make(buildManager, reconciler, eventPublisher)

    private def buildSessionManager(using Mutex[F]) =
      EditorSessionManager.make[F](lease = 30L)

  private val defaultPhotoLayout = SpreadTemplateId(UUID.fromString("00000000-0000-0000-0000-000000000113"))
