package photography.app.runtime

import cats.effect.{Async, Resource}
import cats.effect.std.Mutex
import org.typelevel.doobie.{ConnectionIO, Transactor}
import org.typelevel.doobie.implicits.*
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.adapters.sqlite.album.{SqliteAlbumRepository, SqliteCountryRepository}
import photography.adapters.sqlite.chapter.SqliteChapterRepository
import photography.adapters.sqlite.spread.SqliteSpreadTemplateRepository
import photography.adapters.sqlite.photo.SqlitePhotoPlacementRepository
import photography.adapters.sqlite.cover.SqliteCoverRepository
import photography.adapters.filesystem.FilePhotoStorage
import photography.capabilities.{Clock, IdGenerator, Transaction}
import photography.adapters.sqlite.album.SqliteAlbumCompositionRepository
import photography.adapters.sqlite.spread.SqliteSpreadRepository
import photography.domain.album.*
import photography.domain.layout.SpreadTemplateId
import java.util.UUID
import photography.ports.photo.{PhotoRepository, ThumbnailStorage}
import photography.usecases.album.{AlbumManager, AlbumPageSize, BookExporter}
import photography.usecases.photo.{ChapterPhotoInventoryReader, PhotoManager, PhotoWriteReconciler}
import photography.ports.album.{AlbumRepository, AlbumCompositionRepository, CountryRepository}
import photography.usecases.chapter.ChapterMetadataManager
import photography.usecases.photo.ChapterPhotoImporter
import photography.usecases.photo.{AlbumPhotoEventPublisher, PhotoInventoryReader}
import photography.usecases.chapter.ChapterPlanner
import photography.ports.spread.SpreadTemplateRepository
import photography.usecases.spread.SpreadManager
import photography.usecases.cover.CoverManager
import photography.adapters.imageio.ImageIoPhotoThumbnailGenerator
import photography.adapters.sqlite.gear.SqliteGearRepository
import photography.usecases.gear.GearManager
import photography.usecases.chapter.ChapterGearManager
import photography.usecases.editing.{EditingGuard, EditorSessionManager}
import io.github.iltotore.iron.autoRefine

final case class Programs[F[_]](
    albums: AlbumManager[F],
    chapters: ChapterMetadataManager[F],
    gear: GearManager[F],
    chapterGear: ChapterGearManager[F],
    photos: PhotoManager[F],
    templates: SpreadTemplateRepository[F],
    inventory: ChapterPhotoInventoryReader[F],
    albumMetadata: AlbumRepository.MetadataReader[F],
    albumChapters: AlbumRepository.ChapterReader[F],
    membership: AlbumCompositionRepository.MembershipReader[F],
    countries: CountryRepository[F],
    eventPublisher: AlbumPhotoEventPublisher[F],
    spreads: SpreadManager[F],
    coverPlacements: CoverManager[F],
    editorSessions: EditorSessionManager[F],
    guard: EditingGuard[F],
    exporter: BookExporter[F]
)

trait ProgramsBuilder[F[_]]:
  def build: Resource[F, Programs[F]]

object ProgramsBuilder:
  def make[F[_]: Async: Logger: Clock: IdGenerator](
      sqlite: Transactor[F],
      pageSize: AlbumPageSize,
      photos: PhotoRepository[ConnectionIO],
      thumbnails: ThumbnailStorage[F],
      quality: ThumbnailQuality
  ): ProgramsBuilder[F] = new LiveProgramsBuilder(sqlite, pageSize, photos, thumbnails, quality)

  final private class LiveProgramsBuilder[F[_]: Async: Logger: Clock: IdGenerator](
      sqlite: Transactor[F],
      pageSize: AlbumPageSize,
      photos: PhotoRepository[ConnectionIO],
      thumbnails: ThumbnailStorage[F],
      quality: ThumbnailQuality
  ) extends ProgramsBuilder[F]:
    private given Logger[ConnectionIO] = Slf4jLogger.getLogger[ConnectionIO]
    private given Transaction[ConnectionIO, F] with
      override def run[A](program: ConnectionIO[A]): F[A]     = program.transact(sqlite)
      override def resolve[A](program: ConnectionIO[A]): F[A] = program.transact(sqlite)

    private val templates        = SqliteSpreadTemplateRepository.make[F](sqlite)
    private val composition      = SqliteAlbumCompositionRepository.make
    private val chapters         = SqliteChapterRepository.make
    private val albums           = SqliteAlbumRepository.make[F](sqlite)
    private val placements       = SqlitePhotoPlacementRepository.make
    private val spreads          = SqliteSpreadRepository.make
    private val covers           = SqliteCoverRepository.make
    private val coverPlacements  = CoverManager.make(covers, placements)
    private val inventory        = PhotoInventoryReader.make[F, ConnectionIO](photos, placements, chapters)
    private val planner          = ChapterPlanner.make(templates)
    private val gear             = SqliteGearRepository.make[F](sqlite)
    private val originals        = FilePhotoStorage.make[F]
    private val generator        = ImageIoPhotoThumbnailGenerator.make[F](quality)
    private val membership       = SqliteAlbumCompositionRepository.makeMembershipReader[F](sqlite)
    private val placementTargets = SqlitePhotoPlacementRepository.makeTargetReader[F](sqlite)
    private val reconciler       = PhotoWriteReconciler.make(photos, thumbnails)

    override def build: Resource[F, Programs[F]] =
      for
        mutex          <- Resource.eval(Mutex[F])
        sessions       <- Resource.eval(buildSessionManager(using mutex))
        eventPublisher <- Resource.eval(AlbumPhotoEventPublisher.make(albums))
        importer       <- buildImporter(eventPublisher)(using mutex)
        exporter       <- Resource.eval(BookExporter.make(albums, composition, chapters, coverPlacements, photos, gear))
      yield
        given Mutex[F] = mutex
        Programs(
          albums = AlbumManager.make(albums, templates, pageSize),
          chapters = ChapterMetadataManager.make(albums, chapters, planner, importer, photos),
          gear = GearManager.make(gear, chapters),
          chapterGear = ChapterGearManager.make(chapters, gear),
          photos = PhotoManager.make(originals, thumbnails, photos, generator, reconciler),
          templates = templates,
          inventory = ChapterPhotoInventoryReader.make(inventory, importer),
          albumMetadata = albums,
          albumChapters = albums,
          membership = membership,
          countries = SqliteCountryRepository.make[F](sqlite),
          eventPublisher = eventPublisher,
          spreads = SpreadManager.make(templates, composition, spreads, placements, defaultPhotoLayout),
          coverPlacements = coverPlacements,
          editorSessions = sessions,
          guard = EditingGuard.make(sessions, membership, placementTargets),
          exporter = exporter
        )

    private def buildImporter(eventPublisher: AlbumPhotoEventPublisher[F])(using Mutex[F]) =
      val buildManager = (guarded: Transaction[ConnectionIO, F]) =>
        given Transaction[ConnectionIO, F] = guarded
        PhotoManager.make(originals, thumbnails, photos, generator, reconciler)
      ChapterPhotoImporter.make(buildManager, reconciler, eventPublisher)

    private def buildSessionManager(using Mutex[F]) =
      EditorSessionManager.make[F](lease = 30L)

  private val defaultPhotoLayout = SpreadTemplateId(UUID.fromString("00000000-0000-0000-0000-000000000113"))
