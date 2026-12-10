package photography.usecases.photo

import cats.MonadThrow
import cats.syntax.all.*
import org.typelevel.log4cats.Logger
import photography.capabilities.Transaction
import photography.domain.album.*
import photography.ports.photo.{PhotoRepository, ThumbnailStorage}
import photography.usecases.photo.PhotoWriteReconciler.*

trait PhotoWriteReconciler[F[_]]:
  def reconcileUnfinished: F[ReconcileResult]
  def reconcile(intent: PhotoWriteIntent): F[ReconcileResult]

object PhotoWriteReconciler:
  def make[F[_]: MonadThrow: Logger, Db[_]](
      photos: PhotoRepository[Db],
      thumbnails: ThumbnailStorage[F]
  )(using Transaction[Db, F]): PhotoWriteReconciler[F] = new LivePhotoWriteReconciler(photos, thumbnails)

  final private class LivePhotoWriteReconciler[F[_]: MonadThrow: Logger, Db[_]](
      photos: PhotoRepository[Db],
      thumbnails: ThumbnailStorage[F]
  )(using Transaction[Db, F]) extends PhotoWriteReconciler[F]:
    override def reconcileUnfinished: F[ReconcileResult] =
      Transaction[Db, F].run(photos.listUnfinishedWrites).flatMap:
        case PhotoRepository.ListUnfinishedWritesResult.Failed          => ReconcileResult.Failed(issues = Vector(Issue.Listing)).pure[F]
        case PhotoRepository.ListUnfinishedWritesResult.Listed(intents) =>
          intents.traverse(reconcileWrite).map: results =>
            val issues = results.flatten
            if issues.isEmpty then ReconcileResult.Reconciled else ReconcileResult.Failed(issues = issues)
      .handleErrorWith(error => Logger[F].error(error)("Photo write listing failed").as(ReconcileResult.Failed(issues = Vector(Issue.Listing))))

    override def reconcile(intent: PhotoWriteIntent): F[ReconcileResult] =
      reconcileWrite(intent).map: issues =>
        if issues.isEmpty then ReconcileResult.Reconciled else ReconcileResult.Failed(issues = issues)

    private def reconcileWrite(intent: PhotoWriteIntent) =
      Transaction[Db, F].resolve(photos.listChapter(intent.chapter)).flatMap:
        case PhotoRepository.ListResult.Failed          => Vector(Issue.References(intent.id)).pure[F]
        case PhotoRepository.ListResult.Listed(current) =>
          val locations = intent match
            case publication: PhotoWriteIntent.Publication => publication.location +: publication.maybePrevious.toList.toVector
            case retirement: PhotoWriteIntent.Retirement   => Vector(retirement.location)
          val unused = locations.distinct.filterNot(location => current.exists(_.thumbnail.location.value === location.value))
          unused.traverse(location => cleanup(intent.id, location)).map(_.flatten).flatMap: issues =>
            if issues.nonEmpty then issues.pure[F] else complete(intent.id)
      .handleErrorWith(error => Logger[F].error(error)("Photo write reference read failed").as(Vector(Issue.References(intent.id))))

    private def cleanup(id: PhotoWriteIntentId, location: ThumbnailLocation) =
      thumbnails.removeThumbnail(location).handleError(ThumbnailStorage.RemoveResult.Failed(_)).flatMap:
        case ThumbnailStorage.RemoveResult.Removed       => Vector.empty[Issue].pure[F]
        case ThumbnailStorage.RemoveResult.Failed(cause) =>
          Logger[F].error(cause)(s"Photo write cleanup failed for ${id.value}, thumbnail ${location.value}").as(Vector(Issue.Cleanup(id, location)))

    private def complete(id: PhotoWriteIntentId) =
      Transaction[Db, F].resolve(photos.completeWrite(id)).flatMap:
        case PhotoRepository.CompleteWriteResult.Completed => Vector.empty[Issue].pure[F]
        case PhotoRepository.CompleteWriteResult.Failed    => Vector(Issue.Completion(id)).pure[F]
      .handleErrorWith(error => Logger[F].error(error)("Photo write completion failed").as(Vector(Issue.Completion(id))))

  enum ReconcileResult:
    case Reconciled
    case Failed(issues: Vector[Issue])

  enum Issue:
    case Listing
    case References(id: PhotoWriteIntentId)
    case Cleanup(id: PhotoWriteIntentId, location: ThumbnailLocation)
    case Completion(id: PhotoWriteIntentId)
