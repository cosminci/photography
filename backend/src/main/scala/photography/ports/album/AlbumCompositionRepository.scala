package photography.ports.album

import cats.data.NonEmptyList
import photography.domain.album.{AlbumId, ChapterId}
import photography.domain.layout.{Spread, SpreadId}

trait AlbumCompositionRepository[Db[_]] extends AlbumCompositionRepository.SpreadReader[Db]:
  def hasAlbum(album: AlbumId): Db[Boolean]
  def countInteriorSpreads(album: AlbumId): Db[Int]
  def findChapterOrder(album: AlbumId, chapter: ChapterId): Db[List[SpreadId]]

object AlbumCompositionRepository:
  trait SpreadReader[Db[_]]:
    def findSpread(album: AlbumId, spread: SpreadId): Db[SpreadResult]

  trait MembershipReader[Db[_]]:
    def readComposition(album: AlbumId): Db[CompositionResult]
    def readOpening(album: AlbumId, maybeChapter: Option[ChapterId]): Db[OpeningResult]

  enum OpeningResult:
    case Found(spread: SpreadId)
    case AlbumNotFound, ChapterNotFound
    case Failed(reason: Failure)

  enum CompositionResult:
    case Found(members: NonEmptyList[Member])
    case AlbumNotFound
    case Failed(reason: Failure)

  enum Failure:
    case Unavailable

  enum SpreadResult:
    case Found(value: Located)
    case NotFound

  final case class Member(id: SpreadId, maybeChapter: Option[ChapterId])

  enum Located:
    case AlbumOpening(value: Spread.AlbumStart)
    case ChapterOpening(chapter: ChapterId, value: Spread.ChapterStart)
    case Photo(chapter: ChapterId, value: Spread.PhotosOnly)

    def spread: Spread = this match
      case AlbumOpening(value)     => value
      case opening: ChapterOpening => opening.value
      case photo: Photo            => photo.value
