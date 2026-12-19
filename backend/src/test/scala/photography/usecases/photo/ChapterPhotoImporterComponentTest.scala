package photography.usecases.photo

import cats.data.Kleisli
import cats.effect.*
import cats.effect.std.Mutex
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.capabilities.Transaction
import photography.domain.album.*
import photography.usecases.photo.ChapterPhotoImporter.*

import java.util.UUID

final class ChapterPhotoImporterComponentTest extends CatsEffectSuite:
  private type Db[A] = Kleisli[IO, Unit, A]
  private given Logger[IO] = Slf4jLogger.getLogger[IO]
  private given Transaction[Db, IO] with
    override def run[A](program: Db[A]): IO[A]     = program.run(())
    override def resolve[A](program: Db[A]): IO[A] = program.run(())
  private val album                    = AlbumId(new UUID(0L, 99L))
  private val chapter                  = ChapterId(new UUID(0L, 1L))
  private val source: PhotoSource      = "/photos/a"
  private val replacement: PhotoSource = "/photos/replacement"
  private val finished                 = PhotoManager.RefreshResult(unsupportedCount = 0, issues = Vector.empty[PhotoManager.Issue])

  test("should run one queued import at a time, record each finished pass and skip suspended requests"):
    val refs                      = Refs()
    val secondChapter             = ChapterId(new UUID(0L, 2L))
    val suspendedChapter          = ChapterId(new UUID(0L, 3L))
    val secondSource: PhotoSource = "/photos/b"
    val firstResult               = PhotoManager.RefreshResult(unsupportedCount = 0, Vector(PhotoManager.Issue.Discovery))
    val entered                   = Deferred.unsafe[IO, Unit]
    val release                   = Deferred.unsafe[IO, Unit]
    val pending                   = entered.complete(()).void >> release.get.as(firstResult)

    Mutex[IO].flatMap: mutex =>
      buildImporter(refs, Map(chapter -> pending, secondChapter -> finished.pure[IO]))(using mutex).use { importer =>
        for
          first     <- importer.prepare(album, chapter, source)
          launched  <- importer.launch(first)
          _         <- entered.get
          second    <- importer.prepare(album, secondChapter, secondSource)
          _         <- importer.launch(second)
          suspended <- importer.prepare(album, suspendedChapter, secondSource)
          _         <- importer.launch(suspended)
          _         <- importer.suspend(suspendedChapter)
          _         <- IO.cede.replicateA_(10)
          before    <- refs.refreshes.get
          queued    <- importer.readOutcome(secondChapter)
          _         <- release.complete(())
          _         <- awaitSettled(importer, secondChapter)
          firstDone <- importer.readOutcome(chapter)
          nextDone  <- importer.readOutcome(secondChapter)
          retained  <- importer.readOutcome(suspendedChapter)
          after     <- refs.refreshes.get
        yield
          assertEquals(launched, Scheduling.Queued)
          assertEquals(before, Vector((chapter = chapter, source = source)))
          assertEquals(queued, ExecutionOutcome(Status.Queued, Vector.empty))
          assertEquals(firstDone, ExecutionOutcome(Status.Finished(firstResult), Vector.empty))
          assertEquals(nextDone, ExecutionOutcome(Status.Finished(finished), Vector.empty))
          assertEquals(retained, ExecutionOutcome(Status.Uncertain, Vector.empty))
          assertEquals(after, Vector((chapter = chapter, source = source), (chapter = secondChapter, source = secondSource)))
      }

  test("should coalesce active requests and open a fresh generation after completion or a source change"):
    val refs    = Refs()
    val entered = Deferred.unsafe[IO, Unit]
    val release = Deferred.unsafe[IO, Unit]
    val refresh = entered.complete(()).void >> release.get.as(finished)

    Mutex[IO].flatMap: mutex =>
      buildImporter(refs, Map(chapter -> refresh))(using mutex).use { importer =>
        for
          idle      <- importer.readOutcome(chapter)
          initial   <- importer.prepare(album, chapter, source)
          queued    <- importer.readOutcome(chapter)
          _         <- importer.launch(initial)
          _         <- entered.get
          overlap   <- importer.prepare(album, chapter, source)
          duplicate <- importer.launch(overlap)
          running   <- importer.readOutcome(chapter)
          _         <- release.complete(())
          _         <- awaitSettled(importer, chapter)
          retry     <- importer.prepare(album, chapter, source)
          changed   <- importer.prepare(album, chapter, replacement)
          refreshes <- refs.refreshes.get
        yield
          assertEquals(idle, ExecutionOutcome(Status.Idle, Vector.empty))
          assertEquals(initial, Request(album, chapter, source, generation = BigInt(0)))
          assertEquals(queued, ExecutionOutcome(Status.Queued, Vector.empty))
          assertEquals((overlap, duplicate), (initial, Scheduling.Coalesced))
          assertEquals(running, ExecutionOutcome(Status.Running, Vector.empty))
          assertEquals(retry.generation, initial.generation + 1)
          assertEquals(changed, Request(album, chapter, replacement, generation = initial.generation + 2))
          assertEquals(refreshes, Vector((chapter = chapter, source = source)))
      }

  test("should fence superseded generations even when the source returns and publish after each saved write"):
    val refs                                  = Refs()
    val entered                               = Deferred.unsafe[IO, Unit]
    val release                               = Deferred.unsafe[IO, Unit]
    def refresh(guarded: Transaction[Db, IO]) =
      val write = guarded.run(Kleisli.liftF[IO, Unit, Unit](refs.writes.update(_ :+ source))).attempt >>
        guarded.resolve(Kleisli.liftF[IO, Unit, Unit](IO.unit)).as(finished)
      IO.uncancelable(_ => entered.complete(()).void >> release.get >> write)

    Mutex[IO].flatMap: mutex =>
      buildImporter(refs, Map(chapter -> refresh))(using mutex).use { importer =>
        for
          old           <- importer.prepare(album, chapter, source)
          _             <- importer.launch(old)
          _             <- entered.get
          _             <- importer.prepare(album, chapter, replacement)
          fresh         <- importer.prepare(album, chapter, source)
          _             <- importer.launch(fresh)
          _             <- release.complete(())
          _             <- awaitSettled(importer, chapter)
          saved         <- refs.writes.get
          notifications <- (IO.cede >> refs.invalidations.get).iterateUntil(_.sizeIs >= 9)
          refreshes     <- refs.refreshes.get
        yield
          assertEquals(fresh.generation, old.generation + 2)
          assertEquals(saved, Vector(source))
          assertEquals(notifications, Vector.fill(9)((album = album, chapter = chapter)))
          assertEquals(refreshes, Vector.fill(2)((chapter = chapter, source = source)))
      }

  Vector[(interruption: String, interrupt: ChapterPhotoImporter[IO] => IO[Unit], status: Status)](
    (interruption = "superseded", interrupt = _.prepare(album, chapter, replacement).void, status = Status.Queued),
    (interruption = "suspended", interrupt = _.suspend(chapter), status = Status.Uncertain)
  ).foreach { case (interruption, interrupt, status) =>
    test(s"should cancel a running import once its request is $interruption"):
      val refs      = Refs()
      val entered   = Deferred.unsafe[IO, Unit]
      val cancelled = Deferred.unsafe[IO, Unit]
      val refresh   = (entered.complete(()) >> IO.never[PhotoManager.RefreshResult]).onCancel(cancelled.complete(()).void)

      Mutex[IO].flatMap: mutex =>
        buildImporter(refs, Map(chapter -> refresh))(using mutex).use { importer =>
          for
            request <- importer.prepare(album, chapter, source)
            _       <- importer.launch(request)
            _       <- entered.get
            _       <- interrupt(importer)
            _       <- cancelled.get
            outcome <- importer.readOutcome(chapter)
          yield assertEquals(outcome, ExecutionOutcome(status, Vector.empty))
        }
  }

  test("should hold fenced writes until the shared lock is released"):
    val refs                                  = Refs()
    val writing                               = Deferred.unsafe[IO, Unit]
    def refresh(guarded: Transaction[Db, IO]) =
      writing.complete(()) >> guarded.run(Kleisli.liftF[IO, Unit, Unit](refs.writes.update(_ :+ source))).as(finished)

    Mutex[IO].flatMap: mutex =>
      buildImporter(refs, Map(chapter -> refresh))(using mutex).use { importer =>
        val launchWhileHeld =
          importer.prepare(album, chapter, source).flatMap(importer.launch) >> writing.get >> IO.cede.replicateA_(10) >> refs.writes.get
        for
          held    <- mutex.lock.surround(launchWhileHeld)
          _       <- awaitSettled(importer, chapter)
          written <- refs.writes.get
        yield
          assertEquals(held, Vector.empty[PhotoSource])
          assertEquals(written, Vector(source))
      }

  test("should suspend uncertain source work without allowing its queued request to launch"):
    val refs = Refs()

    Mutex[IO].flatMap: mutex =>
      buildImporter(refs, Map(chapter -> finished.pure[IO]))(using mutex).use { importer =>
        for
          request    <- importer.prepare(album, chapter, source)
          _          <- importer.suspend(chapter)
          scheduling <- importer.launch(request)
          outcome    <- importer.readOutcome(chapter)
          refreshes  <- refs.refreshes.get
        yield
          assertEquals(scheduling, Scheduling.Coalesced)
          assertEquals(outcome, ExecutionOutcome(Status.Uncertain, Vector.empty))
          assertEquals(refreshes, Vector.empty[(chapter: ChapterId, source: PhotoSource)])
      }

  test("should keep invalidation delivery failures from losing processing outcomes"):
    val refs                                  = Refs()
    val notification                          = new IllegalStateException("delivery").raiseError[IO, Unit]
    def refresh(guarded: Transaction[Db, IO]) = guarded.run(Kleisli.liftF[IO, Unit, Unit](IO.unit)).as(finished)

    Mutex[IO].flatMap: mutex =>
      buildImporter(refs, Map(chapter -> refresh), notification = notification)(using mutex).use { importer =>
        for
          request <- importer.prepare(album, chapter, source)
          result  <- importer.launch(request)
          _       <- awaitSettled(importer, chapter)
          outcome <- importer.readOutcome(chapter)
        yield
          assertEquals(result, Scheduling.Queued)
          assertEquals(outcome, ExecutionOutcome(Status.Finished(finished), Vector.empty))
      }

  test("should mark a failed import uncertain and run the same source again on retry"):
    val refs     = Refs()
    val failOnce = Ref.unsafe[IO, Boolean](true)
    val refresh  = failOnce.getAndSet(false).ifM(new IllegalStateException("refresh").raiseError[IO, PhotoManager.RefreshResult], finished.pure[IO])

    Mutex[IO].flatMap: mutex =>
      buildImporter(refs, Map(chapter -> refresh))(using mutex).use { importer =>
        for
          failed    <- importer.prepare(album, chapter, source)
          _         <- importer.launch(failed)
          uncertain <- awaitSettled(importer, chapter)
          retry     <- importer.prepare(album, chapter, source)
          _         <- importer.launch(retry)
          _         <- awaitSettled(importer, chapter)
          outcome   <- importer.readOutcome(chapter)
        yield
          assertEquals(uncertain, ExecutionOutcome(Status.Uncertain, Vector.empty))
          assertEquals(retry.generation, failed.generation + 1)
          assertEquals(outcome, ExecutionOutcome(Status.Finished(finished), Vector.empty))
      }

  private lazy val intent: PhotoWriteIntent.Retirement =
    PhotoWriteIntent.Retirement(PhotoWriteIntentId(new UUID(0L, 3L)), chapter, PhotoId(new UUID(0L, 4L)), ThumbnailLocation(new UUID(0L, 5L)))

  test("should reconcile retirements while an import is running and retain unresolved recovery issues"):
    val issue     = PhotoWriteReconciler.Issue.Cleanup(intent.id, intent.location)
    val failure   = new IllegalStateException("reconcile").raiseError[IO, PhotoWriteReconciler.ReconcileResult]
    val scenarios = Vector(
      (reconciliation = PhotoWriteReconciler.ReconcileResult.Reconciled.pure[IO], issues = Vector.empty[PhotoWriteReconciler.Issue]),
      (reconciliation = PhotoWriteReconciler.ReconcileResult.Failed(Vector(issue)).pure[IO], issues = Vector(issue)),
      (reconciliation = failure, issues = Vector.empty[PhotoWriteReconciler.Issue])
    )

    scenarios.traverse_ { case (reconciliation, issues) =>
      val refs      = Refs()
      val entered   = Deferred.unsafe[IO, Unit]
      val release   = Deferred.unsafe[IO, Unit]
      val pending   = entered.complete(()).void >> release.get.as(finished)
      val importing = Resource.eval(Mutex[IO]).flatMap: mutex =>
        buildImporter(refs, Map(chapter -> pending), reconciliation = reconciliation)(using mutex)

      importing.use { importer =>
        val reconciled = (IO.cede >> (refs.retirements.get, importer.readOutcome(chapter)).tupled).iterateUntil { case (calls, outcome) =>
          calls.nonEmpty && outcome.retirementIssues.length === issues.length
        }
        for
          request          <- importer.prepare(album, chapter, source)
          _                <- importer.launch(request)
          _                <- entered.get
          _                <- importer.retirePhotos(album, Vector(intent))
          (calls, running) <- reconciled
          _                <- release.complete(())
          _                <- awaitSettled(importer, chapter)
          outcome          <- importer.readOutcome(chapter)
        yield
          assertEquals(calls, Vector[PhotoWriteIntent](intent))
          assertEquals(running, ExecutionOutcome(Status.Running, issues))
          assertEquals(outcome, ExecutionOutcome(Status.Finished(finished), issues))
      }
    }

  test("should start imports in launch order while retirements still reconcile"):
    val refs                                      = Refs()
    val secondChapter                             = ChapterId(new UUID(0L, 2L))
    val secondSource: PhotoSource                 = "/photos/b"
    val secondIntent: PhotoWriteIntent.Retirement = intent.copy(id = PhotoWriteIntentId(new UUID(0L, 6L)))
    val reconciliation                            = IO.never[PhotoWriteReconciler.ReconcileResult]

    Mutex[IO].flatMap: mutex =>
      buildImporter(refs, Map(chapter -> finished.pure[IO], secondChapter -> finished.pure[IO]), reconciliation)(using mutex).use { importer =>
        for
          _           <- importer.retirePhotos(album, Vector(intent, secondIntent))
          first       <- importer.prepare(album, chapter, source)
          second      <- importer.prepare(album, secondChapter, secondSource)
          _           <- importer.launch(first) >> importer.launch(second)
          _           <- awaitSettled(importer, secondChapter)
          refreshes   <- refs.refreshes.get
          retirements <- (IO.cede >> refs.retirements.get).iterateUntil(_.sizeIs >= 2)
        yield
          assertEquals(refreshes, Vector((chapter = chapter, source = source), (chapter = secondChapter, source = secondSource)))
          assertEquals(retirements.toSet, Set[PhotoWriteIntent](intent, secondIntent))
      }

  private def awaitSettled(importer: ChapterPhotoImporter[IO], chapter: ChapterId) = (IO.cede >> importer.readOutcome(chapter)).iterateUntil {
    _.status match
      case _: Status.Finished | Status.Uncertain => true
      case _                                     => false
  }

  final private case class Refs():
    val refreshes     = Ref.unsafe[IO, Vector[(chapter: ChapterId, source: PhotoSource)]](Vector.empty)
    val retirements   = Ref.unsafe[IO, Vector[PhotoWriteIntent]](Vector.empty)
    val writes        = Ref.unsafe[IO, Vector[PhotoSource]](Vector.empty)
    val invalidations = Ref.unsafe[IO, Vector[(album: AlbumId, chapter: ChapterId)]](Vector.empty)

  private type Refresh = IO[PhotoManager.RefreshResult] | (Transaction[Db, IO] => IO[PhotoManager.RefreshResult])

  private def buildImporter(
      refs: Refs,
      refreshes: Map[ChapterId, Refresh],
      reconciliation: IO[PhotoWriteReconciler.ReconcileResult] = PhotoWriteReconciler.ReconcileResult.Reconciled.pure[IO],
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
      override def read(photo: PhotoId): IO[PhotoManager.ReadResult] = fail("Importer only reconciles")
      override def saveCaption(chapter: ChapterId, photo: PhotoId, text: String): IO[PhotoManager.SaveCaptionResult] =
        fail("Importer only reconciles")
    val reconciler = new PhotoWriteReconciler[IO]:
      override def reconcileUnfinished: IO[PhotoWriteReconciler.ReconcileResult]                 = fail("Startup owns recovery")
      override def reconcile(intent: PhotoWriteIntent): IO[PhotoWriteReconciler.ReconcileResult] =
        refs.retirements.update(_ :+ intent) >> reconciliation
    val publisher = new AlbumPhotoEventPublisher[IO]:
      override def subscribe(album: AlbumId): IO[AlbumPhotoEventPublisher.SubscribeResult[IO]] = fail("Importer only invalidates")
      override def publishInventoryChange(album: AlbumId, chapter: ChapterId): IO[Unit]        =
        val request = (album = album, chapter = chapter)
        refs.invalidations.update(_ :+ request) >> notification
    ChapterPhotoImporter.make(buildManager, reconciler, publisher)
