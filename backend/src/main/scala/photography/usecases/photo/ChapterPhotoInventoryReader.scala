package photography.usecases.photo

import cats.Monad
import cats.syntax.all.*
import photography.domain.album.ChapterId

trait ChapterPhotoInventoryReader[F[_]]:
  def read(chapter: ChapterId): F[ChapterPhotoInventoryReader.Result]

object ChapterPhotoInventoryReader:
  def make[F[_]: Monad](inventory: PhotoInventoryReader[F], importer: ChapterPhotoImporter[F]): ChapterPhotoInventoryReader[F] =
    new LiveChapterPhotoInventoryReader(inventory, importer)

  final private class LiveChapterPhotoInventoryReader[F[_]: Monad](inventory: PhotoInventoryReader[F], importer: ChapterPhotoImporter[F])
      extends ChapterPhotoInventoryReader[F]:
    override def read(chapter: ChapterId): F[Result] =
      inventory.read(chapter).flatMap:
        case PhotoInventoryReader.ListResult.Listed(inventory) =>
          importer.readOutcome(chapter).map(execution => Result.Found(Snapshot(inventory, execution)))
        case PhotoInventoryReader.ListResult.ChapterNotFound => Result.ChapterNotFound.pure[F]
        case PhotoInventoryReader.ListResult.Failed          => Result.Failed.pure[F]

  final case class Snapshot(inventory: PhotoInventoryReader.Inventory, execution: ChapterPhotoImporter.ExecutionOutcome):
    def processingState: ProcessingState =
      if execution.retirementIssues.nonEmpty then ProcessingState.Failed
      else
        execution.status match
          case ChapterPhotoImporter.Status.Idle             => ProcessingState.Idle
          case ChapterPhotoImporter.Status.Queued           => ProcessingState.Queued
          case ChapterPhotoImporter.Status.Running          => ProcessingState.Running
          case ChapterPhotoImporter.Status.Uncertain        => ProcessingState.Failed
          case ChapterPhotoImporter.Status.Finished(result) =>
            if result.issues.exists(issue => !isSkipped(issue)) then ProcessingState.Failed else ProcessingState.Completed

    def issues: Vector[Issue] =
      val outcome = execution.status match
        case ChapterPhotoImporter.Status.Finished(result) => result.issues.map(Issue.Import(_))
        case _                                            => Vector.empty[Issue]
      val uncertainty = execution.status match
        case ChapterPhotoImporter.Status.Uncertain => Vector(Issue.Uncertain)
        case _                                     => Vector.empty[Issue]
      outcome ++ execution.retirementIssues.map(Issue.Retirement(_)) ++ uncertainty

    def unsupportedCount: Int = execution.status match
      case ChapterPhotoImporter.Status.Finished(result) => result.unsupportedCount
      case _                                            => 0

    def skippedCount: Int = execution.status match
      case ChapterPhotoImporter.Status.Finished(result) => result.issues.count(isSkipped)
      case _                                            => 0

    private def isSkipped(issue: PhotoManager.Issue) = issue match
      case _: PhotoManager.Issue.Undecodable | _: PhotoManager.Issue.Unstable => true
      case _                                                                  => false

  enum Issue:
    case Import(issue: PhotoManager.Issue)
    case Retirement(issue: PhotoWriteReconciler.Issue)
    case Uncertain

  enum ProcessingState:
    case Idle, Queued, Running, Completed, Failed

  enum Result:
    case Found(snapshot: Snapshot)
    case ChapterNotFound, Failed
