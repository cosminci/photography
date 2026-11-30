package photography.domain.layout

import io.github.iltotore.iron.autoRefine
import photography.domain.album.PhotoId
import java.util.UUID

enum CaptionCorner derives CanEqual:
  case TopLeft, TopRight, BottomLeft, BottomRight

enum PlacementRejection derives CanEqual:
  case PhotoNotInCollection, PhotoAlreadyUsed, SlotNotFound, PlacementNotFound, InvalidTransform

final case class Shift(x: InDesignPoints, y: InDesignPoints)

final case class PhotoTransform(shift: Shift, mirrored: Boolean, zoom: Zoom):
  def isEditable: Boolean = zoom >= 1.0 && zoom <= 5.0

object PhotoTransform:
  val identity: PhotoTransform = PhotoTransform(Shift(x = 0.0, y = 0.0), mirrored = false, zoom = 1.0)

opaque type SpreadPlacementId = UUID
object SpreadPlacementId:
  def apply(value: UUID): SpreadPlacementId         = value
  extension (id: SpreadPlacementId) def value: UUID = id

final case class SpreadPlacement(
    id: SpreadPlacementId,
    slot: PhotoSpreadSlotId,
    photo: PhotoId,
    transform: PhotoTransform,
    captionCorner: CaptionCorner
)
