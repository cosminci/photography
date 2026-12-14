package photography.usecases.photo

import cats.effect.{Deferred, IO, Ref}
import cats.effect.std.Queue
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import io.github.iltotore.iron.*
import io.github.iltotore.iron.constraint.all.{Blank, Not}
import munit.CatsEffectSuite
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.capabilities.Transaction
import photography.domain.album.*
import photography.ports.photo.{PhotoRepository, ThumbnailStorage}
import photography.usecases.photo.PhotoWriteReconciler.*
import java.util.UUID

final class PhotoWriteReconcilerComponentTest extends CatsEffectSuite:
  private given Logger[IO] = Slf4jLogger.getLogger[IO]
  private given Transaction[IO, IO] with
    override def run[A](program: IO[A]): IO[A]     = program
    override def resolve[A](program: IO[A]): IO[A] = program
  private val chapter                                   = ChapterId(new UUID(0L, 1L))
  private val photoId                                   = PhotoId(new UUID(0L, 2L))
  private val writeId                                   = PhotoWriteIntentId(new UUID(0L, 3L))
  private val fresh                                     = ThumbnailLocation(new UUID(0L, 4L))
  private val old                                       = ThumbnailLocation(new UUID(0L, 5L))
  private val publication: PhotoWriteIntent.Publication =
    PhotoWriteIntent.Publication(writeId, chapter, photoId, fresh, maybePrevious = old.some)
  private val retirement        = PhotoWriteIntent.Retirement(writeId, chapter, photoId, old)
  private val metadata          = PhotoMetadata(hash = "hash", maybeCapturedLocal = None, PhotoDimensions(width = 10, height = 10))
  private val thumbnailMetadata = ThumbnailMetadata.from(ThumbnailDimensions(width = 5, height = 5), ThumbnailQuality.Low, bytes = 1)
    .fold(message => fail(message), identity)
  private val thumbnail = Thumbnail(fresh, version = "v", thumbnailMetadata)
  private val photo     =
    Photo(photoId, chapter, OriginalPhotoLocation(source = "/photos", filename = "one.jpg"), metadata, thumbnail, maybeCaption = None)
  private val error = new RuntimeException("boundary failed")

  test("should resolve only known unused locations and preserve every current chapter reference"):
    val sharedOriginalThumbnail = (
      publication,
      Vector(photo, photo.copy(id = PhotoId(new UUID(0L, 6L)), thumbnail = thumbnail.copy(location = old))),
      Vector.empty[ThumbnailLocation]
    )
    Vector(
      (publication, Vector(photo), Vector(old)),
      (publication, Vector(photo.copy(thumbnail = thumbnail.copy(location = old))), Vector(fresh)),
      (publication, Vector.empty[Photo], Vector(fresh, old)),
      (publication.copy(maybePrevious = None), Vector.empty[Photo], Vector(fresh)),
      sharedOriginalThumbnail,
      (retirement, Vector.empty[Photo], Vector(old)),
      (retirement, Vector(photo.copy(thumbnail = thumbnail.copy(location = old))), Vector.empty[ThumbnailLocation])
    ).traverse_ { case (intent, photos, removed) =>
      val refs       = Refs()
      val pending    = PhotoRepository.ListUnfinishedWritesResult.Listed(intents = Vector(intent))
      val reconciler = buildReconciler(refs, pending = pending, listed = PhotoRepository.ListResult.Listed(photos = photos))
      val superseded = new Transaction[IO, IO]:
        override def run[A](program: IO[A]): IO[A]     = new AssertionError("Superseded import cannot start guarded writes").raiseError[IO, A]
        override def resolve[A](program: IO[A]): IO[A] = program
      val intentReconciler = buildReconciler(refs, listed = PhotoRepository.ListResult.Listed(photos = photos))(using superseded)

      for
        initialResult <- reconciler.reconcileUnfinished
        intentResult  <- intentReconciler.reconcile(intent)
        retryResult   <- buildReconciler(refs).reconcileUnfinished
        removals      <- refs.thumbnailRemovals.get
        completions   <- refs.journalCompletions.get
      yield
        assertEquals(initialResult, ReconcileResult.Reconciled)
        assertEquals(intentResult, ReconcileResult.Reconciled)
        assertEquals(retryResult, ReconcileResult.Reconciled)
        assertEquals(removals, removed ++ removed)
        assertEquals(completions, Vector(intent.id, intent.id))
    }

  test("should fail startup explicitly when evidence cannot be listed"):
    Vector[PhotoRepository.ListUnfinishedWritesResult | IO[PhotoRepository.ListUnfinishedWritesResult]](
      PhotoRepository.ListUnfinishedWritesResult.Failed,
      error.raiseError[IO, PhotoRepository.ListUnfinishedWritesResult]
    )
      .traverse_ { pending =>
        val refs = Refs()

        for
          result      <- buildReconciler(refs, pending = pending).reconcileUnfinished
          removals    <- refs.thumbnailRemovals.get
          completions <- refs.journalCompletions.get
        yield
          assertEquals(result, ReconcileResult.Failed(issues = Vector(Issue.Listing)))
          assertEquals(removals, Vector.empty[ThumbnailLocation])
          assertEquals(completions, Vector.empty)
      }

  test("should retain evidence and avoid deletion when current references cannot be read"):
    Vector[PhotoRepository.ListResult | IO[PhotoRepository.ListResult]](
      PhotoRepository.ListResult.Failed,
      error.raiseError[IO, PhotoRepository.ListResult]
    ).traverse_ { listed =>
      val refs = Refs()

      for
        result      <- buildReconciler(refs, listed = listed).reconcile(publication)
        removals    <- refs.thumbnailRemovals.get
        completions <- refs.journalCompletions.get
      yield
        assertEquals(result, ReconcileResult.Failed(issues = Vector(Issue.References(writeId))))
        assertEquals(removals, Vector.empty[ThumbnailLocation])
        assertEquals(completions, Vector.empty)
    }

  test("should report cleanup or completion failure and retry supplied unfinished evidence"):
    Vector(false, true).traverse_ { completionFails =>
      Vector(false, true).traverse_ { throwsError =>
        val refs    = Refs()
        val pending = PhotoRepository.ListUnfinishedWritesResult.Listed(intents = Vector(publication))
        val cleaning: ThumbnailStorage.RemoveResult | IO[ThumbnailStorage.RemoveResult] =
          if completionFails then ThumbnailStorage.RemoveResult.Removed
          else if throwsError then error.raiseError[IO, ThumbnailStorage.RemoveResult]
          else ThumbnailStorage.RemoveResult.Failed(error)
        val completing: PhotoRepository.CompleteWriteResult | IO[PhotoRepository.CompleteWriteResult] =
          if !completionFails then PhotoRepository.CompleteWriteResult.Completed
          else if throwsError then error.raiseError[IO, PhotoRepository.CompleteWriteResult]
          else PhotoRepository.CompleteWriteResult.Failed
        val issue = if completionFails then Issue.Completion(writeId) else Issue.Cleanup(writeId, old)

        for
          result      <- buildReconciler(refs, pending = pending, cleaning = cleaning, completing = completing).reconcileUnfinished
          attempted   <- refs.journalCompletions.get
          retryResult <- buildReconciler(refs, pending = pending).reconcileUnfinished
          completions <- refs.journalCompletions.get
        yield
          assertEquals(result, ReconcileResult.Failed(issues = Vector(issue)))
          assertEquals(attempted, if completionFails then Vector(writeId) else Vector.empty[PhotoWriteIntentId])
          assertEquals(retryResult, ReconcileResult.Reconciled)
          assertEquals(completions, attempted :+ writeId)
      }
    }

  test("should retain partially cleaned evidence while resolving other writes and safely retry known locations"):
    val otherId         = PhotoWriteIntentId(new UUID(0L, 7L))
    val otherLocation   = ThumbnailLocation(new UUID(0L, 8L))
    val otherWrite      = PhotoWriteIntent.Retirement(otherId, chapter, photoId, otherLocation)
    val refs            = Refs()
    val pending         = PhotoRepository.ListUnfinishedWritesResult.Listed(intents = Vector(publication, otherWrite))
    val remaining       = PhotoRepository.ListUnfinishedWritesResult.Listed(intents = Vector(publication))
    val removalOutcomes = List(
      ThumbnailStorage.RemoveResult.Failed(error),
      ThumbnailStorage.RemoveResult.Removed,
      ThumbnailStorage.RemoveResult.Removed
    )
    val empty = PhotoRepository.ListResult.Listed(photos = Vector.empty[Photo])

    Queue.unbounded[IO, ThumbnailStorage.RemoveResult].flatMap: responses =>
      val cleaning  = responses.tryTake.flatMap(_.liftTo[IO](new AssertionError("Unexpected cleanup")))
      val firstPass = buildReconciler(refs, pending = pending, listed = empty, cleaning = cleaning)
      val retry     = buildReconciler(refs, pending = remaining, listed = empty)

      for
        _           <- removalOutcomes.traverse_(responses.offer)
        result      <- firstPass.reconcileUnfinished
        attempted   <- refs.journalCompletions.get
        removals    <- refs.thumbnailRemovals.get
        retryResult <- retry.reconcileUnfinished
        completions <- refs.journalCompletions.get
      yield
        assertEquals(result, ReconcileResult.Failed(issues = Vector(Issue.Cleanup(writeId, fresh))))
        assertEquals(attempted, Vector(otherId))
        assertEquals(removals, Vector(fresh, old, otherLocation))
        assertEquals(retryResult, ReconcileResult.Reconciled)
        assertEquals(completions, Vector(otherId, writeId))

  test("should retain evidence when recovery is interrupted after deletion and complete it on retry"):
    (Deferred[IO, Unit], Deferred[IO, Unit]).tupled.flatMap { case (deleted, release) =>
      val refs       = Refs()
      val pending    = PhotoRepository.ListUnfinishedWritesResult.Listed(intents = Vector(publication))
      val cleaning   = deleted.complete(()).void >> release.get.as(ThumbnailStorage.RemoveResult.Removed)
      val reconciler = buildReconciler(refs, pending = pending, cleaning = cleaning)
      val program    =
        for
          worker      <- reconciler.reconcileUnfinished.start
          _           <- deleted.get
          _           <- worker.cancel
          outcome     <- worker.join
          attempted   <- refs.journalCompletions.get
          retryResult <- buildReconciler(refs, pending = pending).reconcileUnfinished
          completions <- refs.journalCompletions.get
        yield
          assert(outcome.isCanceled)
          assertEquals(attempted, Vector.empty)
          assertEquals(retryResult, ReconcileResult.Reconciled)
          assertEquals(completions, Vector(writeId))

      TestControl.executeEmbed(program)
    }

  final private case class Refs():
    val journalCompletions: Ref[IO, Vector[PhotoWriteIntentId]] = Ref.unsafe(Vector.empty)
    val thumbnailRemovals: Ref[IO, Vector[ThumbnailLocation]]   = Ref.unsafe(Vector.empty)

  private def buildReconciler(
      refs: Refs,
      listed: PhotoRepository.ListResult | IO[PhotoRepository.ListResult] = PhotoRepository.ListResult.Listed(photos = Vector(photo)),
      pending: PhotoRepository.ListUnfinishedWritesResult | IO[PhotoRepository.ListUnfinishedWritesResult] =
        PhotoRepository.ListUnfinishedWritesResult.Listed(intents = Vector.empty[PhotoWriteIntent]),
      cleaning: ThumbnailStorage.RemoveResult | IO[ThumbnailStorage.RemoveResult] = ThumbnailStorage.RemoveResult.Removed,
      completing: PhotoRepository.CompleteWriteResult | IO[PhotoRepository.CompleteWriteResult] = PhotoRepository.CompleteWriteResult.Completed
  )(using Transaction[IO, IO]) =
    val photos = new PhotoRepository[IO]:
      override def find(photo: PhotoId): IO[PhotoRepository.FindResult] =
        new AssertionError("Unexpected photo read").raiseError[IO, PhotoRepository.FindResult]
      override def saveCaption(chapter: ChapterId, id: PhotoId, text: String): IO[PhotoRepository.SaveCaptionResult] =
        new AssertionError("Unexpected caption mutation").raiseError[IO, PhotoRepository.SaveCaptionResult]
      override def listChapter(id: ChapterId): IO[PhotoRepository.ListResult] =
        if id.value === chapter.value then
          listed match
            case value: PhotoRepository.ListResult      => value.pure[IO]
            case effect: IO[PhotoRepository.ListResult] => effect
        else new AssertionError(s"Unexpected reconciliation chapter $id").raiseError[IO, PhotoRepository.ListResult]
      override def save(value: Photo): IO[PhotoRepository.WriteResult] =
        new AssertionError("Unexpected publication").raiseError[IO, PhotoRepository.WriteResult]
      override def remove(id: PhotoId): IO[PhotoRepository.WriteResult] =
        new AssertionError("Unexpected photo removal").raiseError[IO, PhotoRepository.WriteResult]
      override def recordWrite(intent: PhotoWriteIntent): IO[PhotoRepository.RecordWriteResult] =
        new AssertionError("Unexpected evidence creation").raiseError[IO, PhotoRepository.RecordWriteResult]
      override def completeWrite(id: PhotoWriteIntentId): IO[PhotoRepository.CompleteWriteResult] =
        refs.journalCompletions.update(_ :+ id) >> {
          completing match
            case value: PhotoRepository.CompleteWriteResult      => value.pure[IO]
            case effect: IO[PhotoRepository.CompleteWriteResult] => effect
        }
      override def listUnfinishedWrites: IO[PhotoRepository.ListUnfinishedWritesResult] =
        pending match
          case value: PhotoRepository.ListUnfinishedWritesResult      => value.pure[IO]
          case effect: IO[PhotoRepository.ListUnfinishedWritesResult] => effect
    val storage = new ThumbnailStorage[IO]:
      override def read(location: ThumbnailLocation, version: String :| Not[Blank]): IO[ThumbnailStorage.ReadResult] =
        new AssertionError("Unexpected read").raiseError[IO, ThumbnailStorage.ReadResult]
      override def store(location: ThumbnailLocation, image: EncodedThumbnail): IO[ThumbnailStorage.StoreResult] =
        new AssertionError("Unexpected thumbnail storage").raiseError[IO, ThumbnailStorage.StoreResult]
      override def remove(location: ThumbnailLocation): IO[ThumbnailStorage.RemoveResult] =
        refs.thumbnailRemovals.update(_ :+ location) >> {
          cleaning match
            case value: ThumbnailStorage.RemoveResult      => value.pure[IO]
            case effect: IO[ThumbnailStorage.RemoveResult] => effect
        }
    PhotoWriteReconciler.make(photos, storage)
