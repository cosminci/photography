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
          importer.readOutcome(chapter).map(execution => Result.Found(buildSnapshot(inventory, execution)))
        case PhotoInventoryReader.ListResult.ChapterNotFound => Result.ChapterNotFound.pure[F]
        case PhotoInventoryReader.ListResult.Failed          => Result.Failed.pure[F]

    private def buildSnapshot(inventory: PhotoInventoryReader.Inventory, execution: ChapterPhotoImporter.ExecutionOutcome) =
      val maybeFinished = execution.status match
        case ChapterPhotoImporter.Status.Finished(result) => result.some
        case _                                            => none[PhotoManager.RefreshResult]
      val uncertainty = execution.status match
        case ChapterPhotoImporter.Status.Uncertain => Vector(Issue.Uncertain)
        case _                                     => Vector.empty[Issue]
      val imported = maybeFinished.fold(Vector.empty[Issue])(_.issues.map(Issue.Import(_)))
      Snapshot(
        inventory,
        findProcessingState(execution),
        issues = imported ++ execution.retirementIssues.map(Issue.Retirement(_)) ++ uncertainty,
        unsupportedCount = maybeFinished.fold(0)(_.unsupportedCount),
        skippedCount = maybeFinished.fold(0)(_.issues.count(isSkipped))
      )

    private def findProcessingState(execution: ChapterPhotoImporter.ExecutionOutcome) =
      if execution.retirementIssues.nonEmpty then ProcessingState.Failed
      else
        execution.status match
          case ChapterPhotoImporter.Status.Idle             => ProcessingState.Idle
          case ChapterPhotoImporter.Status.Queued           => ProcessingState.Queued
          case ChapterPhotoImporter.Status.Running          => ProcessingState.Running
          case ChapterPhotoImporter.Status.Uncertain        => ProcessingState.Failed
          case ChapterPhotoImporter.Status.Finished(result) =>
            if result.issues.exists(issue => !isSkipped(issue)) then ProcessingState.Failed else ProcessingState.Completed

    private def isSkipped(issue: PhotoManager.Issue) = issue match
      case _: PhotoManager.Issue.Undecodable | _: PhotoManager.Issue.Unstable => true
      case _                                                                  => false

  final case class Snapshot(
      inventory: PhotoInventoryReader.Inventory,
      processingState: ProcessingState,
      issues: Vector[Issue],
      unsupportedCount: Int,
      skippedCount: Int
  )

  enum Issue:
    case Import(issue: PhotoManager.Issue)
    case Retirement(issue: PhotoWriteReconciler.Issue)
    case Uncertain

  enum ProcessingState:
    case Idle, Queued, Running, Completed, Failed

  enum Result:
    case Found(snapshot: Snapshot)
    case ChapterNotFound, Failed
