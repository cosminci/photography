package photography.usecases.spread

import cats.MonadThrow
import cats.effect.kernel.MonadCancelThrow
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import org.typelevel.log4cats.Logger
import photography.capabilities.{IdGenerator, Transaction}
import photography.domain.album.*
import photography.domain.layout.*
import photography.ports.album.AlbumCompositionRepository
import photography.ports.album.AlbumCompositionRepository.{Located, SpreadResult}
import photography.ports.photo.PhotoPlacementRepository
import photography.ports.spread.SpreadTemplateRepository.FindTemplateResult
import photography.ports.spread.{SpreadRepository, SpreadTemplateRepository}
import photography.syntax.EitherSyntax.*
import photography.usecases.spread.SpreadEditor.*

trait SpreadEditor[F[_]]:
  def changeTemplate(album: AlbumId, spread: SpreadId, template: SpreadTemplateId, confirmPlacements: Boolean): F[Result]
  def readPlacements(album: AlbumId, spread: SpreadId): F[Result]
  def editPlacements(album: AlbumId, spread: SpreadId, request: Edit): F[Result]
  def setBleed(album: AlbumId, spread: SpreadId, enabled: Boolean): F[Result]

object SpreadEditor:
  def make[F[_]: MonadCancelThrow: IdGenerator: Logger, Db[_]: MonadThrow](
      templates: SpreadTemplateRepository.TemplateFinder[F],
      composition: AlbumCompositionRepository.SpreadReader[Db],
      spreads: SpreadRepository.SpreadEditWriter[Db],
      placements: PhotoPlacementRepository.PlacementInspector[Db]
  )(using Transaction[Db, F]): SpreadEditor[F] =
    new LiveSpreadEditor(templates, composition, spreads, placements)

  final private class LiveSpreadEditor[F[_]: MonadCancelThrow: IdGenerator: Logger, Db[_]: MonadThrow](
      templates: SpreadTemplateRepository.TemplateFinder[F],
      composition: AlbumCompositionRepository.SpreadReader[Db],
      spreads: SpreadRepository.SpreadEditWriter[Db],
      placements: PhotoPlacementRepository.PlacementInspector[Db]
  )(using Transaction[Db, F]) extends SpreadEditor[F]:
    override def changeTemplate(
        album: AlbumId,
        spread: SpreadId,
        template: SpreadTemplateId,
        confirmPlacements: Boolean
    ): F[Result] =
      recoverAsFailed:
        templates.findTemplate(template).flatMap:
          case FindTemplateResult.Found(layout) =>
            buildReplacement(layout).flatMap: replace =>
              def prepareReplacement(target: Located) =
                val occupied = target.spread.placements.size
                for
                  fresh <- replace(target.spread).toRight(Result.Rejected(Rejection.ContextMismatch))
                  _     <- Either.cond(confirmPlacements || occupied === 0, right = (), Result.Occupied(occupied))
                yield fresh
              val mutation =
                for
                  target <- findSpread(album, spread)
                  fresh  <- prepareReplacement(target).toEitherT[Db]
                  _      <- spreads.replace(fresh).lift[Result]
                yield Result.Current(buildEditable(fresh))
              Transaction[Db, F].run(mutation.merge)
          case FindTemplateResult.NotFound  => Result.Rejected(Rejection.UnknownTemplate).pure[F]
          case _: FindTemplateResult.Failed => Result.Failed.pure[F]

    override def readPlacements(album: AlbumId, spread: SpreadId): F[Result] =
      recoverAsFailed(Transaction[Db, F].run(findSpread(album, spread).map(target => Result.Current(buildEditable(target.spread))).merge))

    override def editPlacements(album: AlbumId, spread: SpreadId, request: Edit): F[Result] =
      recoverAsFailed:
        preparePlacementEdit(request).flatMap: change =>
          def prepareEdit(target: Located) =
            checkPlacementPhoto(album, maybeChapter = findPlacementChapter(target), request)
              .map(_.flatMap(_ => change(target.spread)).leftMap(Result.Rejected(_)))
              .eitherT
          val mutation =
            for
              target  <- findSpread(album, spread)
              updated <- prepareEdit(target)
              _       <- spreads.replacePlacements(updated.id, placements = updated.placements).lift[Result]
            yield Result.Current(buildEditable(updated))
          Transaction[Db, F].run(mutation.merge)

    override def setBleed(album: AlbumId, spread: SpreadId, enabled: Boolean): F[Result] =
      val mutation =
        for
          target  <- findSpread(album, spread)
          changed <- changeBleed(target.spread, enabled).toEitherT[Db]
          _       <- spreads.replaceBleed(changed.id, edges = changed.photos.map(slot => slot.id -> slot.bleed).toMap).lift[Result]
        yield Result.Current(buildEditable(changed))
      recoverAsFailed(Transaction[Db, F].run(mutation.merge))

    private def findSpread(album: AlbumId, spread: SpreadId) =
      composition.findSpread(album, spread).map {
        case SpreadResult.Found(target)  => target.asRight[Result]
        case SpreadResult.AlbumNotFound  => Result.AlbumNotFound.asLeft[Located]
        case SpreadResult.SpreadNotFound => Result.SpreadNotFound.asLeft[Located]
      }.eitherT

    private def recoverAsFailed(body: F[Result]) =
      MonadCancelThrow[F].uncancelable: _ =>
        body.handleErrorWith(error => Logger[F].error(error)("Spread edit failed").as(Result.Failed))

    private def buildEditable(spread: Spread) = Editable(spread, bleedAvailable = isBleedAvailable(spread))

    private def changeBleed(spread: Spread, enabled: Boolean) =
      val update: SpreadSlot.Photo => SpreadSlot.Photo = slot => slot.copy(bleed = if enabled then findEligibleBleed(spread, slot.box) else Set.empty)
      val changed                                      = spread match
        case value: Spread.AlbumStart   => value.copy(photoSlots = value.photoSlots.map(update))
        case value: Spread.ChapterStart => value.copy(photoSlots = value.photoSlots.map(update))
        case value: Spread.PhotosOnly   => value.copy(photoSlots = value.photoSlots.map(update))
      Either.cond(!enabled || isBleedAvailable(spread), right = changed, Result.Rejected(Rejection.BleedUnavailable))

    private def isBleedAvailable(spread: Spread) = spread.photos.exists(_.box.eligibleBleed.nonEmpty)

    private def findEligibleBleed(spread: Spread, box: SlotBox) =
      val directions = box.eligibleBleed
      val threeWay   = spread.photos.exists(_.box.eligibleBleed.contains(SpreadEdge.Top))
      if threeWay && !directions.contains(SpreadEdge.Top) then Set.empty[SpreadEdge] else directions

    private type PlacementChange = Spread => Either[Rejection, Spread]

    private def preparePlacementEdit(request: Edit) = request match
      case Edit.Place(slot, photo) =>
        IdGenerator[F].generateId.map: id =>
          val change: PlacementChange = spread =>
            requirePlacementSlot(slots = spread.photos.map(_.id).toSet, slot).map: _ =>
              val fresh = SpreadPlacement(SpreadPlacementId(id), slot, photo, untouched, CaptionCorner.BottomRight)
              replacePlacements(spread, values = spread.placements.filterNot(_.slot.value === slot.value) :+ fresh)
          change
      case Edit.Remove(id) =>
        val change: PlacementChange = spread =>
          findPlacement(values = spread.placements, id).map { _ =>
            replacePlacements(spread, values = spread.placements.filterNot(_.id.value === id.value))
          }
        change.pure[F]
      case Edit.Adjust(id, transform) =>
        val change: PlacementChange = spread =>
          adjustPlacement(values = spread.placements, id, transform).map(values => replacePlacements(spread, values = values))
        change.pure[F]
      case Edit.SetCaptionCorner(id, corner) =>
        val change: PlacementChange = spread =>
          updatePlacement(values = spread.placements, id)(_.copy(captionCorner = corner)).map(values => replacePlacements(spread, values = values))
        change.pure[F]
      case Edit.Move(source, destination) =>
        val change: PlacementChange = spread =>
          movePlacement(slots = spread.photos.map(_.id).toSet, values = spread.placements, source, destination)
            .map(values => replacePlacements(spread, values = values))
        change.pure[F]

    private def checkPlacementPhoto(album: AlbumId, maybeChapter: Option[ChapterId], request: Edit) = request match
      case place: Edit.Place =>
        placements.inspect(album, maybeChapter = maybeChapter, place.photo).map:
          case PhotoPlacementRepository.InspectResult.Found(inCollection, placed) =>
            if !inCollection then Rejection.PhotoNotInCollection.asLeft[Unit]
            else if placed then Rejection.PhotoAlreadyUsed.asLeft[Unit]
            else ().asRight[Rejection]
          case PhotoPlacementRepository.InspectResult.NotFound => Rejection.PhotoNotInCollection.asLeft[Unit]
      case _ => ().asRight[Rejection].pure[Db]

    private def findPlacementChapter(target: Located) = target match
      case _: Located.AlbumOpening         => none[ChapterId]
      case opening: Located.ChapterOpening => opening.chapter.some
      case photo: Located.Photo            => photo.chapter.some

    private def adjustPlacement(values: Vector[SpreadPlacement], id: SpreadPlacementId, transform: PhotoTransform) =
      for
        _       <- findPlacement(values = values, id)
        _       <- Either.cond(transform.zoom >= 1.0 && transform.zoom <= 5.0, right = (), Rejection.InvalidTransform)
        updated <- updatePlacement(values = values, id)(_.copy(transform = transform))
      yield updated

    private def movePlacement(
        slots: Set[PhotoSpreadSlotId],
        values: Vector[SpreadPlacement],
        source: SpreadPlacementId,
        destination: PhotoSpreadSlotId
    ) =
      for
        placed <- findPlacement(values = values, source)
        _      <- requirePlacementSlot(slots = slots, destination)
      yield values.map: value =>
        if value.id.value === source.value then value.copy(slot = destination)
        else if value.slot.value === destination.value then value.copy(slot = placed.slot)
        else value

    private def requirePlacementSlot(slots: Set[PhotoSpreadSlotId], slot: PhotoSpreadSlotId) =
      Either.cond(slots.contains(slot), right = (), Rejection.SlotNotFound)

    private def findPlacement(values: Vector[SpreadPlacement], id: SpreadPlacementId) =
      values.find(_.id.value === id.value).toRight(Rejection.PlacementNotFound)

    private def updatePlacement(values: Vector[SpreadPlacement], id: SpreadPlacementId)(update: SpreadPlacement => SpreadPlacement) =
      findPlacement(values = values, id).as(values.map(value => if value.id.value === id.value then update(value) else value))

    private def replacePlacements(spread: Spread, values: Vector[SpreadPlacement]) = spread match
      case value: Spread.AlbumStart   => value.copy(placements = values)
      case value: Spread.ChapterStart => value.copy(placements = values)
      case value: Spread.PhotosOnly   => value.copy(placements = values)

    private def buildReplacement(layout: SpreadTemplate) = layout match
      case template: SpreadTemplate.AlbumStart   => allocateAlbumLayout(template)
      case template: SpreadTemplate.ChapterStart => allocateChapterLayout(template)
      case template: SpreadTemplate.PhotosOnly   => allocatePhotoLayout(template)

    private def allocateAlbumLayout(template: SpreadTemplate.AlbumStart) =
      (template.photoSlots.traverse(buildPhotoSlot), buildTextSlot(template.textSlot)).mapN: (photos, text) =>
        val replace: Spread => Option[Spread] =
          case opening: Spread.AlbumStart =>
            val retained = retainPlacements(previous = opening.photoSlots, placements = opening.placements, slots = photos)
            Spread.AlbumStart(opening.id, template.id, photoSlots = photos, text, placements = retained).some
          case _ => none[Spread]
        replace

    private def allocateChapterLayout(template: SpreadTemplate.ChapterStart) =
      (template.photoSlots.traverse(buildPhotoSlot), buildTextSlot(template.textSlot)).mapN: (photos, text) =>
        val replace: Spread => Option[Spread] =
          case opening: Spread.ChapterStart =>
            val retained = retainPlacements(previous = opening.photoSlots, placements = opening.placements, slots = photos)
            Spread.ChapterStart(opening.id, template.id, photoSlots = photos, text, placements = retained).some
          case _ => none[Spread]
        replace

    private def allocatePhotoLayout(template: SpreadTemplate.PhotosOnly) =
      template.photoSlots.traverse(buildPhotoSlot).map: photos =>
        val replace: Spread => Option[Spread] =
          case previous: Spread.PhotosOnly =>
            val retained =
              retainPlacements(previous = previous.photoSlots.toList.toVector, placements = previous.placements, slots = photos.toList.toVector)
            Spread.PhotosOnly(previous.id, template.id, photoSlots = photos, placements = retained).some
          case _ => none[Spread]
        replace

    private def retainPlacements(previous: Vector[SpreadSlot.Photo], placements: Vector[SpreadPlacement], slots: Vector[SpreadSlot.Photo]) =
      placements.flatMap: placement =>
        val position = previous.indexWhere(_.id.value === placement.slot.value)
        slots.lift(position).map(slot => placement.copy(slot = slot.id, transform = untouched)).toList

    private def buildPhotoSlot(box: SlotBox) =
      IdGenerator[F].generateId.map(id => SpreadSlot.Photo(PhotoSpreadSlotId(id), box, bleed = Set.empty[SpreadEdge]))

    private def buildTextSlot(box: SlotBox) =
      IdGenerator[F].generateId.map(id => SpreadSlot.Text(TextSpreadSlotId(id), box))

    private val untouched = PhotoTransform(Shift(x = 0.0, y = 0.0), mirrored = false, zoom = 1.0)

  final case class Editable(spread: Spread, bleedAvailable: Boolean)

  enum Edit:
    case Place(slot: PhotoSpreadSlotId, photo: PhotoId)
    case Remove(id: SpreadPlacementId)
    case Adjust(id: SpreadPlacementId, transform: PhotoTransform)
    case SetCaptionCorner(id: SpreadPlacementId, corner: CaptionCorner)
    case Move(source: SpreadPlacementId, destination: PhotoSpreadSlotId)

  enum Result derives CanEqual:
    case Current(spread: Editable)
    case Occupied(placements: Int)
    case Rejected(reason: Rejection)
    case AlbumNotFound, SpreadNotFound, Failed

  enum Rejection derives CanEqual:
    case PhotoNotInCollection, PhotoAlreadyUsed, SlotNotFound, PlacementNotFound, InvalidTransform, BleedUnavailable, ContextMismatch, UnknownTemplate
