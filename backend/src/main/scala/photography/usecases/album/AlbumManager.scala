package photography.usecases.album

import cats.effect.kernel.MonadCancelThrow
import cats.syntax.all.*
import io.github.iltotore.iron.*
import io.github.iltotore.iron.constraint.all.*
import photography.capabilities.{Clock, IdGenerator}
import photography.domain.album.{Album, AlbumAuthors, AlbumId, AlbumTitle, AlbumYear, Author, Chapter}
import photography.domain.layout.*
import photography.ports.album.AlbumRepository
import photography.usecases.album.AlbumManager.*
import photography.ports.spread.SpreadTemplateRepository.{DefaultRead, DefaultResult}

import java.time.temporal.ChronoUnit

trait AlbumManager[F[_]]:
  def list(page: Int): F[ListAlbumsResult]
  def create(year: AlbumYear): F[CreateAlbumResult]
  def rename(id: AlbumId, title: AlbumTitle): F[RenameResult]
  def saveSynopsis(album: AlbumId, text: String): F[SaveSynopsisResult]
  def saveAuthors(album: AlbumId, authors: AlbumAuthors): F[SaveAuthorsResult]

type AlbumPageSize = Int :| Positive

object AlbumManager:
  def make[F[_]: MonadCancelThrow: IdGenerator: Clock](
      repository: AlbumRepository[F],
      spreads: DefaultRead[F],
      pageSize: AlbumPageSize
  ): AlbumManager[F] =
    new LiveAlbumManager(repository, spreads, pageSize)

  final private class LiveAlbumManager[F[_]: MonadCancelThrow: IdGenerator: Clock](
      repository: AlbumRepository[F],
      spreads: DefaultRead[F],
      pageSize: AlbumPageSize
  ) extends AlbumManager[F]:

    override def list(page: Int): F[ListAlbumsResult] =
      repository.list(offset = 0, limit = pageSize).flatMap:
        case _: AlbumRepository.ListResult.Failed         => ListAlbumsResult.Failed.pure[F]
        case AlbumRepository.ListResult.Listed(firstPage) =>
          val totalAlbums      = firstPage.totalAlbums
          val totalPages       = ((totalAlbums + pageSize - 1) / pageSize).toInt
          val selectedPage     = if totalPages === 0 then 1 else page.max(1).min(totalPages)
          val offset           = (selectedPage - 1) * pageSize
          val listSelectedPage =
            if offset === 0 then AlbumRepository.ListResult.Listed(firstPage).pure[F] else repository.list(offset = offset, limit = pageSize)
          listSelectedPage.map:
            case AlbumRepository.ListResult.Listed(slice) =>
              val albumPage =
                AlbumPage(albums = slice.albums, page = selectedPage, pageSize = pageSize, totalAlbums = totalAlbums, totalPages = totalPages)
              ListAlbumsResult.Listed(albumPage)
            case _: AlbumRepository.ListResult.Failed => ListAlbumsResult.Failed

    override def create(year: AlbumYear): F[CreateAlbumResult] =
      spreads.readDefaultAlbumStart.flatMap:
        case DefaultResult.Found(template) =>
          val title = s"Journey of the Shepherds $year".refineUnsafe[Not[Empty] & Not[Blank]]
          buildInitialComposition(year, title, template).flatMap { case (album, cover) =>
            repository.create(album, cover).map:
              case AlbumRepository.CreateResult.Created         => CreateAlbumResult.Created(album)
              case AlbumRepository.CreateResult.YearAlreadyUsed => CreateAlbumResult.YearAlreadyUsed
              case _: AlbumRepository.CreateResult.Failed       => CreateAlbumResult.Failed
          }
        case DefaultResult.Failed => CreateAlbumResult.Failed.pure[F]

    override def rename(id: AlbumId, title: AlbumTitle): F[RenameResult] =
      repository.rename(id, title = title).map:
        case AlbumRepository.RenameResult.Renamed(album) => RenameResult.Renamed(album)
        case AlbumRepository.RenameResult.NotFound       => RenameResult.NotFound
        case AlbumRepository.RenameResult.Failed         => RenameResult.Failed
        case AlbumRepository.RenameResult.Uncertain      => RenameResult.Uncertain

    override def saveSynopsis(album: AlbumId, text: String): F[SaveSynopsisResult] =
      repository.saveSynopsis(album, text = text).map:
        case AlbumRepository.SaveSynopsisResult.Saved(updated) => SaveSynopsisResult.Saved(updated)
        case AlbumRepository.SaveSynopsisResult.NotFound       => SaveSynopsisResult.NotFound
        case AlbumRepository.SaveSynopsisResult.Failed         => SaveSynopsisResult.Failed
        case AlbumRepository.SaveSynopsisResult.Uncertain      => SaveSynopsisResult.Uncertain

    override def saveAuthors(album: AlbumId, authors: AlbumAuthors): F[SaveAuthorsResult] =
      repository.saveAuthors(album, authors).map:
        case AlbumRepository.SaveAuthorsResult.Saved(updated) => SaveAuthorsResult.Saved(updated)
        case AlbumRepository.SaveAuthorsResult.NotFound       => SaveAuthorsResult.NotFound
        case AlbumRepository.SaveAuthorsResult.Failed         => SaveAuthorsResult.Failed
        case AlbumRepository.SaveAuthorsResult.Uncertain      => SaveAuthorsResult.Uncertain

    private def buildInitialComposition(year: AlbumYear, title: AlbumTitle, template: SpreadTemplate.AlbumStart) =
      val newPhotos =
        template.photoSlots.traverse(box => IdGenerator[F].generateId.map(id => SpreadSlot.Photo(PhotoSpreadSlotId(id), box, bleed = Set.empty)))
      for
        albumId   <- IdGenerator[F].generateId.map(AlbumId(_))
        spreadId  <- IdGenerator[F].generateId.map(SpreadId(_))
        photos    <- newPhotos
        text      <- IdGenerator[F].generateId.map(id => SpreadSlot.Text(TextSpreadSlotId(id), template.textSlot))
        frontId   <- IdGenerator[F].generateId.map(CoverSlotId(_))
        backId    <- IdGenerator[F].generateId.map(CoverSlotId(_))
        createdAt <- Clock[F].readInstant.map(_.truncatedTo(ChronoUnit.MILLIS))
      yield
        val start = Spread.AlbumStart(spreadId, template.id, photoSlots = photos, textSlot = text, placements = Vector.empty[SpreadPlacement])
        val album =
          Album(albumId, year = year, title = title, synopsis = "", Author.all, createdAt = createdAt, start, chapters = Vector.empty[Chapter])
        val cover = Cover(albumId, SpineOwner.Front, front = CoverSlot(frontId), back = CoverSlot(backId))
        (album, cover)

  final case class AlbumPage(albums: Vector[AlbumRepository.Metadata], page: Int, pageSize: Int, totalAlbums: Long, totalPages: Int)

  enum ListAlbumsResult derives CanEqual:
    case Listed(page: AlbumPage)
    case Failed

  enum CreateAlbumResult derives CanEqual:
    case Created(album: Album)
    case YearAlreadyUsed, Failed

  enum RenameResult derives CanEqual:
    case Renamed(album: AlbumRepository.Metadata)
    case NotFound, Failed, Uncertain

  enum SaveSynopsisResult derives CanEqual:
    case Saved(album: AlbumRepository.Metadata)
    case NotFound, Failed, Uncertain

  enum SaveAuthorsResult derives CanEqual:
    case Saved(album: AlbumRepository.Metadata)
    case NotFound, Failed, Uncertain
