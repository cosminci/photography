package photography.usecases.album

import cats.MonadThrow
import cats.syntax.all.*
import org.typelevel.log4cats.Logger
import photography.capabilities.Transaction
import photography.domain.album.*
import photography.domain.gear.GearSelection
import photography.domain.layout.*
import photography.ports.album.AlbumCompositionRepository.{CompositionResult, Located, SpreadResult}
import photography.ports.album.{AlbumCompositionRepository, AlbumRepository}
import photography.ports.chapter.ChapterRepository
import photography.usecases.album.SavedAlbumReader.*

trait SavedAlbumReader[F[_]]:
  def read(album: AlbumId): F[Result]

object SavedAlbumReader:
  def make[F[_]: MonadThrow: Logger, Db[_]](
      albums: AlbumRepository.MetadataReader[F] & AlbumRepository.ChapterReader[F],
      composition: AlbumCompositionRepository.MembershipReader[Db] & AlbumCompositionRepository.SpreadReader[Db],
      chapters: ChapterRepository.GearReader[Db]
  )(using Transaction[Db, F]): SavedAlbumReader[F] = new LiveSavedAlbumReader(albums, composition, chapters)

  final private class LiveSavedAlbumReader[F[_]: MonadThrow: Logger, Db[_]](
      albums: AlbumRepository.MetadataReader[F] & AlbumRepository.ChapterReader[F],
      composition: AlbumCompositionRepository.MembershipReader[Db] & AlbumCompositionRepository.SpreadReader[Db],
      chapters: ChapterRepository.GearReader[Db]
  )(using Transaction[Db, F]) extends SavedAlbumReader[F]:
    override def read(album: AlbumId): F[Result] =
      albums.readMetadata(album).flatMap:
        case AlbumRepository.MetadataResult.Found(metadata) => assembleAlbum(metadata).map(Result.Found(_))
        case AlbumRepository.MetadataResult.NotFound        => Result.NotFound.pure[F]
        case _: AlbumRepository.MetadataResult.Failed       => raiseUnavailable[Result]("Album metadata unavailable")
      .handleErrorWith(error => Logger[F].error(error)(s"Saved album read failed for ${album.value}").as(Result.Failed))

    private def assembleAlbum(metadata: AlbumRepository.Metadata) =
      for
        saved   <- readChapters(metadata.id)
        members <- readComposition(metadata.id)
        opening <- findAlbumOpening(members).liftTo[F]
        loaded  <- saved.traverse(chapter => assembleChapter(metadata.id, chapter, members))
      yield Album(metadata.id, metadata.details, opening, loaded)

    private def readChapters(album: AlbumId) =
      albums.readChapters(album).flatMap:
        case AlbumRepository.ChaptersResult.Found(values) => values.pure[F]
        case _                                            => raiseUnavailable[Vector[ChapterMetadata]]("Album chapters unavailable")

    private def readComposition(album: AlbumId) =
      Transaction[Db, F].run(composition.readComposition(album)).flatMap:
        case CompositionResult.Found(values) => values.toList.traverse(member => readSpread(album, member.id))
        case _                               => raiseUnavailable[List[Located]]("Album composition unavailable")

    private def readSpread(album: AlbumId, spread: SpreadId) =
      Transaction[Db, F].run(composition.findSpread(album, spread)).flatMap:
        case SpreadResult.Found(value) => value.pure[F]
        case _                         => raiseUnavailable[Located]("Missing saved spread")

    private def findAlbumOpening(members: List[Located]) = members match
      case Located.AlbumOpening(value) :: rest if !rest.exists {
            case _: Located.AlbumOpening => true
            case _                       => false
          } => value.asRight[Throwable]
      case _ => new IllegalStateException("Album must begin with its only opening").asLeft[Spread.AlbumStart]

    private def assembleChapter(album: AlbumId, metadata: ChapterMetadata, members: List[Located]) =
      val owned = members.collect:
        case Located.ChapterOpening(owner, value) if owner.value === metadata.id.value => value
        case Located.Photo(owner, value) if owner.value === metadata.id.value          => value
      for
        (opening, photos) <- findChapterSpreads(owned).liftTo[F]
        gear              <- readChapterGear(album, metadata.id)
      yield Chapter(metadata, gear, opening, photos)

    private def findChapterSpreads(members: List[Spread]) = members match
      case (opening: Spread.ChapterStart) :: rest =>
        val photos = rest.collect { case photo: Spread.PhotosOnly => photo }.toVector
        Either.cond(photos.size === rest.size, (opening, photos), new IllegalStateException("Invalid chapter composition"))
      case _ => new IllegalStateException("Chapter must begin with its opening").asLeft[(Spread.ChapterStart, Vector[Spread.PhotosOnly])]

    private def readChapterGear(album: AlbumId, chapter: ChapterId) =
      Transaction[Db, F].run(chapters.readGear(album, chapter)).flatMap:
        case ChapterRepository.GearReadResult.Found(value) => value.pure[F]
        case _                                             => raiseUnavailable[GearSelection]("Chapter gear unavailable")

    private def raiseUnavailable[A](message: String): F[A] =
      new IllegalStateException(message).raiseError[F, A]

  enum Result:
    case Found(album: Album)
    case NotFound, Failed
