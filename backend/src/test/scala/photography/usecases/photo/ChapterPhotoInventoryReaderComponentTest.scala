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
      val processing = execution.copy(status = status)
      val unresolved = processing.copy(retirementIssues = Vector(PhotoWriteReconciler.Issue.Listing))
      val response   = PhotoInventoryReader.ListResult.Listed(inventory)

      for
        result <- buildChapterPhotoInventoryReader(response, processing).read(chapter)
        failed <- buildChapterPhotoInventoryReader(response, unresolved).read(chapter)
      yield
        result match
          case ChapterPhotoInventoryReader.Result.Found(snapshot) =>
            assertEquals(snapshot.processingState, state)
            assertEquals(snapshot.unsupportedCount, unsupported)
            assertEquals(snapshot.skippedCount, skippedCount)
          case other => fail(s"Expected chapter inventory, got $other")
        failed match
          case ChapterPhotoInventoryReader.Result.Found(snapshot) =>
            assertEquals(snapshot.processingState, ChapterPhotoInventoryReader.ProcessingState.Failed)
          case other => fail(s"Expected unresolved chapter inventory, got $other")
    }

  test("should return the inventory with its processing outcome or preserve chapter absence or failure"):
    val found = ChapterPhotoInventoryReader.Result.Found(ChapterPhotoInventoryReader.Snapshot(inventory, execution))
    val cases = Vector(
      PhotoInventoryReader.ListResult.Listed(inventory) -> found,
      PhotoInventoryReader.ListResult.ChapterNotFound   -> ChapterPhotoInventoryReader.Result.ChapterNotFound,
      PhotoInventoryReader.ListResult.Failed            -> ChapterPhotoInventoryReader.Result.Failed
    )
    cases.traverse_ { case (read, expected) =>
      buildChapterPhotoInventoryReader(read, execution).read(chapter).map(result => assertEquals(result, expected))
    }

  private def buildChapterPhotoInventoryReader(listed: PhotoInventoryReader.ListResult, processing: ExecutionOutcome) =
    val inventory = new PhotoInventoryReader[IO]:
      override def read(id: ChapterId): IO[PhotoInventoryReader.ListResult] =
        listed.pure[IO]
    val importer = new ChapterPhotoImporter[IO]:
      override def readOutcome(id: ChapterId): IO[ExecutionOutcome] =
        processing.pure[IO]
      override def prepare(album: AlbumId, chapter: ChapterId, source: PhotoSource): IO[Request] =
        new AssertionError("Unexpected preparation").raiseError[IO, Request]
      override def launch(request: Request): IO[Scheduling] = new AssertionError("Unexpected scheduling").raiseError[IO, Scheduling]
      override def retirePhotos(album: AlbumId, retirements: Vector[PhotoWriteIntent.Retirement]): IO[Unit] =
        new AssertionError("Unexpected retirement").raiseError[IO, Unit]
      override def suspend(chapter: ChapterId): IO[Unit] = new AssertionError("Unexpected suspension").raiseError[IO, Unit]
    ChapterPhotoInventoryReader.make(inventory, importer)
