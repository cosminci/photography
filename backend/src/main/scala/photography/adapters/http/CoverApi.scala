package photography.adapters.http

import cats.effect.Async
import cats.syntax.all.*
import io.circe.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.Http4sDsl
import org.http4s.{Request, Response}
import photography.adapters.http.Routes.Route
import photography.domain.album.{AlbumId, PhotoId}
import photography.domain.editing.EditingTarget
import photography.domain.layout.*
import photography.usecases.cover.CoverManager
import photography.usecases.cover.CoverManager.Composition
import photography.usecases.editing.EditingGuard.Protection

import java.util.UUID

object CoverApi:
  def make[F[_]: Async](covers: CoverManager[F]): Routes[F] = new LiveCoverApi(covers)

  final private class LiveCoverApi[F[_]: Async](covers: CoverManager[F]) extends Routes[F] with Http4sDsl[F]:
    private val transformDecoder = Decoder.instance(PlacementCodec.decodeTransform)

    override def routes: PartialFunction[Request[F], Route[F, ?]] = {
      case GET -> Root / "api" / "albums" / CanonicalId(album) / "cover" =>
        Route.public(readCover(AlbumId(album)))
      case request @ PUT -> Root / "api" / "albums" / CanonicalId(album) / "cover" / "spine-owner" =>
        Route(
          Routes.Access.Editor(Protection.OwnSpread(EditingTarget.Cover(AlbumId(album)))),
          decode(request, spineOwnerDecoder),
          (owner: SpineOwner) => covers.setSpineOwner(AlbumId(album), owner).flatMap(respondToSpineOwner)
        )
      case request @ POST -> Root / "api" / "albums" / CanonicalId(album) / "cover" / "placements" =>
        editCover(AlbumId(album), request, placeDecoder)
      case DELETE -> Root / "api" / "albums" / CanonicalId(album) / "cover" / "placements" / CanonicalId(placement) =>
        Route.write(Protection.OwnSpread(EditingTarget.Cover(AlbumId(album))))(
          covers.edit(AlbumId(album), CoverManager.Edit.Remove(CoverPlacementId(placement))).flatMap(respondToEdit)
        )
      case request @ PATCH -> Root / "api" / "albums" / CanonicalId(album) / "cover" / "placements" / CanonicalId(placement) =>
        editCover(AlbumId(album), request, buildUpdateDecoder(placement))
    }

    private def readCover(album: AlbumId) =
      covers.read(album).flatMap:
        case CoverManager.ReadResult.Found(value)  => Ok(encodeCover(value))
        case CoverManager.ReadResult.CoverNotFound => NotFound(Map("code" -> "cover_not_found"))
        case CoverManager.ReadResult.Failed        => InternalServerError(Map("code" -> "service_failure"))

    private def editCover(album: AlbumId, request: Request[F], decoder: Decoder[CoverManager.Edit]) =
      Route(
        Routes.Access.Editor(Protection.OwnSpread(EditingTarget.Cover(album))),
        decode(request, decoder),
        (edit: CoverManager.Edit) => covers.edit(album, edit).flatMap(respondToEdit)
      )

    private def respondToEdit(result: CoverManager.Result) = result match
      case CoverManager.Result.Saved(value)     => Ok(encodeCover(value))
      case CoverManager.Result.Rejected(reason) => Conflict(Map("code" -> explainFailure(reason)))
      case CoverManager.Result.CoverNotFound    => NotFound(Map("code" -> "cover_not_found"))
      case CoverManager.Result.Failed           => InternalServerError(Map("code" -> "service_failure"))

    private def respondToSpineOwner(result: CoverManager.SetSpineOwnerResult) = result match
      case CoverManager.SetSpineOwnerResult.Saved(value)  => Ok(encodeCover(value))
      case CoverManager.SetSpineOwnerResult.CoverNotFound => NotFound(Map("code" -> "cover_not_found"))
      case CoverManager.SetSpineOwnerResult.Failed        => InternalServerError(Map("code" -> "service_failure"))

    private def explainFailure(reason: CoverManager.Failure) = reason match
      case CoverManager.Failure.PhotoNotInCollection => "photo_not_in_collection"
      case CoverManager.Failure.PhotoAlreadyUsed     => "photo_already_used"
      case CoverManager.Failure.SlotNotFound         => "slot_not_found"
      case CoverManager.Failure.PlacementNotFound    => "placement_not_found"
      case CoverManager.Failure.InvalidTransform     => "invalid_transform"

    private def decode[A](request: Request[F], decoder: Decoder[A]) =
      JsonBody.decode(request, decoder, malformed = "Supply a valid JSON placement request")(_.message)
        .flatMap(_.fold(message => BadRequest(Map("message" -> message)).map(_.asLeft[A]), _.asRight[Response[F]].pure[F]))

    private val spineOwnerDecoder = Decoder.instance[SpineOwner]: cursor =>
      val ownerDecoder = Decoder.decodeString.emap[SpineOwner] {
        case "front" => SpineOwner.Front.asRight[String]
        case "back"  => SpineOwner.Back.asRight[String]
        case _       => "Select front or back".asLeft[SpineOwner]
      }
      Either.cond(cursor.keys.exists(_.toSet === Set("owner")), right = (), DecodingFailure("Supply only owner", Nil)) >>
        cursor.get[SpineOwner]("owner")(using ownerDecoder)

    private def placeDecoder = Decoder.instance[CoverManager.Edit]: cursor =>
      if cursor.keys.exists(_.toSet === Set("slotId", "photoId")) then
        (decodeId(cursor, field = "slotId"), decodeId(cursor, field = "photoId")).mapN { (slot, photo) =>
          CoverManager.Edit.Place(CoverSlotId(slot), PhotoId(photo))
        }
      else DecodingFailure("Supply slotId and photoId", Nil).asLeft

    private def buildUpdateDecoder(id: UUID) = Decoder.instance[CoverManager.Edit]: cursor =>
      if cursor.keys.exists(_.toSet === Set("slotId")) then
        decodeId(cursor, field = "slotId").map(slot => CoverManager.Edit.Move(CoverPlacementId(id), CoverSlotId(slot)))
      else if cursor.keys.exists(_.toSet === Set("transform")) then
        cursor.get[PhotoTransform]("transform")(using transformDecoder).map { transform =>
          CoverManager.Edit.Adjust(CoverPlacementId(id), transform)
        }
      else DecodingFailure("Supply either slotId or transform", Nil).asLeft

    private def decodeId(cursor: HCursor, field: String) =
      cursor.get[String](field).flatMap(value => CanonicalId.unapply(value).toRight(DecodingFailure("IDs must be canonical UUIDs", Nil)))

    private def encodeCover(value: Composition) =
      val placements = value.placements.map: placed =>
        PlacementCodec.encodePlacement(id = placed.id.value, slot = placed.slot.value, placed.photo, placed.transform)
      val spine = value.cover.spineOwner match
        case SpineOwner.Front => "front"
        case SpineOwner.Back  => "back"
      Json.obj(
        "frontSlotId" -> Json.fromString(value.cover.front.id.value.toString),
        "backSlotId"  -> Json.fromString(value.cover.back.id.value.toString),
        "spineOwner"  -> Json.fromString(spine),
        "pageCount"   -> Json.fromLong(value.dimensions.pageCount),
        "placements"  -> Json.arr(placements*),
        "geometry"    -> encodeGeometry(value.dimensions, value.cover.spineOwner)
      )

    private def encodeGeometry(dimensions: CoverDimensions, owner: SpineOwner) =
      Json.obj(
        "width"      -> Json.fromDoubleOrNull(dimensions.width),
        "height"     -> Json.fromDoubleOrNull(dimensions.height),
        "spineStart" -> Json.fromDoubleOrNull(dimensions.spineStart),
        "spineWidth" -> Json.fromDoubleOrNull(dimensions.spineWidth),
        "front"      -> encodeFrame(dimensions.frontFrame(owner)),
        "back"       -> encodeFrame(dimensions.backFrame(owner))
      )

    private def encodeFrame(frame: PrintFrame) =
      Json.obj(
        "x"      -> Json.fromDoubleOrNull(frame.x),
        "width"  -> Json.fromDoubleOrNull(frame.width),
        "height" -> Json.fromDoubleOrNull(frame.height)
      )
