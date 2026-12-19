package photography.adapters.http

import cats.effect.Async
import cats.syntax.all.*
import io.circe.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.Http4sDsl
import org.http4s.dsl.impl.OptionalQueryParamDecoderMatcher
import org.http4s.{Request, Response}
import photography.adapters.http.Routes.Route
import photography.domain.album.{AlbumId, PhotoId}
import photography.domain.editing.EditingTarget
import photography.domain.layout.*
import photography.usecases.editing.EditingGuard.Protection
import photography.usecases.spread.{ChapterComposer, SpreadEditor}

import java.util.UUID

object SpreadApi:
  def make[F[_]: Async](composer: ChapterComposer[F], editor: SpreadEditor[F]): Routes[F] = new LiveSpreadApi(composer, editor)

  final private class LiveSpreadApi[F[_]: Async](composer: ChapterComposer[F], editor: SpreadEditor[F]) extends Routes[F] with Http4sDsl[F]:
    private val transformDecoder = Decoder.instance(PlacementCodec.decodeTransform)

    override def routes: PartialFunction[Request[F], Route[F, ?]] = {
      case GET -> Root / "api" / "albums" / CanonicalId(album) / "spreads" / CanonicalId(spread) =>
        Route.public(readSpread(AlbumId(album), SpreadId(spread)))
      case DELETE -> Root / "api" / "albums" / CanonicalId(album) / "spreads" / CanonicalId(spread) :? ConfirmPlacements(maybeConfirm) =>
        delete(AlbumId(album), SpreadId(spread), maybeConfirm = maybeConfirm)
      case request @ PUT -> Root / "api" / "albums" / CanonicalId(album) / "spreads" / CanonicalId(spread) / "template" :?
          ConfirmPlacements(maybeConfirm) =>
        changeTemplate(AlbumId(album), SpreadId(spread), maybeConfirm = maybeConfirm, request)
      case request @ PUT -> Root / "api" / "albums" / CanonicalId(album) / "spreads" / CanonicalId(spread) / "bleed" =>
        Route(
          Routes.Access.Editor(Protection.OwnSpread(EditingTarget.Spread(SpreadId(spread)))),
          decode(request, bleedDecoder),
          (enabled: Boolean) => editor.setBleed(AlbumId(album), SpreadId(spread), enabled).flatMap(respond(respondWithSpread))
        )
      case request @ POST -> Root / "api" / "albums" / CanonicalId(album) / "spreads" / CanonicalId(spread) / "placements" =>
        editSpread(AlbumId(album), SpreadId(spread), request, placeDecoder)
      case DELETE ->
          Root / "api" / "albums" / CanonicalId(album) / "spreads" / CanonicalId(spread) / "placements" / CanonicalId(placement) =>
        Route.write(Protection.OwnSpread(EditingTarget.Spread(SpreadId(spread)))) {
          editor.editPlacements(AlbumId(album), SpreadId(spread), SpreadEditor.Edit.Remove(SpreadPlacementId(placement)))
            .flatMap(respond(respondWithSpread))
        }
      case request @ PATCH ->
          Root / "api" / "albums" / CanonicalId(album) / "spreads" / CanonicalId(spread) / "placements" / CanonicalId(placement) =>
        editSpread(AlbumId(album), SpreadId(spread), request, buildUpdateDecoder(placement))
    }

    private def readSpread(album: AlbumId, spread: SpreadId) =
      editor.readPlacements(album, spread).flatMap(respond(respondWithSpread))

    private def delete(album: AlbumId, spread: SpreadId, maybeConfirm: Option[String]) =
      val parsed = parseConfirmation(maybeValue = maybeConfirm).fold(
        message => BadRequest(Map("message" -> message)).map(_.asLeft[Boolean]),
        _.asRight[Response[F]].pure[F]
      )
      val deleteSpread = (confirm: Boolean) =>
        composer.delete(album, spread, confirmPlacements = confirm).flatMap:
          case ChapterComposer.DeleteResult.Deleted              => NoContent()
          case ChapterComposer.DeleteResult.Occupied(placements) => Conflict(encodeOccupied(placements))
          case ChapterComposer.DeleteResult.RejectedOpening      => BadRequest(Map("message" -> "Openings cannot be deleted"))
          case ChapterComposer.DeleteResult.AlbumNotFound        => NotFound(Map("code" -> "album_not_found"))
          case ChapterComposer.DeleteResult.SpreadNotFound       => NotFound(Map("code" -> "spread_not_found"))
          case ChapterComposer.DeleteResult.Failed               => InternalServerError(Map("code" -> "service_failure"))
      Route(Routes.Access.Editor(Protection.ChangeSpreads(Set(EditingTarget.Spread(spread)))), parsed, deleteSpread)

    private def changeTemplate(album: AlbumId, spread: SpreadId, maybeConfirm: Option[String], request: Request[F]) =
      val parsed = decode(request, templateDecoder).flatMap:
        case Left(response)  => response.asLeft[(SpreadTemplateId, Boolean)].pure[F]
        case Right(template) =>
          parseConfirmation(maybeValue = maybeConfirm).fold(
            message => BadRequest(Map("message" -> message)).map(_.asLeft[(SpreadTemplateId, Boolean)]),
            confirm => (template, confirm).asRight[Response[F]].pure[F]
          )
      Route(
        Routes.Access.Editor(Protection.OwnSpread(EditingTarget.Spread(spread))),
        parsed,
        (template, confirm) => editor.changeTemplate(album, spread, template, confirmPlacements = confirm).flatMap(respond(respondToTemplateChange))
      )

    private def editSpread(album: AlbumId, spread: SpreadId, request: Request[F], decoder: Decoder[SpreadEditor.Edit]) =
      Route(
        Routes.Access.Editor(Protection.OwnSpread(EditingTarget.Spread(spread))),
        decode(request, decoder),
        (edit: SpreadEditor.Edit) => editor.editPlacements(album, spread, edit).flatMap(respond(respondWithSpread))
      )

    private def respondToTemplateChange(value: SpreadEditor.Editable) =
      Ok(Json.obj("id" -> Json.fromString(value.spread.id.value.toString), "templateId" -> Json.fromString(value.spread.template.value.toString)))

    private def respond(current: SpreadEditor.Editable => F[Response[F]])(result: SpreadEditor.Result) = result match
      case SpreadEditor.Result.Current(value)       => current(value)
      case SpreadEditor.Result.Occupied(placements) => Conflict(encodeOccupied(placements))
      case SpreadEditor.Result.Rejected(reason)     => reject(reason)
      case SpreadEditor.Result.AlbumNotFound        => NotFound(Map("code" -> "album_not_found"))
      case SpreadEditor.Result.SpreadNotFound       => NotFound(Map("code" -> "spread_not_found"))
      case SpreadEditor.Result.Failed               => InternalServerError(Map("code" -> "service_failure"))

    private def reject(reason: SpreadEditor.Rejection) = reason match
      case SpreadEditor.Rejection.ContextMismatch  => BadRequest(Map("message" -> "Choose a layout for this spread's context"))
      case SpreadEditor.Rejection.UnknownTemplate  => BadRequest(Map("message" -> "Choose a layout from the catalog"))
      case SpreadEditor.Rejection.BleedUnavailable =>
        Conflict(Map("code" -> "bleed_unavailable", "message" -> "This spread has no eligible outer photo slots."))
      case SpreadEditor.Rejection.PhotoNotInCollection => Conflict(Map("code" -> "photo_not_in_collection"))
      case SpreadEditor.Rejection.PhotoAlreadyUsed     => Conflict(Map("code" -> "photo_already_used"))
      case SpreadEditor.Rejection.SlotNotFound         => Conflict(Map("code" -> "slot_not_found"))
      case SpreadEditor.Rejection.PlacementNotFound    => Conflict(Map("code" -> "placement_not_found"))
      case SpreadEditor.Rejection.InvalidTransform     => Conflict(Map("code" -> "invalid_transform"))

    private def parseConfirmation(maybeValue: Option[String]) =
      maybeValue.traverse {
        case "true"  => true.asRight[String]
        case "false" => false.asRight[String]
        case _       => "confirmPlacements must be true or false".asLeft[Boolean]
      }.map(_.contains(true))

    private def decode[A](request: Request[F], decoder: Decoder[A]) =
      JsonBody.decode(request, decoder, malformed = "Supply a valid JSON spread request")(_.message)
        .flatMap(_.fold(message => BadRequest(Map("message" -> message)).map(_.asLeft[A]), _.asRight[Response[F]].pure[F]))

    private val templateDecoder = Decoder.decodeString
      .emap(value => CanonicalId.unapply(value).map(SpreadTemplateId(_)).toRight("Template IDs must be canonical UUIDs"))
      .prepare(_.downField("templateId"))

    private val bleedDecoder = Decoder.instance[Boolean]: cursor =>
      Either.cond(cursor.keys.exists(_.toSet === Set("enabled")), right = (), DecodingFailure("Supply only enabled", Nil)) >>
        cursor.get[Boolean]("enabled")

    private def placeDecoder = Decoder.instance[SpreadEditor.Edit]: cursor =>
      if cursor.keys.exists(_.toSet === Set("slotId", "photoId")) then
        (decodeId(cursor, field = "slotId"), decodeId(cursor, field = "photoId")).mapN { (slot, photo) =>
          SpreadEditor.Edit.Place(PhotoSpreadSlotId(slot), PhotoId(photo))
        }
      else DecodingFailure("Supply slotId and photoId", Nil).asLeft

    private def buildUpdateDecoder(id: UUID) = Decoder.instance[SpreadEditor.Edit]: cursor =>
      if cursor.keys.exists(_.toSet === Set("slotId")) then
        decodeId(cursor, field = "slotId").map(slot => SpreadEditor.Edit.Move(SpreadPlacementId(id), PhotoSpreadSlotId(slot)))
      else if cursor.keys.exists(_.toSet === Set("transform")) then
        cursor.get[PhotoTransform]("transform")(using transformDecoder).map { transform =>
          SpreadEditor.Edit.Adjust(SpreadPlacementId(id), transform)
        }
      else if cursor.keys.exists(_.toSet === Set("captionCorner")) then
        cursor.get[CaptionCorner](k = "captionCorner")(using cornerDecoder).map { corner =>
          SpreadEditor.Edit.SetCaptionCorner(SpreadPlacementId(id), corner)
        }
      else DecodingFailure("Supply either slotId, transform or captionCorner", Nil).asLeft

    private val cornerDecoder = Decoder.decodeString.emap[CaptionCorner] {
      case "top_left"     => CaptionCorner.TopLeft.asRight[String]
      case "top_right"    => CaptionCorner.TopRight.asRight[String]
      case "bottom_left"  => CaptionCorner.BottomLeft.asRight[String]
      case "bottom_right" => CaptionCorner.BottomRight.asRight[String]
      case _              => "Select one of the four caption corners".asLeft[CaptionCorner]
    }

    private def decodeId(cursor: HCursor, field: String) =
      cursor.get[String](field).flatMap(value => CanonicalId.unapply(value).toRight(DecodingFailure("IDs must be canonical UUIDs", Nil)))

    private def encodeOccupied(placements: Int) =
      Json.obj("code" -> Json.fromString("spread_occupied"), "placements" -> Json.fromInt(placements))

    private def respondWithSpread(value: SpreadEditor.Editable) =
      encodeSpread(value).fold(
        reason => InternalServerError(Map("code" -> "invalid_spread_geometry", "message" -> reason)),
        Ok(_)
      )

    private def encodeSpread(value: SpreadEditor.Editable) =
      val spread     = value.spread
      val placements = spread.placements.map: placed =>
        PlacementCodec.encodePlacement(id = placed.id.value, slot = placed.slot.value, placed.photo, placed.transform)
          .deepMerge(Json.obj("captionCorner" -> Json.fromString(encodeCorner(placed.captionCorner))))
      val (kind, photos, maybeText) = spread match
        case opening: Spread.AlbumStart   => ("album_start", opening.photoSlots, opening.textSlot.some)
        case opening: Spread.ChapterStart => ("chapter_start", opening.photoSlots, opening.textSlot.some)
        case photo: Spread.PhotosOnly     => ("photos_only", photo.photoSlots.toList.toVector, None)
      photos.traverse(encodePhotoSlot).map: encodedPhotos =>
        val slots = encodedPhotos ++ maybeText.toList.toVector.map(text => encodeSlot(text.id.value, kind = "text", text.box))
        Json.obj(
          "id"             -> Json.fromString(spread.id.value.toString),
          "kind"           -> Json.fromString(kind),
          "templateId"     -> Json.fromString(spread.template.value.toString),
          "bleedEnabled"   -> Json.fromBoolean(spread.photos.exists(_.bleed.nonEmpty)),
          "bleedAvailable" -> Json.fromBoolean(value.bleedAvailable),
          "slots"          -> Json.arr(slots*),
          "placements"     -> Json.arr(placements*)
        )

    private def encodePhotoSlot(slot: SpreadSlot.Photo) =
      for
        content <- slot.contentBox
        visible <- slot.visibleBox
      yield encodeSlot(slot.id.value, kind = "photo", slot.box).deepMerge {
        Json.obj(
          "bleed"      -> Json.arr(SpreadEdge.values.toVector.filter(slot.bleed.contains).map(edge => Json.fromString(encodeEdge(edge)))*),
          "contentBox" -> encodeBox(content),
          "visibleBox" -> encodeBox(visible)
        )
      }

    private def encodeSlot(id: UUID, kind: String, box: SlotBox) =
      encodeBox(box).deepMerge(Json.obj("id" -> Json.fromString(id.toString), "kind" -> Json.fromString(kind)))

    private def encodeBox(box: SlotBox) =
      Json.obj(
        "x"      -> Json.fromDoubleOrNull(box.x),
        "y"      -> Json.fromDoubleOrNull(box.y),
        "width"  -> Json.fromDoubleOrNull(box.width),
        "height" -> Json.fromDoubleOrNull(box.height)
      )

    private def encodeEdge(edge: SpreadEdge) = edge match
      case SpreadEdge.Top    => "top"
      case SpreadEdge.Bottom => "bottom"
      case SpreadEdge.Left   => "left"
      case SpreadEdge.Right  => "right"

    private def encodeCorner(corner: CaptionCorner) = corner match
      case CaptionCorner.TopLeft     => "top_left"
      case CaptionCorner.TopRight    => "top_right"
      case CaptionCorner.BottomLeft  => "bottom_left"
      case CaptionCorner.BottomRight => "bottom_right"

    private object ConfirmPlacements extends OptionalQueryParamDecoderMatcher[String]("confirmPlacements")
