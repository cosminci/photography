package photography.usecases.spread

import cats.MonadThrow
import cats.data.{EitherT, NonEmptyList}
import cats.effect.kernel.MonadCancelThrow
import cats.syntax.all.*
import photography.syntax.EitherSyntax.*
import org.typelevel.log4cats.Logger
import photography.capabilities.{IdGenerator, Transaction}
import photography.capabilities.Transaction.{WritePlan, WriteResult}
import photography.domain.album.{AlbumId, ChapterId, PhotoId, InteriorSpreadCapacity}
import photography.domain.layout.*
import photography.ports.album.AlbumCompositionRepository
import photography.ports.spread.SpreadRepository
import photography.ports.photo.PhotoPlacementRepository
import photography.ports.album.AlbumCompositionRepository.Located
import photography.usecases.spread.SpreadManager.*
import photography.ports.spread.SpreadTemplateRepository
import photography.ports.spread.SpreadTemplateRepository.{DefaultRead, DefaultResult, FindTemplateResult}

trait SpreadManager[F[_]]:
  def replaceChapterOrder(
      album: AlbumId,
      chapter: ChapterId,
      expected: NonEmptyList[SpreadId],
      order: NonEmptyList[SpreadId]
  ): F[ReplacementResult]
  def add(album: AlbumId, chapter: ChapterId, after: SpreadId): F[AddResult]
  def changeTemplate(
      album: AlbumId,
      spread: SpreadId,
      template: SpreadTemplateId,
      removal: PlacementRemoval
  ): F[ChangeTemplateResult]
  def delete(album: AlbumId, spread: SpreadId, removal: PlacementRemoval): F[DeleteResult]
  def readPlacements(album: AlbumId, spread: SpreadId): F[PlacementReadResult]
  def editPlacements(album: AlbumId, spread: SpreadId, request: Edit): F[PlacementResult]
  def setBleed(album: AlbumId, spread: SpreadId, enabled: Boolean): F[SetBleedResult]

object SpreadManager:
  def make[F[_]: MonadCancelThrow: IdGenerator: Logger, Db[_]: MonadThrow](
      templates: SpreadTemplateRepository[F] & DefaultRead[F],
      composition: AlbumCompositionRepository[Db],
      spreads: SpreadRepository[Db],
      placements: PhotoPlacementRepository[Db]
  )(using Transaction.Checked[Db, F]): SpreadManager[F] =
    new LiveSpreadManager(templates, composition, spreads, placements)

  final private class LiveSpreadManager[F[_]: MonadCancelThrow: IdGenerator: Logger, Db[_]: MonadThrow](
      templates: SpreadTemplateRepository[F] & DefaultRead[F],
      composition: AlbumCompositionRepository[Db],
      spreads: SpreadRepository[Db],
      placements: PhotoPlacementRepository[Db]
  )(using transaction: Transaction.Checked[Db, F]) extends SpreadManager[F]:
    override def replaceChapterOrder(
        album: AlbumId,
        chapter: ChapterId,
        expected: NonEmptyList[SpreadId],
        order: NonEmptyList[SpreadId]
    ): F[ReplacementResult] =
      MonadCancelThrow[F].uncancelable: _ =>
        if !preservesChapterSpreads(expected, order) then ReplacementResult.Invalid.pure[F]
        else replaceCurrent(album, chapter, expected, order)

    override def add(album: AlbumId, chapter: ChapterId, after: SpreadId): F[AddResult] =
      recoverAsFailed[AddResult](AddResult.Failed):
        templates.readDefaultPhotosOnly.flatMap[AddResult]:
          case DefaultResult.Found(layout) =>
            buildPhotoSpread(layout).flatMap: fresh =>
              val check =
                for
                  _        <- composition.hasAlbum(album).map(Either.cond(_, right = (), AddResult.AlbumNotFound: AddResult)).eitherT
                  order    <- EitherT.fromOptionF(composition.findChapterOrder(album, chapter), AddResult.ChapterNotFound: AddResult)
                  target   <- EitherT.fromOptionF(findSpread(album, after), AddResult.SpreadNotFound: AddResult)
                  _        <- EitherT.cond[Db](!isAlbumOpening(target), (), AddResult.Rejected(Conflict.AddTarget): AddResult)
                  inserted <- EitherT.fromOption[Db](insertAfter(order = order, after, fresh.id), AddResult.SpreadNotFound: AddResult)
                  count    <- composition.countInteriorSpreads(album).map(_.asRight[AddResult]).eitherT
                  _        <- EitherT.cond[Db](!InteriorSpreadCapacity.isReached(count), (), AddResult.Rejected(Conflict.AtCapacity): AddResult)
                yield (spreads.insert(chapter, fresh) >> spreads.reorder(chapter, order = inserted)).as(AddResult.Added(fresh.id): AddResult)
              runSpreadWrite(check.value.map(planWrite), failed = AddResult.Failed, uncertain = AddResult.Uncertain)
          case DefaultResult.Failed => AddResult.Failed.pure[F]

    override def changeTemplate(
        album: AlbumId,
        spread: SpreadId,
        template: SpreadTemplateId,
        removal: PlacementRemoval
    ): F[ChangeTemplateResult] =
      recoverAsFailed[ChangeTemplateResult](ChangeTemplateResult.Failed):
        templates.findTemplate(template).flatMap[ChangeTemplateResult]:
          case FindTemplateResult.Found(layout) =>
            buildReplacement(layout).flatMap: replace =>
              val mismatch           = ChangeTemplateResult.Rejected(Conflict.ContextMismatch)
              def prepareReplacement =
                EitherT.fromOptionF(findSpread(album, spread), ChangeTemplateResult.SpreadNotFound: ChangeTemplateResult).subflatMap: target =>
                  replace(target.spread).toRight[ChangeTemplateResult](mismatch).flatMap: replacement =>
                    requireConfirmation(target.spread.placements.size, removal)(ChangeTemplateResult.Occupied(_)).as(replacement)
              val check =
                for
                  _ <- composition.hasAlbum(album).map(Either.cond(_, right = (), ChangeTemplateResult.AlbumNotFound: ChangeTemplateResult)).eitherT
                  fresh <- prepareReplacement
                yield spreads.replace(fresh).as(ChangeTemplateResult.Changed(spread, template): ChangeTemplateResult)
              runSpreadWrite(check.value.map(planWrite), failed = ChangeTemplateResult.Failed, uncertain = ChangeTemplateResult.Uncertain)
          case FindTemplateResult.NotFound  => (ChangeTemplateResult.Rejected(Conflict.UnknownTemplate): ChangeTemplateResult).pure[F]
          case _: FindTemplateResult.Failed => (ChangeTemplateResult.Failed: ChangeTemplateResult).pure[F]

    override def delete(
        album: AlbumId,
        spread: SpreadId,
        removal: PlacementRemoval
    ): F[DeleteResult] =
      def readDeletablePhoto =
        EitherT.fromOptionF(findSpread(album, spread), DeleteResult.SpreadNotFound: DeleteResult).subflatMap: target =>
          extractPhotoSpread(target).toRight[DeleteResult](DeleteResult.Rejected(Conflict.OpeningDelete)).flatMap: found =>
            requireConfirmation[DeleteResult](found.value.placements.size, removal)(DeleteResult.Occupied(_)).as(found)
      val check =
        for
          _     <- composition.hasAlbum(album).map(Either.cond(_, right = (), DeleteResult.AlbumNotFound: DeleteResult)).eitherT
          photo <- readDeletablePhoto
          order <- EitherT.fromOptionF(composition.findChapterOrder(album, photo.chapter), DeleteResult.SpreadNotFound: DeleteResult)
        yield
          val remove = spreads.remove(spread) >> spreads.reorder(photo.chapter, order = removeFromOrder(order = order, spread))
          remove.as(DeleteResult.Deleted: DeleteResult)
      recoverAsFailed[DeleteResult](DeleteResult.Failed):
        runSpreadWrite(check.value.map(planWrite), failed = DeleteResult.Failed, uncertain = DeleteResult.Uncertain)

    override def readPlacements(album: AlbumId, spread: SpreadId): F[PlacementReadResult] =
      val read = composition.hasAlbum(album).flatMap:
        case false => PlacementReadResult.AlbumNotFound.pure[Db]
        case true  =>
          findSpread(album, spread).map {
            _.fold[PlacementReadResult](PlacementReadResult.SpreadNotFound) { value =>
              PlacementReadResult.Found(describeSpread(value.spread))
            }
          }
      recoverAsFailed(PlacementReadResult.Failed)(Transaction[Db, F].run(read))

    override def editPlacements(album: AlbumId, spread: SpreadId, request: Edit): F[PlacementResult] =
      recoverAsFailed(PlacementResult.Failed):
        preparePlacementEdit(request).flatMap: change =>
          val check = composition.hasAlbum(album).flatMap[WritePlan[Db, PlacementResult]]:
            case false => WritePlan.Skip[Db, PlacementResult](PlacementResult.AlbumNotFound).pure[Db]
            case true  =>
              findSpread(album, spread).flatMap[WritePlan[Db, PlacementResult]]:
                case None         => WritePlan.Skip[Db, PlacementResult](PlacementResult.SpreadNotFound).pure[Db]
                case Some(target) =>
                  checkPlacementPhoto(album, maybeChapter = findPlacementChapter(target), request).map: placementCheckResult =>
                    placementCheckResult.flatMap(_ => change(target.spread)) match
                      case Left(reason)   => WritePlan.Skip(PlacementResult.Rejected(reason))
                      case Right(updated) =>
                        val save = spreads.replacePlacements(updated.id, placements = updated.placements)
                        WritePlan.Proceed(save.as(PlacementResult.Saved(describeSpread(updated))))
          runSpreadWrite(check, failed = PlacementResult.Failed, uncertain = PlacementResult.Uncertain)

    override def setBleed(album: AlbumId, spread: SpreadId, enabled: Boolean): F[SetBleedResult] =
      def prepareBleedChange =
        EitherT.fromOptionF(findSpread(album, spread), SetBleedResult.SpreadNotFound: SetBleedResult).subflatMap: target =>
          changeBleed(target.spread, enabled)
      val check =
        for
          _       <- composition.hasAlbum(album).map(Either.cond(_, right = (), SetBleedResult.AlbumNotFound: SetBleedResult)).eitherT
          changed <- prepareBleedChange
        yield spreads.replaceBleed(
          changed.id,
          edges = changed.photos.map(slot => slot.id -> slot.bleed).toMap
        ).as(SetBleedResult.Saved(describeSpread(changed)): SetBleedResult)
      recoverAsFailed(SetBleedResult.Failed):
        runSpreadWrite(check.value.map(planWrite), failed = SetBleedResult.Failed, uncertain = SetBleedResult.Uncertain)

    private def describeSpread(spread: Spread) =
      EditableSpread(spread, bleed = readBleedState(spread), bleedAvailable = spread.photos.exists(slot => findOuterBleed(slot.box).nonEmpty))

    private def readBleedState(spread: Spread) =
      if spread.photos.forall(_.bleed.isEmpty) then BleedState.Disabled
      else if spread.photos.forall(slot => slot.bleed === findEligibleBleed(spread, slot.box)) then BleedState.Enabled
      else BleedState.Mixed

    private def changeBleed(spread: Spread, enabled: Boolean) =
      if enabled && spread.photos.forall(slot => findOuterBleed(slot.box).isEmpty) then (SetBleedResult.Rejected: SetBleedResult).asLeft[Spread]
      else
        val update: SpreadSlot.Photo => SpreadSlot.Photo =
          slot => slot.copy(bleed = if enabled then findEligibleBleed(spread, slot.box) else Set.empty[SpreadEdge])
        val changed: Spread = spread match
          case value: Spread.AlbumStart   => value.copy(photoSlots = value.photoSlots.map(update))
          case value: Spread.ChapterStart => value.copy(photoSlots = value.photoSlots.map(update))
          case value: Spread.PhotosOnly   => value.copy(photoSlots = value.photoSlots.map(update))
        changed.asRight[SetBleedResult]

    private def findEligibleBleed(spread: Spread, box: SlotBox) =
      val directions = findOuterBleed(box)
      val threeWay   = spread.photos.exists(slot => findOuterBleed(slot.box).contains(SpreadEdge.Top))
      if threeWay && !directions.contains(SpreadEdge.Top) then Set.empty[SpreadEdge] else directions

    private def findOuterBleed(box: SlotBox) =
      val touched = box.touchedEdges
      val outward = touched.intersect(Set(SpreadEdge.Left, SpreadEdge.Right))
      val spans   = Set(SpreadEdge.Top, SpreadEdge.Bottom)
      if outward.nonEmpty && spans.subsetOf(touched) then outward ++ spans else outward

    private def planWrite[A](checkResult: Either[A, Db[A]]): WritePlan[Db, A] =
      checkResult.fold(WritePlan.Skip(_), WritePlan.Proceed(_))

    private def preservesChapterSpreads(expected: NonEmptyList[SpreadId], order: NonEmptyList[SpreadId]) =
      val expectedIds       = expected.toList.map(_.value)
      val proposedIds       = order.toList.map(_.value)
      val retainsOpening    = expected.head.value === order.head.value
      val retainsMembership = proposedIds.toSet === expectedIds.toSet && proposedIds.distinct.size === proposedIds.size
      retainsOpening && retainsMembership

    private def findSpread(album: AlbumId, spread: SpreadId) =
      composition.findSpread(album, spread).map:
        case AlbumCompositionRepository.SpreadResult.Found(value) => value.some
        case AlbumCompositionRepository.SpreadResult.NotFound     => none[Located]

    private def replaceCurrent(album: AlbumId, chapter: ChapterId, expected: NonEmptyList[SpreadId], order: NonEmptyList[SpreadId]) =
      val checkOrder = composition.findChapterOrder(album, chapter).map[Transaction.WritePlan[Db, ReplacementResult]]:
        case None                                                                          => Transaction.WritePlan.Skip(ReplacementResult.NotFound)
        case Some(current) if current.toList.map(_.value) =!= expected.toList.map(_.value) =>
          Transaction.WritePlan.Skip(ReplacementResult.Stale)
        case Some(_) => Transaction.WritePlan.Proceed(spreads.reorder(chapter, order).as(ReplacementResult.Saved))
      runSpreadWrite(checkOrder, failed = ReplacementResult.Failed, uncertain = ReplacementResult.Uncertain)

    private def runSpreadWrite[A](check: Db[WritePlan[Db, A]], failed: A, uncertain: A) =
      transaction.runCheckedWrite(check).flatMap:
        case WriteResult.Completed(outcome) => outcome.pure[F]
        case WriteResult.Failed(cause)      => Logger[F].error(cause)("Spread mutation failed before writing").as(failed)
        case WriteResult.Uncertain(cause)   => Logger[F].error(cause)("Spread write acknowledgement failed").as(uncertain)

    private def recoverAsFailed[A](failed: A)(body: F[A]) =
      MonadCancelThrow[F].uncancelable: _ =>
        body.handleErrorWith(error => Logger[F].error(error)("Spread action failed").as(failed))

    private type PlacementChange = Spread => Either[PlacementRejection, Spread]

    private def preparePlacementEdit(request: Edit) = request match
      case Edit.Place(slot, photo) =>
        IdGenerator[F].generateId.map: id =>
          val change: PlacementChange = spread =>
            requirePlacementSlot(slots = collectPlacementSlots(spread), slot).map: _ =>
              val fresh = SpreadPlacement(SpreadPlacementId(id), slot, photo, PhotoTransform.identity, CaptionCorner.BottomRight)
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
          findPlacement(values = spread.placements, id).map: _ =>
            val values = spread.placements.map(value => if value.id.value === id.value then value.copy(captionCorner = corner) else value)
            replacePlacements(spread, values = values)
        change.pure[F]
      case Edit.Move(source, destination) =>
        val change: PlacementChange = spread =>
          movePlacement(slots = collectPlacementSlots(spread), values = spread.placements, source, destination)
            .map(values => replacePlacements(spread, values = values))
        change.pure[F]

    private def checkPlacementPhoto(album: AlbumId, maybeChapter: Option[ChapterId], request: Edit) = request match
      case place: Edit.Place =>
        placements.inspect(album, maybeChapter = maybeChapter, place.photo).map:
          case PhotoPlacementRepository.InspectResult.Found(inCollection, placed) =>
            if !inCollection then PlacementRejection.PhotoNotInCollection.asLeft[Unit]
            else if placed then PlacementRejection.PhotoAlreadyUsed.asLeft[Unit]
            else ().asRight[PlacementRejection]
          case PhotoPlacementRepository.InspectResult.NotFound => PlacementRejection.PhotoNotInCollection.asLeft[Unit]
      case _ => ().asRight[PlacementRejection].pure[Db]

    private def findPlacementChapter(target: Located) = target match
      case _: Located.AlbumOpening         => none[ChapterId]
      case opening: Located.ChapterOpening => opening.chapter.some
      case photo: Located.Photo            => photo.chapter.some

    private def collectPlacementSlots(spread: Spread) = spread match
      case value: Spread.AlbumStart   => value.photoSlots.map(_.id).toSet
      case value: Spread.ChapterStart => value.photoSlots.map(_.id).toSet
      case value: Spread.PhotosOnly   => value.photoSlots.toList.map(_.id).toSet

    private def adjustPlacement(values: Vector[SpreadPlacement], id: SpreadPlacementId, transform: PhotoTransform) =
      for
        _ <- findPlacement(values = values, id)
        _ <- Either.cond(transform.isEditable, right = (), PlacementRejection.InvalidTransform)
      yield values.map(value => if value.id.value === id.value then value.copy(transform = transform) else value)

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
      Either.cond(slots.contains(slot), right = (), PlacementRejection.SlotNotFound)

    private def findPlacement(values: Vector[SpreadPlacement], id: SpreadPlacementId) =
      values.find(_.id.value === id.value).toRight(PlacementRejection.PlacementNotFound)

    private def replacePlacements(spread: Spread, values: Vector[SpreadPlacement]) = spread match
      case value: Spread.AlbumStart   => value.copy(placements = values)
      case value: Spread.ChapterStart => value.copy(placements = values)
      case value: Spread.PhotosOnly   => value.copy(placements = values)

    private def isAlbumOpening(target: Located) = target match
      case _: Located.AlbumOpening => true
      case _                       => false

    private def extractPhotoSpread(target: Located) = target match
      case photo: Located.Photo => photo.some
      case _                    => none[Located.Photo]

    private def insertAfter(order: NonEmptyList[SpreadId], after: SpreadId, fresh: SpreadId) =
      val index = order.toList.indexWhere(_.value === after.value)
      Option.when(index >= 0)(NonEmptyList(order.head, tail = order.tail.patch(index, List(fresh), 0)))

    private def removeFromOrder(order: NonEmptyList[SpreadId], spread: SpreadId) =
      NonEmptyList(order.head, tail = order.tail.filterNot(_.value === spread.value))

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
        slots.lift(position).map(slot => placement.copy(slot = slot.id, transform = PhotoTransform.identity)).toList

    private def requireConfirmation[A](count: Int, removal: PlacementRemoval)(occupied: Int => A) = removal match
      case PlacementRemoval.Confirmed   => ().asRight[A]
      case PlacementRemoval.Unconfirmed => Either.cond(count === 0, right = (), occupied(count))

    private def buildPhotoSpread(layout: SpreadTemplate.PhotosOnly) =
      (IdGenerator[F].generateId, layout.photoSlots.traverse(buildPhotoSlot)).mapN: (id, slots) =>
        Spread.PhotosOnly(SpreadId(id), layout.id, photoSlots = slots, placements = Vector.empty[SpreadPlacement])

    private def buildPhotoSlot(box: SlotBox) =
      IdGenerator[F].generateId.map(id => SpreadSlot.Photo(PhotoSpreadSlotId(id), box, bleed = Set.empty[SpreadEdge]))

    private def buildTextSlot(box: SlotBox) =
      IdGenerator[F].generateId.map(id => SpreadSlot.Text(TextSpreadSlotId(id), box))

  enum Edit:
    case Place(slot: PhotoSpreadSlotId, photo: PhotoId)
    case Remove(id: SpreadPlacementId)
    case Adjust(id: SpreadPlacementId, transform: PhotoTransform)
    case SetCaptionCorner(id: SpreadPlacementId, corner: CaptionCorner)
    case Move(source: SpreadPlacementId, destination: PhotoSpreadSlotId)

  enum ReplacementResult derives CanEqual:
    case Saved, Invalid, NotFound, Stale, Failed, Uncertain

  final case class EditableSpread(spread: Spread, bleed: BleedState, bleedAvailable: Boolean)

  enum BleedState derives CanEqual:
    case Disabled, Enabled, Mixed

  enum SetBleedResult:
    case Saved(spread: EditableSpread)
    case Rejected, AlbumNotFound, SpreadNotFound, Failed, Uncertain

  enum PlacementReadResult:
    case Found(spread: EditableSpread)
    case AlbumNotFound, SpreadNotFound, Failed

  enum PlacementResult:
    case Saved(spread: EditableSpread)
    case Rejected(reason: PlacementRejection)
    case AlbumNotFound, SpreadNotFound, Failed, Uncertain

  enum Conflict derives CanEqual:
    case AtCapacity, AddTarget, ContextMismatch, OpeningDelete, UnknownTemplate

  enum AddResult derives CanEqual:
    case Added(id: SpreadId)
    case Rejected(conflict: Conflict)
    case AlbumNotFound, ChapterNotFound, SpreadNotFound, Failed, Uncertain

  enum PlacementRemoval derives CanEqual:
    case Confirmed, Unconfirmed

  enum ChangeTemplateResult derives CanEqual:
    case Changed(id: SpreadId, template: SpreadTemplateId)
    case Occupied(placements: Int)
    case Rejected(conflict: Conflict)
    case AlbumNotFound, SpreadNotFound, Failed, Uncertain

  enum DeleteResult derives CanEqual:
    case Deleted
    case Occupied(placements: Int)
    case Rejected(conflict: Conflict)
    case AlbumNotFound, SpreadNotFound, Failed, Uncertain
