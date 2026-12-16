package photography.usecases.photo

import cats.effect.IO
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import photography.domain.album.*
import photography.usecases.photo.ChapterPhotoImporter.*

import java.util.UUID

final class ChapterPhotoInventoryReaderComponentTest extends CatsEffectSuite:
  private val chapter   = ChapterId(new UUID(0L, 1L))
  private val inventory = PhotoInventoryReader.Inventory(Vector.empty[Photo], Set.empty[PhotoId])
  private val execution = ExecutionOutcome(Status.Running, Vector.empty[PhotoWriteReconciler.Issue])

  test("should classify processing completion, skipped originals and unresolved retirement failures"):
    val skipped   = Vector(PhotoManager.Issue.Undecodable(filename = "bad.jpg"), PhotoManager.Issue.Unstable(filename = "changing.jpg"))
    val completed = Status.Finished(PhotoManager.RefreshResult(unsupportedCount = 3, issues = skipped))
    val failed    = Status.Finished(PhotoManager.RefreshResult(unsupportedCount = 3, issues = skipped :+ PhotoManager.Issue.Storage))
    val cases     = Vector(
      (status = Status.Idle, state = ChapterPhotoInventoryReader.ProcessingState.Idle, unsupported = 0, skipped = 0),
      (status = Status.Queued, state = ChapterPhotoInventoryReader.ProcessingState.Queued, unsupported = 0, skipped = 0),
      (status = Status.Running, state = ChapterPhotoInventoryReader.ProcessingState.Running, unsupported = 0, skipped = 0),
      (status = Status.LaunchFailed, state = ChapterPhotoInventoryReader.ProcessingState.Failed, unsupported = 0, skipped = 0),
      (status = Status.Uncertain, state = ChapterPhotoInventoryReader.ProcessingState.Failed, unsupported = 0, skipped = 0),
      (status = completed, state = ChapterPhotoInventoryReader.ProcessingState.Completed, unsupported = 3, skipped = 2),
      (status = failed, state = ChapterPhotoInventoryReader.ProcessingState.Failed, unsupported = 3, skipped = 2)
    )
    cases.traverse_ { case (status, state, unsupported, skippedCount) =>
      val outcome               = execution.copy(status = status)
      val unresolvedRetirements = outcome.copy(retirementIssues = Vector(PhotoWriteReconciler.Issue.Listing))
      val inventoryResult       = PhotoInventoryReader.ListResult.Listed(inventory)

      for
        result           <- buildReader(inventoryResult, outcome.pure[IO]).read(chapter)
        unresolvedResult <- buildReader(inventoryResult, unresolvedRetirements.pure[IO]).read(chapter)
      yield
        result match
          case ChapterPhotoInventoryReader.Result.Found(snapshot) =>
            assertEquals(snapshot.processingState, state)
            assertEquals(snapshot.unsupportedCount, unsupported)
            assertEquals(snapshot.skippedCount, skippedCount)
          case other => fail(s"Expected chapter inventory, got $other")
        unresolvedResult match
          case ChapterPhotoInventoryReader.Result.Found(snapshot) =>
            assertEquals(snapshot.processingState, ChapterPhotoInventoryReader.ProcessingState.Failed)
          case other => fail(s"Expected unresolved chapter inventory, got $other")
    }

  test("should join processing only after a successful inventory read"):
    val found             = ChapterPhotoInventoryReader.Result.Found(ChapterPhotoInventoryReader.Snapshot(inventory, execution))
    val unexpectedOutcome = new AssertionError("Read processing without an inventory").raiseError[IO, ExecutionOutcome]
    val chapterNotFound   = ChapterPhotoInventoryReader.Result.ChapterNotFound
    val cases             = Vector(
      (inventory = PhotoInventoryReader.ListResult.Listed(inventory), outcome = execution.pure[IO], expected = found),
      (inventory = PhotoInventoryReader.ListResult.ChapterNotFound, outcome = unexpectedOutcome, expected = chapterNotFound),
      (inventory = PhotoInventoryReader.ListResult.Failed, outcome = unexpectedOutcome, expected = ChapterPhotoInventoryReader.Result.Failed)
    )
    cases.traverse_ { case (inventoryResult, outcome, expected) =>
      buildReader(inventoryResult, outcome).read(chapter).map(result => assertEquals(result, expected))
    }

  private def buildReader(inventoryResult: PhotoInventoryReader.ListResult, outcome: IO[ExecutionOutcome]) =
    val reader = new PhotoInventoryReader[IO]:
      override def read(id: ChapterId): IO[PhotoInventoryReader.ListResult] =
        if id.value === chapter.value then inventoryResult.pure[IO]
        else new AssertionError(s"Unexpected inventory chapter $id").raiseError[IO, PhotoInventoryReader.ListResult]
    val importer = new ChapterPhotoImporter[IO]:
      override def readOutcome(id: ChapterId): IO[ExecutionOutcome] =
        if id.value === chapter.value then outcome
        else new AssertionError(s"Unexpected processing chapter $id").raiseError[IO, ExecutionOutcome]
      override def prepare(album: AlbumId, chapter: ChapterId, source: PhotoSource): IO[Request] =
        new AssertionError("Unexpected preparation").raiseError[IO, Request]
      override def launch(request: Request): IO[Scheduling] = new AssertionError("Unexpected scheduling").raiseError[IO, Scheduling]
      override def retirePhotos(album: AlbumId, retirements: Vector[PhotoWriteIntent.Retirement]): IO[Unit] =
        new AssertionError("Unexpected retirement").raiseError[IO, Unit]
      override def suspend(chapter: ChapterId): IO[Unit] = new AssertionError("Unexpected suspension").raiseError[IO, Unit]
    ChapterPhotoInventoryReader.make(reader, importer)
