package photography.usecases.photo

import cats.Id
import cats.data.Kleisli
import cats.effect.Deferred
import cats.effect.IO
import cats.effect.Outcome
import cats.effect.Ref
import cats.effect.std.Mutex
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.capabilities.Transaction
import photography.domain.album.*
import photography.usecases.photo.ChapterPhotoImporter.ExecutionOutcome
import photography.usecases.photo.ChapterPhotoImporter.Scheduling
import photography.usecases.photo.ChapterPhotoImporter.Status

import java.util.UUID

final class ChapterPhotoImporterComponentTest extends CatsEffectSuite:
  private type Db[A] = Kleisli[IO, Unit, A]
  private given Logger[IO] = Slf4jLogger.getLogger[IO]
  private given Transaction[Db, IO] with
    override def run[A](program: Db[A]): IO[A]     = program.run(())
    override def resolve[A](program: Db[A]): IO[A] = program.run(())
  private val album               = AlbumId(new UUID(0L, 99L))
  private val chapter             = ChapterId(new UUID(0L, 1L))
  private val source: PhotoSource = "/photos/a"
  private val finished            = PhotoManager.RefreshResult(unsupportedCount = 0, issues = Vector.empty[PhotoManager.Issue])

  test("should queue other chapters while one source is processing and continue after a failed reconciliation"):
    val refs                      = Refs()
    val secondChapter             = ChapterId(new UUID(0L, 2L))
    val suspendedChapter          = ChapterId(new UUID(0L, 3L))
    val secondSource: PhotoSource = "/photos/b"
    val firstResult               = PhotoManager.RefreshResult(unsupportedCount = 0, Vector(PhotoManager.Issue.Discovery))
    Mutex[IO].flatMap { mutex =>
      val entered      = Deferred.unsafe[IO, Unit]
      val release      = Deferred.unsafe[IO, Unit]
      val observe      = Deferred.unsafe[IO, Unit]
      val pending      = entered.complete(()).void >> release.get.as(firstResult)
      val importPhotos = buildImporter(refs, Map(chapter -> pending, secondChapter -> finished.pure[IO]))(using mutex).use { importer =>
        for
          first     <- importer.prepare(album, chapter, source)
          _         <- importer.launch(first)
          _         <- entered.get
          second    <- importer.prepare(album, secondChapter, secondSource)
          _         <- importer.launch(second)
          queued    <- importer.readOutcome(secondChapter)
          _         <- IO(assertEquals(queued.status, Status.Queued))
          suspended <- importer.prepare(album, suspendedChapter, secondSource)
          _         <- importer.launch(suspended)
          _         <- importer.suspend(suspendedChapter)
          _         <- observe.get
          firstDone <- importer.readOutcome(chapter)
          nextDone  <- importer.readOutcome(secondChapter)
          retained  <- importer.readOutcome(suspendedChapter)
        yield
          assertEquals(firstDone, ExecutionOutcome(Status.Finished(firstResult), Vector.empty))
          assertEquals(nextDone, ExecutionOutcome(Status.Finished(finished), Vector.empty))
          assertEquals(retained, ExecutionOutcome(Status.Uncertain, Vector.empty))
      }
      for
        control            <- TestControl.execute(importPhotos)
        _                  <- control.tick
        before             <- refs.refreshes.get
        _                  <- release.complete(())
        _                  <- control.tick
        _                  <- observe.complete(())
        _                  <- control.tick
        after              <- refs.refreshes.get
        maybeImportOutcome <- control.results
      yield
        assertEquals(before, Vector((chapter, source)))
        assertEquals(after, Vector((chapter, source), (secondChapter, secondSource)))
        assertEquals(maybeImportOutcome, Outcome.succeeded[Id, Throwable, Unit](()).some)
    }

  test("should coalesce active requests, ignore duplicate launches and allow a fresh pass after completion"):
    val refs = Refs()
    Mutex[IO].flatMap { mutex =>
      val entered = Deferred.unsafe[IO, Unit]
      val release = Deferred.unsafe[IO, Unit]
      val refresh = entered.complete(()).void >> release.get.as(finished)
      buildImporter(refs, Map(chapter -> refresh))(using mutex).use { importer =>
        for
          initial   <- importer.prepare(album, chapter, source)
          queued    <- importer.readOutcome(chapter)
          launched  <- importer.launch(initial)
          _         <- entered.get
          overlap   <- importer.prepare(album, chapter, source)
          duplicate <- importer.launch(overlap)
          running   <- importer.readOutcome(chapter)
          _         <- release.complete(())
          _         <- awaitFinished(importer, chapter)
          retry     <- importer.prepare(album, chapter, source)
          _         <- importer.launch(retry)
          _         <- awaitFinished(importer, chapter)
          refreshes <- refs.refreshes.get
        yield
          assertEquals(queued, ExecutionOutcome(Status.Queued, Vector.empty))
          assertEquals(launched, Scheduling.Queued)
          assertEquals(overlap, initial)
          assertEquals(duplicate, Scheduling.Coalesced)
          assertEquals(running, ExecutionOutcome(Status.Running, Vector.empty))
          assertEquals(retry.generation, initial.generation + 1)
          assertEquals(refreshes, Vector.fill(2)((chapter, source)))
      }
    }

  test("should fence superseded generations even when the source returns to its original folder"):
    val refs                     = Refs()
    val publishedSources         = Ref.unsafe[IO, Vector[PhotoSource]](Vector.empty)
    val replacement: PhotoSource = "/photos/replacement"
    Mutex[IO].flatMap {
      mutex =>
        val entered                               = Deferred.unsafe[IO, Unit]
        val release                               = Deferred.unsafe[IO, Unit]
        def refresh(guarded: Transaction[Db, IO]) =
          val write = guarded.run(Kleisli.liftF[IO, Unit, Unit](publishedSources.update(_ :+ source))).attempt >>
            guarded.resolve(Kleisli.liftF[IO, Unit, Unit](IO.unit)).as(finished)
          IO.uncancelable(_ => entered.complete(()).void >> release.get >> write)
        val importPhotos =
          buildImporter(refs, Map(chapter -> refresh))(using mutex).use {
            importer =>
              for
                old           <- importer.prepare(album, chapter, source)
                _             <- importer.launch(old)
                _             <- entered.get
                _             <- importer.prepare(album, chapter, replacement)
                fresh         <- importer.prepare(album, chapter, source)
                _             <- importer.launch(fresh)
                _             <- release.get
                _             <- awaitFinished(importer, chapter)
                saved         <- publishedSources.get
                notifications <- refs.invalidations.get
                refreshes     <- refs.refreshes.get
              yield
                assertEquals(fresh.generation, old.generation + 2)
                assertEquals(saved, Vector(source))
                assertEquals(notifications, Vector.fill(9)((album, chapter)))
                assertEquals(refreshes, Vector.fill(2)((chapter, source)))
          }
        for
          control            <- TestControl.execute(importPhotos)
          _                  <- control.tick
          _                  <- release.complete(())
          _                  <- control.tick
          maybeImportOutcome <- control.results
        yield assertEquals(maybeImportOutcome, Outcome.succeeded[Id, Throwable, Unit](()).some)
    }

  test("should suspend uncertain source work without allowing its queued request to launch"):
    Mutex[IO].flatMap { mutex =>
      val refs    = Refs()
      val refresh = finished.pure[IO]
      buildImporter(refs, Map(chapter -> refresh))(using mutex).use { importer =>
        for
          idle       <- importer.readOutcome(chapter)
          request    <- importer.prepare(album, chapter, source)
          _          <- importer.suspend(chapter)
          scheduling <- importer.launch(request)
          outcome    <- importer.readOutcome(chapter)
          refreshes  <- refs.refreshes.get
        yield
          assertEquals(idle, ExecutionOutcome(Status.Idle, Vector.empty))
          assertEquals(scheduling, Scheduling.Coalesced)
          assertEquals(outcome, ExecutionOutcome(Status.Uncertain, Vector.empty))
          assertEquals(refreshes, Vector.empty[(ChapterId, PhotoSource)])
      }
    }

  test("should expose launch failures and keep invalidation delivery failures from losing processing outcomes"):
    Vector("delivery", "launch").traverse_ { scenario =>
      Mutex[IO].flatMap { mutex =>
        val refs             = Refs()
        val error            = new IllegalStateException(scenario)
        val refresh          = finished.pure[IO]
        val notification     = error.raiseError[IO, Unit]
        val importerResource = buildImporter(refs, Map(chapter -> refresh), notification = notification)(using mutex)
        val acquireClosed    = importerResource.allocated.flatMap { case (importer, close) => close.as(importer) }
        importerResource.use { live =>
          for
            importer <- if scenario === "launch" then acquireClosed else live.pure[IO]
            request  <- importer.prepare(album, chapter, source)
            result   <- importer.launch(request)
            _        <- if scenario === "delivery" then awaitFinished(importer, chapter) else IO.unit
            outcome  <- importer.readOutcome(chapter)
          yield
            assertEquals(result, if scenario === "launch" then Scheduling.Failed else Scheduling.Queued)
            assertEquals(outcome.status, if scenario === "launch" then Status.LaunchFailed else Status.Finished(finished))
        }
      }
    }

  test("should hand retirements to recovery and retain recovery issues across subsequent reconciliation"):
    val intent: PhotoWriteIntent.Retirement = PhotoWriteIntent.Retirement(
      PhotoWriteIntentId(new UUID(0L, 3L)),
      chapter,
      PhotoId(new UUID(0L, 4L)),
      ThumbnailLocation(new UUID(0L, 5L))
    )
    val issue = PhotoWriteReconciler.Issue.Cleanup(intent.id, intent.location)
    Vector(PhotoWriteReconciler.ReconcileResult.Reconciled, PhotoWriteReconciler.ReconcileResult.Failed(Vector(issue))).traverse_ { reconcileResult =>
      Mutex[IO].flatMap { mutex =>
        val refs    = Refs()
        val refresh = finished.pure[IO]
        buildImporter(refs, Map(chapter -> refresh), reconcileResult)(using mutex).use { importer =>
          val awaitRetirementIssues = reconcileResult match
            case PhotoWriteReconciler.ReconcileResult.Reconciled => IO.unit
            case PhotoWriteReconciler.ReconcileResult.Failed(_)  =>
              (IO.cede >> importer.readOutcome(chapter)).iterateUntil(_.retirementIssues.nonEmpty).void
          for
            _       <- importer.retirePhotos(album, Vector(intent))
            _       <- (IO.cede >> refs.retirements.get).iterateUntil(_.nonEmpty)
            _       <- awaitRetirementIssues
            request <- importer.prepare(album, chapter, source)
            _       <- importer.launch(request)
            _       <- awaitFinished(importer, chapter)
            outcome <- importer.readOutcome(chapter)
            calls   <- refs.retirements.get
          yield
            val issues = reconcileResult match
              case PhotoWriteReconciler.ReconcileResult.Reconciled     => Vector.empty[PhotoWriteReconciler.Issue]
              case PhotoWriteReconciler.ReconcileResult.Failed(values) => values
            assertEquals(calls, Vector(intent))
            assertEquals(outcome, ExecutionOutcome(Status.Finished(finished), issues))
        }
      }
    }

  private def awaitFinished(
      importer: ChapterPhotoImporter[IO],
      chapter: ChapterId
  ) = (IO.cede >> importer.readOutcome(chapter)).iterateUntil {
    _.status match
      case _: Status.Finished => true
      case _                  => false
  }.void

  final private case class Refs():
    val refreshes     = Ref.unsafe[IO, Vector[(chapter: ChapterId, source: PhotoSource)]](Vector.empty)
    val retirements   = Ref.unsafe[IO, Vector[PhotoWriteIntent]](Vector.empty)
    val invalidations = Ref.unsafe[IO, Vector[(album: AlbumId, chapter: ChapterId)]](Vector.empty)

  private type Refresh = IO[PhotoManager.RefreshResult] | (Transaction[Db, IO] => IO[PhotoManager.RefreshResult])

  private def buildImporter(
      refs: Refs,
      refreshes: Map[ChapterId, Refresh],
      reconciliation: PhotoWriteReconciler.ReconcileResult = PhotoWriteReconciler.ReconcileResult.Reconciled,
      notification: IO[Unit] = IO.unit
  )(using Mutex[IO]) =
    def buildManager(transaction: Transaction[Db, IO]) = new PhotoManager[IO]:
      override def refresh(chapter: ChapterId, source: PhotoSource): IO[PhotoManager.RefreshResult] =
        val request = (chapter = chapter, source = source)
        val result  = refreshes.get(chapter) match
          case Some(reply: IO[PhotoManager.RefreshResult])                            => reply
          case Some(respond: (Transaction[Db, IO] => IO[PhotoManager.RefreshResult])) => respond(transaction)
          case None => new AssertionError("Unarranged reconciliation").raiseError[IO, PhotoManager.RefreshResult]
        refs.refreshes.update(_ :+ request) >> result
      override def read(photo: PhotoId): IO[PhotoManager.ReadResult] = fail("Scheduler only reconciles")
      override def saveCaption(chapter: ChapterId, photo: PhotoId, text: String): IO[PhotoManager.SaveCaptionResult] =
        fail("Scheduler only reconciles")
    val reconciler = new PhotoWriteReconciler[IO]:
      override def reconcileUnfinished: IO[PhotoWriteReconciler.ReconcileResult]                 = fail("Startup owns recovery")
      override def reconcile(intent: PhotoWriteIntent): IO[PhotoWriteReconciler.ReconcileResult] =
        refs.retirements.update(_ :+ intent).as(reconciliation)
    val publisher = new AlbumPhotoEventPublisher[IO]:
      override def subscribe(album: AlbumId): IO[AlbumPhotoEventPublisher.SubscribeResult[IO]] = fail("Scheduler only invalidates")
      override def publishInventoryChange(album: AlbumId, chapter: ChapterId): IO[Unit]        =
        val request = (album = album, chapter = chapter)
        refs.invalidations.update(_ :+ request) >> notification
    ChapterPhotoImporter.make(buildManager, reconciler, publisher)
