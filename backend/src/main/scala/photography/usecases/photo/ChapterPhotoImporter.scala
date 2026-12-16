package photography.usecases.photo

import cats.Eq
import cats.effect.Async
import cats.effect.Fiber
import cats.effect.Ref
import cats.effect.Resource
import cats.effect.std.Mutex
import cats.effect.std.Semaphore
import cats.effect.std.Supervisor
import cats.syntax.all.*
import org.typelevel.log4cats.Logger
import photography.capabilities.Transaction
import photography.domain.album.*
import photography.usecases.photo.ChapterPhotoImporter.*

trait ChapterPhotoImporter[F[_]]:
  def prepare(album: AlbumId, chapter: ChapterId, source: PhotoSource): F[Request]
  def launch(request: Request): F[Scheduling]
  def retirePhotos(album: AlbumId, retirements: Vector[PhotoWriteIntent.Retirement]): F[Unit]
  def suspend(chapter: ChapterId): F[Unit]
  def readOutcome(chapter: ChapterId): F[ExecutionOutcome]

object ChapterPhotoImporter:
  def make[F[_]: Async: Logger: Mutex, Db[_]](
      buildManager: Transaction[Db, F] => PhotoManager[F],
      reconciler: PhotoWriteReconciler[F],
      eventPublisher: AlbumPhotoEventPublisher[F]
  )(using Transaction[Db, F]): Resource[F, ChapterPhotoImporter[F]] =
    for
      chapterFeedback <- Resource.eval(Ref.of[F, Map[ChapterId, Feedback[F]]](Map.empty))
      processing      <- Resource.eval(Semaphore[F](1L))
      supervisor      <- Supervisor[F](await = false)
    yield
      given Semaphore[F] = processing
      new LiveChapterPhotoImporter(buildManager, reconciler, chapterFeedback, eventPublisher, supervisor)

  final private class LiveChapterPhotoImporter[F[_]: Async: Logger: Mutex: Semaphore, Db[_]](
      buildManager: Transaction[Db, F] => PhotoManager[F],
      reconciler: PhotoWriteReconciler[F],
      chapterFeedback: Ref[F, Map[ChapterId, Feedback[F]]],
      eventPublisher: AlbumPhotoEventPublisher[F],
      supervisor: Supervisor[F]
  )(using transaction: Transaction[Db, F]) extends ChapterPhotoImporter[F]:
    override def prepare(album: AlbumId, chapter: ChapterId, source: PhotoSource): F[Request] =
      chapterFeedback.modify { current =>
        val feedback = current.getOrElse(chapter, Feedback(maybeEntry = None, retirementIssues = Vector.empty[PhotoWriteReconciler.Issue]))
        feedback.maybeEntry match
          case Some(entry) if (entry.request.source: String) === source && isActive(entry.status) => (current, (entry.request, false))
          case maybePrevious                                                                      =>
            val generation = maybePrevious.fold(BigInt(0))(_.request.generation + 1)
            val request    = Request(album, chapter, source, generation = generation)
            val previous   = maybePrevious.toList.flatMap(entry => entry.previous ++ entry.maybeWorker.toList).toVector
            val queued     = Entry(request, Status.Queued, maybeWorker = None, previous = previous)
            (current.updated(chapter, feedback.copy(maybeEntry = queued.some)), (request, true))
      }.flatMap { case (request, changed) => publishInventoryChange(album, chapter).whenA(changed).as(request) }

    override def launch(request: Request): F[Scheduling] =
      val scheduleWorker = summon[Mutex[F]].lock.surround:
        chapterFeedback.get.flatMap: current =>
          current.get(request.chapter).flatMap(_.maybeEntry) match
            case Some(entry) if entry.request === request && entry.maybeWorker.isEmpty && isActive(entry.status) =>
              supervisor.supervise(runImport(request)).flatMap: worker =>
                val registerWorker = chapterFeedback.update: current =>
                  current.updatedWith(request.chapter): maybeEntry =>
                    maybeEntry.map: feedback =>
                      val maybeEntry = feedback.maybeEntry.map(_.copy(maybeWorker = worker.some, previous = Vector.empty[Fiber[F, Throwable, Unit]]))
                      feedback.copy(maybeEntry = maybeEntry)
                registerWorker.as((Scheduling.Queued, entry.previous))
            case _ => (Scheduling.Coalesced, Vector.empty[Fiber[F, Throwable, Unit]]).pure[F]
      Async[F].uncancelable: _ =>
        scheduleWorker.flatMap { case (scheduling, previous) =>
          val cancelPrevious = previous.traverse_(worker => supervisor.supervise(worker.cancel).void)
          cancelPrevious.as(scheduling)
        }.handleErrorWith: error =>
          Logger[F].error(error)("Photo import launch failed") >> recordStatus(request, Status.LaunchFailed).as(Scheduling.Failed)

    override def retirePhotos(album: AlbumId, retirements: Vector[PhotoWriteIntent.Retirement]): F[Unit] =
      Async[F].uncancelable: _ =>
        retirements.traverse_(intent => supervisor.supervise(retirePhoto(album, intent)).void) >>
          retirements.map(_.chapter).distinct.traverse_(chapter => publishInventoryChange(album, chapter))

    override def suspend(chapter: ChapterId): F[Unit] =
      chapterFeedback.modify { current =>
        val maybeRequest = current.get(chapter).flatMap(_.maybeEntry).map(_.request)
        val suspended    =
          current.updatedWith(chapter)(_.map(feedback => feedback.copy(maybeEntry = feedback.maybeEntry.map(_.copy(status = Status.Uncertain)))))
        (suspended, maybeRequest)
      }.flatMap(_.traverse_(request => publishInventoryChange(request.album, chapter)))

    override def readOutcome(chapter: ChapterId): F[ExecutionOutcome] =
      chapterFeedback.get.map: current =>
        val feedback = current.getOrElse(chapter, Feedback(maybeEntry = None, retirementIssues = Vector.empty[PhotoWriteReconciler.Issue]))
        ExecutionOutcome(feedback.maybeEntry.fold[Status](Status.Idle)(_.status), feedback.retirementIssues)

    private def runImport(request: Request) =
      val guarded     = ImportTransaction.make(request)
      val manager     = buildManager(guarded)
      val markRunning = summon[Mutex[F]].lock.surround(recordStatus(request, Status.Running))
      summon[Semaphore[F]].permit.use: _ =>
        markRunning.flatMap: isCurrent =>
          manager.refresh(request.chapter, request.source).flatMap(result => recordImportCompletion(request, result)).void.whenA(isCurrent)

    private def recordImportCompletion(request: Request, result: PhotoManager.RefreshResult) =
      recordStatus(request, Status.Finished(result)).flatTap: changed =>
        Logger[F].warn(s"Photo import finished with issues for album ${request.album.value}, chapter ${request.chapter.value}: ${result.issues}")
          .whenA(changed && result.issues.nonEmpty)

    private object ImportTransaction:
      def make(request: Request): Transaction[Db, F] = new LiveImportTransaction(request)

      final private class LiveImportTransaction(request: Request) extends Transaction[Db, F]:
        override def run[A](program: Db[A]): F[A] =
          val execute = summon[Mutex[F]].lock.surround:
            chapterFeedback.get.flatMap: current =>
              val isCurrent = current.get(request.chapter).flatMap(_.maybeEntry).exists(entry => entry.request === request && isActive(entry.status))
              if isCurrent then transaction.run(program)
              else new IllegalStateException("Photo import source was superseded").raiseError[F, A]
          execute.flatTap(_ => publishInventoryChange(request.album, request.chapter))
        override def resolve[A](program: Db[A]): F[A] =
          transaction.resolve(program).flatTap(_ => publishInventoryChange(request.album, request.chapter))

    private def retirePhoto(album: AlbumId, intent: PhotoWriteIntent.Retirement) =
      reconciler.reconcile(intent).flatMap:
        case PhotoWriteReconciler.ReconcileResult.Reconciled       => ().pure[F]
        case PhotoWriteReconciler.ReconcileResult.Failed(failures) =>
          chapterFeedback.update { current =>
            val feedback = current.getOrElse(intent.chapter, Feedback(maybeEntry = None, retirementIssues = Vector.empty[PhotoWriteReconciler.Issue]))
            current.updated(intent.chapter, feedback.copy(retirementIssues = feedback.retirementIssues ++ failures))
          } >> publishInventoryChange(album, intent.chapter)

    private def recordStatus(request: Request, status: Status) =
      chapterFeedback.modify { current =>
        val maybeFeedbackAndEntry =
          for
            feedback <- current.get(request.chapter)
            entry    <- feedback.maybeEntry
            if entry.request === request && isActive(entry.status)
          yield (feedback, entry)
        maybeFeedbackAndEntry match
          case Some((feedback, entry)) =>
            (current.updated(request.chapter, feedback.copy(maybeEntry = entry.copy(status = status).some)), true)
          case _ => (current, false)
      }.flatMap(changed => publishInventoryChange(request.album, request.chapter).whenA(changed).as(changed))

    private def publishInventoryChange(album: AlbumId, chapter: ChapterId) =
      eventPublisher.publishInventoryChange(album, chapter).handleErrorWith(error => Logger[F].error(error)("Photo invalidation delivery failed"))

    private def isActive(status: Status) = status match
      case Status.Queued | Status.Running => true
      case _                              => false

  final case class Request(album: AlbumId, chapter: ChapterId, source: PhotoSource, generation: BigInt)
  object Request:
    given Eq[Request] = Eq.by(request => (request.album.value, request.chapter.value, request.source: String, request.generation))

  enum Scheduling:
    case Queued, Coalesced, NotRequested, Failed

  enum Status:
    case Idle, Queued, Running, LaunchFailed, Uncertain
    case Finished(result: PhotoManager.RefreshResult)

  final case class ExecutionOutcome(status: Status, retirementIssues: Vector[PhotoWriteReconciler.Issue])

  final private case class Feedback[F[_]](maybeEntry: Option[Entry[F]], retirementIssues: Vector[PhotoWriteReconciler.Issue])

  final private case class Entry[F[_]](
      request: Request,
      status: Status,
      maybeWorker: Option[Fiber[F, Throwable, Unit]],
      previous: Vector[Fiber[F, Throwable, Unit]]
  )
