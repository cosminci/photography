package photography.adapters.http

import io.circe.{Decoder, HCursor, Json}
import io.github.iltotore.iron.circe.given
import photography.domain.album.PhotoId
import photography.domain.layout.*

import java.util.UUID

private[http] object PlacementCodec:
  private[http] def decodeTransform(cursor: HCursor): Decoder.Result[PhotoTransform] =
    for
      x        <- cursor.get[InDesignPoints]("x")
      y        <- cursor.get[InDesignPoints]("y")
      zoom     <- cursor.get[Zoom]("zoom")
      mirrored <- cursor.get[Boolean]("mirrored")
    yield PhotoTransform(Shift(x = x, y = y), mirrored = mirrored, zoom = zoom)

  def encodePlacement(id: UUID, slot: UUID, photo: PhotoId, transform: PhotoTransform): Json =
    val adjustment = Json.obj(
      "x"        -> Json.fromDoubleOrNull(transform.shift.x),
      "y"        -> Json.fromDoubleOrNull(transform.shift.y),
      "zoom"     -> Json.fromDoubleOrNull(transform.zoom),
      "mirrored" -> Json.fromBoolean(transform.mirrored)
    )
    Json.obj(
      "id"        -> Json.fromString(id.toString),
      "slotId"    -> Json.fromString(slot.toString),
      "photoId"   -> Json.fromString(photo.value.toString),
      "transform" -> adjustment
    )
