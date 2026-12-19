package photography.ports.photo

import photography.domain.album.{AlbumId, ChapterId, PhotoId}
import photography.domain.editing.EditingTarget

trait PhotoPlacementRepository[Db[_]]
    extends PhotoPlacementRepository.PlacedPhotoReader[Db]
    with PhotoPlacementRepository.PlacementInspector[Db]

object PhotoPlacementRepository:
  trait PlacedPhotoReader[Db[_]]:
    def findPlacedPhotos(chapter: ChapterId): Db[FindResult]

  trait PlacementInspector[Db[_]]:
    def inspect(album: AlbumId, maybeChapter: Option[ChapterId], photo: PhotoId): Db[InspectResult]

  trait TargetReader[F[_]]:
    def findTarget(chapter: ChapterId, photo: PhotoId): F[TargetResult]

  enum TargetResult:
    case Found(maybeTarget: Option[EditingTarget])
    case PhotoNotFound, Failed

  enum InspectResult:
    case Found(inCollection: Boolean, placed: Boolean)
    case NotFound

  enum FindResult:
    case Found(photos: Set[PhotoId])
    case Failed
