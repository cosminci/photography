package photography.ports.photo

import photography.domain.album.*
import io.github.iltotore.iron.*
import io.github.iltotore.iron.constraint.all.*

trait ThumbnailStorage[F[_]] extends ThumbnailStorage.Read[F]:
  def storeThumbnail(location: ThumbnailLocation, image: EncodedThumbnail): F[ThumbnailStorage.StoreResult]
  def removeThumbnail(location: ThumbnailLocation): F[ThumbnailStorage.RemoveResult]

object ThumbnailStorage:
  trait Read[F[_]]:
    def readThumbnail(location: ThumbnailLocation, version: String :| Not[Blank]): F[ReadResult]

  enum StoreResult:
    case Stored(thumbnail: Thumbnail)
    case Failed

  enum RemoveResult:
    case Removed, Failed

  enum ReadResult:
    case Read(bytes: ThumbnailBytes)
    case NotFound, Failed
