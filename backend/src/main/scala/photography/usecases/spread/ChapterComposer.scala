package photography.usecases.spread

import cats.MonadThrow
import cats.data.NonEmptyList
import cats.effect.kernel.MonadCancelThrow
import cats.syntax.all.*
import org.typelevel.log4cats.Logger
import photography.capabilities.{IdGenerator, Transaction}
import photography.domain.album.*
import photography.domain.layout.*
import photography.ports.album.AlbumCompositionRepository
import photography.ports.album.AlbumCompositionRepository.{Located, SpreadResult}
import photography.ports.spread.SpreadTemplateRepository.FindTemplateResult
import photography.ports.spread.{SpreadRepository, SpreadTemplateRepository}
import photography.syntax.EitherSyntax.*
import photography.syntax.EitherSyntax.Pure.*
import photography.usecases.spread.ChapterComposer.*

trait ChapterComposer[F[_]]:
  def replaceChapterOrder(
      album: AlbumId,
      chapter: ChapterId,
      expected: NonEmptyList[SpreadId],
      order: NonEmptyList[SpreadId]
  ): F[ReplacementResult]
  def add(album: AlbumId, chapter: ChapterId, after: SpreadId): F[AddResult]
  def delete(album: AlbumId, spread: SpreadId, confirmPlacements: Boolean): F[DeleteResult]

object ChapterComposer:
  def make[F[_]: MonadCancelThrow: IdGenerator: Logger, Db[_]: MonadThrow](
      templates: SpreadTemplateRepository.TemplateFinder[F],
      composition: AlbumCompositionRepository[Db],
      spreads: SpreadRepository.ChapterCompositionWriter[Db],
      defaultPhotoLayout: SpreadTemplateId
  )(using Transaction[Db, F]): ChapterComposer[F] =
    new LiveChapterComposer(templates, composition, spreads, defaultPhotoLayout)

  final private class LiveChapterComposer[F[_]: MonadCancelThrow: IdGenerator: Logger, Db[_]: MonadThrow](
      templates: SpreadTemplateRepository.TemplateFinder[F],
      composition: AlbumCompositionRepository[Db],
      spreads: SpreadRepository.ChapterCompositionWriter[Db],
      defaultPhotoLayout: SpreadTemplateId
  )(using Transaction[Db, F]) extends ChapterComposer[F]:
    override def replaceChapterOrder(
        album: AlbumId,
        chapter: ChapterId,
        expected: NonEmptyList[SpreadId],
        order: NonEmptyList[SpreadId]
    ): F[ReplacementResult] =
      MonadCancelThrow[F].uncancelable: _ =>
        if !isReplacement(expected, order) then ReplacementResult.Invalid.pure[F]
        else replaceCurrent(album, chapter, expected, order)

    override def add(album: AlbumId, chapter: ChapterId, after: SpreadId): F[AddResult] =
      recoverAsFailed[AddResult](AddResult.Failed):
        templates.findTemplate(defaultPhotoLayout).flatMap[AddResult]:
          case FindTemplateResult.Found(layout: SpreadTemplate.PhotosOnly) =>
            buildPhotoSpread(layout).flatMap: fresh =>
              val mutation =
                for
                  target   <- findSpread[AddResult](album, after)(albumNotFound = AddResult.AlbumNotFound, spreadNotFound = AddResult.SpreadNotFound)
                  order    <- requireChapterOrder(album, chapter, ifEmpty = AddResult.ChapterNotFound: AddResult)
                  _        <- (!isAlbumOpening(target)).ensure[Db, AddResult](ifFalse = AddResult.Rejected(Conflict.AddTarget))
                  inserted <- insertAfter(order = order, after, fresh.id).orFail[Db, AddResult](ifEmpty = AddResult.SpreadNotFound)
                  count    <- composition.countInteriorSpreads(album).lift[AddResult]
                  _        <- (!InteriorSpreadCapacity.isReached(count)).ensure[Db, AddResult](ifFalse = AddResult.Rejected(Conflict.AtCapacity))
                  _        <- (spreads.insert(chapter, fresh) >> spreads.reorder(chapter, order = inserted)).lift[AddResult]
                yield AddResult.Added(fresh.id): AddResult
              Transaction[Db, F].run(mutation.merge)
          case _ => AddResult.Failed.pure[F]

    override def delete(album: AlbumId, spread: SpreadId, confirmPlacements: Boolean): F[DeleteResult] =
      val lookup    = findSpread[DeleteResult](album, spread)(DeleteResult.AlbumNotFound, DeleteResult.SpreadNotFound)
      val deletable = lookup.subflatMap: target =>
        findPhoto(target).toRight[DeleteResult](DeleteResult.RejectedOpening).flatMap: found =>
          val occupied = found.spread.placements.size
          Either.cond(confirmPlacements || occupied === 0, right = found, DeleteResult.Occupied(occupied))
      val mutation =
        for
          photo <- deletable
          order <- requireChapterOrder(album, photo.chapter, ifEmpty = DeleteResult.SpreadNotFound: DeleteResult)
          _     <- (spreads.remove(spread) >> spreads.reorder(photo.chapter, order = removeFromOrder(order = order, spread))).lift[DeleteResult]
        yield DeleteResult.Deleted: DeleteResult
      recoverAsFailed[DeleteResult](DeleteResult.Failed):
        Transaction[Db, F].run(mutation.merge)

    private def isReplacement(expected: NonEmptyList[SpreadId], order: NonEmptyList[SpreadId]) =
      val observed          = expected.toList.map(_.value)
      val proposed          = order.toList.map(_.value)
      val retainsOpening    = expected.head.value === order.head.value
      val retainsMembership = proposed.toSet === observed.toSet && proposed.distinct.size === proposed.size
      retainsOpening && retainsMembership

    private def replaceCurrent(album: AlbumId, chapter: ChapterId, expected: NonEmptyList[SpreadId], order: NonEmptyList[SpreadId]) =
      Transaction[Db, F].resolve(composition.findChapterOrder(album, chapter)).attempt.flatMap:
        case Left(error) => Logger[F].error(error)("Chapter composition read failed").as(ReplacementResult.Failed)
        case Right(Nil)  => ReplacementResult.NotFound.pure[F]
        case Right(current) if current.map(_.value) =!= expected.toList.map(_.value) => ReplacementResult.Stale.pure[F]
        case Right(_)                                                                =>
          Transaction[Db, F].run(spreads.reorder(chapter, order)).as(ReplacementResult.Saved)
            .handleErrorWith(error => Logger[F].error(error)("Composition write acknowledgement failed").as(ReplacementResult.Uncertain))

    private def findSpread[E](album: AlbumId, spread: SpreadId)(albumNotFound: E, spreadNotFound: E) =
      composition.findSpread(album, spread).map {
        case SpreadResult.Found(target)  => target.asRight[E]
        case SpreadResult.AlbumNotFound  => albumNotFound.asLeft[Located]
        case SpreadResult.SpreadNotFound => spreadNotFound.asLeft[Located]
      }.eitherT

    private def requireChapterOrder[E](album: AlbumId, chapter: ChapterId, ifEmpty: E) =
      composition.findChapterOrder(album, chapter).map(NonEmptyList.fromList).orFail(ifEmpty = ifEmpty)

    private def recoverAsFailed[A](failed: A)(body: F[A]) =
      MonadCancelThrow[F].uncancelable: _ =>
        body.handleErrorWith(error => Logger[F].error(error)("Chapter composition failed").as(failed))

    private def isAlbumOpening(target: Located) = target match
      case _: Located.AlbumOpening => true
      case _                       => false

    private def findPhoto(target: Located) = target match
      case photo: Located.Photo => photo.some
      case _                    => none[Located.Photo]

    private def insertAfter(order: NonEmptyList[SpreadId], after: SpreadId, fresh: SpreadId) =
      val index = order.toList.indexWhere(_.value === after.value)
      Option.when(index >= 0)(NonEmptyList(order.head, tail = order.tail.patch(index, List(fresh), 0)))

    private def removeFromOrder(order: NonEmptyList[SpreadId], spread: SpreadId) =
      NonEmptyList(order.head, tail = order.tail.filterNot(_.value === spread.value))

    private def buildPhotoSpread(layout: SpreadTemplate.PhotosOnly) =
      val slots = layout.photoSlots.traverse: box =>
        IdGenerator[F].generateId.map(id => SpreadSlot.Photo(PhotoSpreadSlotId(id), box, bleed = Set.empty[SpreadEdge]))
      (IdGenerator[F].generateId, slots).mapN: (id, photos) =>
        Spread.PhotosOnly(SpreadId(id), layout.id, photoSlots = photos, placements = Vector.empty[SpreadPlacement])

  enum ReplacementResult derives CanEqual:
    case Saved, Invalid, NotFound, Stale, Failed, Uncertain

  enum Conflict derives CanEqual:
    case AtCapacity, AddTarget

  enum AddResult derives CanEqual:
    case Added(id: SpreadId)
    case Rejected(conflict: Conflict)
    case AlbumNotFound, ChapterNotFound, SpreadNotFound, Failed

  enum DeleteResult derives CanEqual:
    case Deleted
    case Occupied(placements: Int)
    case RejectedOpening, AlbumNotFound, SpreadNotFound, Failed
