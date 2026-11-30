package photography.usecases.cover

import cats.{Functor, MonadThrow}
import cats.effect.kernel.MonadCancelThrow
import cats.syntax.all.*
import org.typelevel.log4cats.Logger
import photography.capabilities.{IdGenerator, Transaction}
import photography.capabilities.Transaction.{WritePlan, WriteResult}
import photography.domain.album.{AlbumId, ChapterId, PhotoId}
import photography.domain.layout.*
import photography.ports.cover.CoverRepository
import photography.ports.photo.PhotoPlacementRepository
import photography.usecases.cover.CoverManager.*

trait CoverManager[F[_]] extends CoverManager.CompositionRead[F]:
  def edit(album: AlbumId, request: Edit): F[Result]
  def setSpineOwner(album: AlbumId, owner: SpineOwner): F[SetSpineOwnerResult]

object CoverManager:
  trait CompositionRead[F[_]]:
    def read(album: AlbumId): F[ReadResult]

  def makeCompositionRead[Db[_]: Functor](covers: CoverRepository[Db]): CompositionRead[Db] =
    new SavedCoverComposition(covers)

  final private class SavedCoverComposition[Db[_]: Functor](covers: CoverRepository[Db]) extends CompositionRead[Db]:
    override def read(album: AlbumId): Db[ReadResult] =
      covers.read(album).map:
        case CoverRepository.ReadResult.Found(value) => ReadResult.Found(compose(value))
        case CoverRepository.ReadResult.NotFound     => ReadResult.CoverNotFound

    def compose(stored: CoverRepository.Stored): Composition =
      val ordered       = stored.specifications.sortBy(_.pageLimit: Int)
      val pageCount     = 2L * stored.interiorSpreads
      val specification = ordered.find(_.pageLimit >= pageCount).getOrElse(ordered.last)
      Composition(stored.cover, stored.placements, CoverDimensions.fromSpecification(stored.interiorSpreads, specification))

  def make[F[_]: MonadCancelThrow: IdGenerator: Logger, Db[_]: MonadThrow](
      covers: CoverRepository[Db],
      photos: PhotoPlacementRepository[Db]
  )(using Transaction.Checked[Db, F]): CoverManager[F] = new LiveCoverManager(covers, photos)

  final private class LiveCoverManager[F[_]: MonadCancelThrow: IdGenerator: Logger, Db[_]: MonadThrow](
      covers: CoverRepository[Db],
      photos: PhotoPlacementRepository[Db]
  )(using transaction: Transaction.Checked[Db, F]) extends CoverManager[F]:
    private val composition = new SavedCoverComposition(covers)

    override def read(album: AlbumId): F[ReadResult] =
      recoverAsFailed(ReadResult.Failed)(Transaction[Db, F].run(composition.read(album)))

    override def setSpineOwner(album: AlbumId, owner: SpineOwner): F[SetSpineOwnerResult] =
      val checkCover = covers.read(album).map[WritePlan[Db, SetSpineOwnerResult]]:
        case CoverRepository.ReadResult.NotFound      => WritePlan.Skip(SetSpineOwnerResult.CoverNotFound)
        case CoverRepository.ReadResult.Found(stored) =>
          val current = composition.compose(stored)
          val write   = covers.setSpineOwner(album, owner).map[SetSpineOwnerResult]:
            case CoverRepository.SetSpineOwnerResult.NotFound => SetSpineOwnerResult.CoverNotFound
            case CoverRepository.SetSpineOwnerResult.Updated  =>
              SetSpineOwnerResult.Saved(current.copy(cover = current.cover.copy(spineOwner = owner)))
          WritePlan.Proceed(write)
      recoverAsFailed(SetSpineOwnerResult.Failed):
        runCoverWrite(checkCover, failed = SetSpineOwnerResult.Failed, uncertain = SetSpineOwnerResult.Uncertain)

    override def edit(album: AlbumId, request: Edit): F[Result] =
      recoverAsFailed(Result.Failed):
        prepareEdit(request).flatMap: change =>
          val checkCover = covers.read(album).flatMap[WritePlan[Db, Result]]:
            case CoverRepository.ReadResult.NotFound      => WritePlan.Skip[Db, Result](Result.CoverNotFound).pure[Db]
            case CoverRepository.ReadResult.Found(stored) =>
              val current = composition.compose(stored)
              checkPhoto(album, request).map: photoCheckResult =>
                val slots = Set(current.cover.front.id, current.cover.back.id)
                photoCheckResult.flatMap(_ => change(slots, current.placements)) match
                  case Left(reason)  => WritePlan.Skip(Result.Rejected(reason))
                  case Right(values) =>
                    val write = covers.replace(album, placements = values).map[Result]:
                      case CoverRepository.ReplaceResult.Replaced => Result.Saved(current.copy(placements = values))
                      case CoverRepository.ReplaceResult.NotFound => Result.CoverNotFound
                    WritePlan.Proceed(write)
          runCoverWrite(checkCover, failed = Result.Failed, uncertain = Result.Uncertain)

    private def runCoverWrite[A](check: Db[WritePlan[Db, A]], failed: A, uncertain: A) =
      transaction.runCheckedWrite(check).flatMap:
        case WriteResult.Completed(outcome) => outcome.pure[F]
        case WriteResult.Failed(cause)      => Logger[F].error(cause)("Cover mutation failed before writing").as(failed)
        case WriteResult.Uncertain(cause)   => Logger[F].error(cause)("Cover write acknowledgement failed").as(uncertain)

    private type Change = (Set[CoverSlotId], Vector[CoverPlacement]) => Either[PlacementRejection, Vector[CoverPlacement]]

    private def prepareEdit(request: Edit) = request match
      case Edit.Place(slot, photo) =>
        IdGenerator[F].generateId.map: id =>
          val change: Change = (slots, values) =>
            requireSlot(slots = slots, slot).map { _ =>
              values.filterNot(_.slot.value === slot.value) :+ CoverPlacement(CoverPlacementId(id), slot, photo, PhotoTransform.identity)
            }
          change
      case Edit.Remove(id) =>
        val change: Change = (_, values) => findPlacement(values = values, id).map(_ => values.filterNot(_.id.value === id.value))
        change.pure[F]
      case Edit.Adjust(id, transform) =>
        val change: Change = (_, values) => adjust(values = values, id, transform)
        change.pure[F]
      case Edit.Move(source, destination) =>
        val change: Change = (slots, values) => move(slots = slots, values = values, source, destination)
        change.pure[F]

    private def checkPhoto(album: AlbumId, request: Edit) = request match
      case place: Edit.Place =>
        photos.inspect(album, maybeChapter = none[ChapterId], place.photo).map:
          case PhotoPlacementRepository.InspectResult.Found(inCollection, placed) =>
            if !inCollection then PlacementRejection.PhotoNotInCollection.asLeft[Unit]
            else if placed then PlacementRejection.PhotoAlreadyUsed.asLeft[Unit]
            else ().asRight[PlacementRejection]
          case PhotoPlacementRepository.InspectResult.NotFound => PlacementRejection.PhotoNotInCollection.asLeft[Unit]
      case _ => ().asRight[PlacementRejection].pure[Db]

    private def adjust(values: Vector[CoverPlacement], id: CoverPlacementId, transform: PhotoTransform) =
      for
        _ <- findPlacement(values = values, id)
        _ <- Either.cond(transform.isEditable, right = (), PlacementRejection.InvalidTransform)
      yield values.map(value => if value.id.value === id.value then value.copy(transform = transform) else value)

    private def move(slots: Set[CoverSlotId], values: Vector[CoverPlacement], source: CoverPlacementId, destination: CoverSlotId) =
      for
        placed <- findPlacement(values = values, source)
        _      <- requireSlot(slots = slots, destination)
      yield values.map: value =>
        if value.id.value === source.value then value.copy(slot = destination)
        else if value.slot.value === destination.value then value.copy(slot = placed.slot)
        else value

    private def requireSlot(slots: Set[CoverSlotId], slot: CoverSlotId) =
      Either.cond(slots.contains(slot), right = (), PlacementRejection.SlotNotFound)

    private def findPlacement(values: Vector[CoverPlacement], id: CoverPlacementId) =
      values.find(_.id.value === id.value).toRight(PlacementRejection.PlacementNotFound)

    private def recoverAsFailed[A](failed: A)(body: F[A]) =
      MonadCancelThrow[F].uncancelable: _ =>
        body.handleErrorWith(error => Logger[F].error(error)("Cover action failed").as(failed))

  enum Edit:
    case Place(slot: CoverSlotId, photo: PhotoId)
    case Remove(id: CoverPlacementId)
    case Adjust(id: CoverPlacementId, transform: PhotoTransform)
    case Move(source: CoverPlacementId, destination: CoverSlotId)

  enum ReadResult:
    case Found(composition: Composition)
    case CoverNotFound, Failed

  final case class Composition(cover: Cover, placements: Vector[CoverPlacement], dimensions: CoverDimensions)

  enum Result:
    case Saved(composition: Composition)
    case Rejected(reason: PlacementRejection)
    case CoverNotFound, Failed, Uncertain

  enum SetSpineOwnerResult:
    case Saved(composition: Composition)
    case CoverNotFound, Failed, Uncertain
