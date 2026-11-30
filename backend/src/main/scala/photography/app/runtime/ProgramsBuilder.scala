package photography.app.runtime

import cats.effect.{Async, Resource}
import org.typelevel.doobie.{ConnectionIO, Transactor}
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.adapters.http.BookExportJson
import photography.adapters.sqlite.album.{SqliteAlbumRepository, SqliteCountryRepository}
import photography.adapters.sqlite.SqliteTransaction
import photography.adapters.sqlite.chapter.SqliteChapterRepository
import photography.adapters.sqlite.spread.SqliteSpreadTemplateRepository
import photography.adapters.sqlite.photo.SqlitePhotoPlacementRepository
import photography.adapters.sqlite.cover.SqliteCoverRepository
import photography.adapters.filesystem.FilePhotoStorage
import photography.capabilities.{Clock, IdGenerator, MutationLock, Transaction}
import photography.adapters.sqlite.album.SqliteAlbumCompositionRepository
import photography.adapters.sqlite.spread.SqliteSpreadRepository
import photography.domain.album.*
import photography.ports.photo.{PhotoRepository, ThumbnailStorage}
import photography.usecases.album.{AlbumManager, AlbumPageSize, BookExport}
import photography.usecases.photo.{ChapterPhotoInventory, PhotoManager, PhotoWriteRecovery}
import photography.ports.album.{AlbumRepository, AlbumCompositionRepository, CountryRepository}
import photography.usecases.chapter.ChapterMetadataManager
import photography.usecases.photo.ChapterPhotoImport
import photography.usecases.photo.{AlbumPhotoEvents, PhotoInventory}
import photography.usecases.chapter.ChapterPlanning
import photography.ports.spread.SpreadTemplateRepository
import photography.usecases.spread.SpreadManager
import photography.usecases.cover.CoverManager
import photography.adapters.imageio.ImageIoPhotoThumbnailGenerator
import photography.adapters.sqlite.gear.SqliteGearRepository
import photography.usecases.gear.GearManager
import photography.usecases.chapter.ChapterManager
import photography.usecases.editing.{EditingAccess, EditorSessionManager}

final case class Programs[F[_]](
    albums: AlbumManager[F],
    chapters: ChapterMetadataManager[F],
    gear: GearManager[F],
    chapterGear: ChapterManager[F],
    photos: PhotoManager[F],
    templates: SpreadTemplateRepository[F],
    inventories: ChapterPhotoInventory[F],
    metadata: AlbumRepository.MetadataRead[F],
    chapterMetadata: AlbumRepository.ChapterRead[F],
    membership: AlbumCompositionRepository.MembershipRead[F],
    countries: CountryRepository[F],
    photoEvents: AlbumPhotoEvents[F],
    spreads: SpreadManager[F],
    coverPlacements: CoverManager[F],
    editorSessions: EditorSessionManager[F],
    editingAccess: EditingAccess[F],
    bookExport: BookExport[F]
)

trait ProgramsBuilder[F[_]]:
  def build: Resource[F, Programs[F]]

object ProgramsBuilder:
  def make[F[_]: Async: Logger: Clock: IdGenerator](
      sqlite: Transactor[F],
      pageSize: AlbumPageSize,
      photoRepository: PhotoRepository[ConnectionIO],
      thumbnails: ThumbnailStorage[F],
      quality: ThumbnailQuality
  ): ProgramsBuilder[F] = new LiveProgramsBuilder(sqlite, pageSize, photoRepository, thumbnails, quality)

  final private class LiveProgramsBuilder[F[_]: Async: Logger: Clock: IdGenerator](
      sqlite: Transactor[F],
      pageSize: AlbumPageSize,
      photoRepository: PhotoRepository[ConnectionIO],
      thumbnails: ThumbnailStorage[F],
      quality: ThumbnailQuality
  ) extends ProgramsBuilder[F]:
    private given Logger[ConnectionIO]                 = Slf4jLogger.getLogger[ConnectionIO]
    private given Transaction.Checked[ConnectionIO, F] = SqliteTransaction.make(sqlite)

    private val templates         = SqliteSpreadTemplateRepository.make[F](sqlite)
    private val albumComposition  = SqliteAlbumCompositionRepository.make
    private val chapterRepository = SqliteChapterRepository.make
    private val albumRepository   = SqliteAlbumRepository.make[F](sqlite)
    private val placements        = SqlitePhotoPlacementRepository.make
    private val spreadRepository  = SqliteSpreadRepository.make
    private val coverRepository   = SqliteCoverRepository.make
    private val coverManager      = CoverManager.make(coverRepository, placements)
    private val inventory         = PhotoInventory.make[F, ConnectionIO](photoRepository, placements, chapterRepository)
    private val planning          = ChapterPlanning.make(templates)
    private val gearRepository    = SqliteGearRepository.make[F](sqlite)
    private val storage           = FilePhotoStorage.make[F]
    private val generator         = ImageIoPhotoThumbnailGenerator.make[F](quality)
    private val membership        = SqliteAlbumCompositionRepository.makeMembershipRead[F](sqlite)
    private val photoTargets      = SqlitePhotoPlacementRepository.makeTargetRead[F](sqlite)
    private val recovery          = PhotoWriteRecovery.make(photoRepository, thumbnails)

    override def build: Resource[F, Programs[F]] =
      for
        mutationLock        <- Resource.eval(MutationLock.create[F])
        sessions            <- Resource.eval(EditorSessionManager.make[F](EditorSessionManager.standardLease, mutationLock))
        events              <- Resource.eval(AlbumPhotoEvents.make(albumRepository))
        imports             <- buildImports(events, mutationLock)
        exportSerialization <- Resource.eval(BookExportJson.make[F])
      yield
        val gear         = GearManager.make(gearRepository, chapterRepository, mutationLock)
        val bookExporter = BookExport.make(
          albumRepository.bookRead,
          albumComposition,
          chapterRepository,
          CoverManager.makeCompositionRead(coverRepository),
          photoRepository,
          gearRepository.catalogRead,
          exportSerialization
        )
        Programs(
          albums = AlbumManager.make(albumRepository, templates, pageSize),
          chapters = ChapterMetadataManager.make(albumRepository, chapterRepository, planning, imports, photoRepository, mutationLock),
          gear = gear,
          chapterGear = ChapterManager.make(chapterRepository, gear, mutationLock),
          photos = PhotoManager.make(storage, thumbnails, photoRepository, generator, recovery),
          templates = templates,
          inventories = ChapterPhotoInventory.make(inventory, imports),
          metadata = albumRepository,
          chapterMetadata = albumRepository,
          membership = membership,
          countries = SqliteCountryRepository.make[F](sqlite),
          photoEvents = events,
          spreads = SpreadManager.make(templates, albumComposition, spreadRepository, placements),
          coverPlacements = coverManager,
          editorSessions = sessions,
          editingAccess = EditingAccess.make(sessions, membership, photoTargets, mutationLock),
          bookExport = bookExporter
        )

    private def buildImports(events: AlbumPhotoEvents[F], mutationLock: MutationLock[F]) =
      val buildManager = (guarded: Transaction[ConnectionIO, F]) =>
        given Transaction[ConnectionIO, F] = guarded
        PhotoManager.make(storage, thumbnails, photoRepository, generator, recovery)
      ChapterPhotoImport.make(buildManager, recovery, events, mutationLock)
