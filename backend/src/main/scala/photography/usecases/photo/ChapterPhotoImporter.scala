package photography.usecases.photo

import cats.Eq
import cats.effect.*
import cats.effect.std.{Mutex, Queue}
import cats.syntax.all.*
import fs2.Stream
import fs2.concurrent.SignallingRef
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
    val chaptersAndWork = (SignallingRef.of[F, Map[ChapterId, Feedback]](Map.empty), Queue.unbounded[F, Work]).tupled
    Resource.eval(chaptersAndWork).flatMap { case (chapters, work) =>
      val publish: (AlbumId, ChapterId) => F[Unit] = (album, chapter) =>
        eventPublisher.publishInventoryChange(album, chapter).handleErrorWith(error => Logger[F].error(error)("Photo invalidation delivery failed"))
      val buildFencedManager = (request: Request) => buildManager(new FencedTransaction(request, chapters, publish(request.album, request.chapter)))
      val importer           = new LiveChapterPhotoImporter(buildFencedManager, reconciler, publish, chapters, work)
      Async[F].background(importer.process).as(importer)
    }

  final private class LiveChapterPhotoImporter[F[_]: Async: Logger](
      buildFencedManager: Request => PhotoManager[F],
      reconciler: PhotoWriteReconciler[F],
      publish: (AlbumId, ChapterId) => F[Unit],
      chapters: SignallingRef[F, Map[ChapterId, Feedback]],
      work: Queue[F, Work]
  ) extends ChapterPhotoImporter[F]:
    override def prepare(album: AlbumId, chapter: ChapterId, source: PhotoSource): F[Request] =
      chapters.modify { current =>
        val feedback = current.getOrElse(chapter, emptyFeedback)
        feedback.maybeEntry match
          case Some(entry) if (entry.request.source: String) === source && entry.isActive => (current, (entry.request, false))
          case maybePrevious                                                              =>
            val generation = maybePrevious.fold(BigInt(0))(_.request.generation + 1)
            val request    = Request(album, chapter, source, generation = generation)
            val queued     = Entry(request, Status.Queued, launched = false)
            (current.updated(chapter, feedback.copy(maybeEntry = queued.some)), (request, true))
      }.flatMap { case (request, changed) => publish(album, chapter).whenA(changed).as(request) }

    override def launch(request: Request): F[Scheduling] =
      Async[F].uncancelable: _ =>
        claim(request).flatMap: claimed =>
          if claimed then work.offer(Work.Import(request)).as(Scheduling.Queued)
          else Scheduling.Coalesced.pure[F]

    override def retirePhotos(album: AlbumId, retirements: Vector[PhotoWriteIntent.Retirement]): F[Unit] =
      Async[F].uncancelable: _ =>
        retirements.traverse_(intent => work.offer(Work.Retire(album, intent))) >>
          retirements.map(_.chapter).distinct.traverse_(chapter => publish(album, chapter))

    override def suspend(chapter: ChapterId): F[Unit] =
      chapters.modify { current =>
        val maybeRequest = current.get(chapter).flatMap(_.maybeEntry).map(_.request)
        val suspended    =
          current.updatedWith(chapter)(_.map(feedback => feedback.copy(maybeEntry = feedback.maybeEntry.map(_.copy(status = Status.Uncertain)))))
        (suspended, maybeRequest)
      }.flatMap(_.traverse_(request => publish(request.album, chapter)))

    override def readOutcome(chapter: ChapterId): F[ExecutionOutcome] =
      chapters.get.map: current =>
        val feedback = current.getOrElse(chapter, emptyFeedback)
        ExecutionOutcome(feedback.maybeEntry.fold[Status](Status.Idle)(_.status), feedback.retirementIssues)

    def process: F[Unit] =
      Stream.eval((Queue.unbounded[F, Request], Queue.unbounded[F, Work.Retire]).tupled).flatMap { case (imports, retirements) =>
        val dispatched = Stream.fromQueueUnterminated(work).evalMap:
          case Work.Import(request)    => imports.offer(request)
          case retirement: Work.Retire => retirements.offer(retirement)
        dispatched
          .concurrently(Stream.fromQueueUnterminated(imports).evalMap(runImport))
          .concurrently(Stream.fromQueueUnterminated(retirements).parEvalMapUnorderedUnbounded(retirePhoto))
      }.compile.drain

    private def claim(request: Request) =
      chapters.modify: current =>
        current.get(request.chapter).flatMap(_.current(request)) match
          case Some(entry) if !entry.launched =>
            (current.updatedWith(request.chapter)(_.map(_.copy(maybeEntry = entry.copy(launched = true).some))), true)
          case _ => (current, false)

    private def runImport(request: Request) =
      val refresh = record(request, Status.Running).flatMap: isCurrent =>
        buildFencedManager(request).refresh(request.chapter, request.source).flatMap(result => recordImportCompletion(request, result)).void
          .whenA(isCurrent)
      val superseded = chapters.waitUntil(current => !current.get(request.chapter).flatMap(_.maybeEntry).exists(_.pursues(request)))
      Async[F].race(refresh, superseded).void.handleErrorWith: error =>
        Logger[F].error(error)("Photo import failed") >> record(request, Status.Uncertain).void

    private def recordImportCompletion(request: Request, result: PhotoManager.RefreshResult) =
      record(request, Status.Finished(result)).flatTap: changed =>
        Logger[F].warn(s"Photo import finished with issues for album ${request.album.value}, chapter ${request.chapter.value}: ${result.issues}")
          .whenA(changed && result.issues.nonEmpty)

    private def retirePhoto(retirement: Work.Retire) =
      val chapter = retirement.intent.chapter
      reconciler.reconcile(retirement.intent).flatMap:
        case PhotoWriteReconciler.ReconcileResult.Reconciled       => ().pure[F]
        case PhotoWriteReconciler.ReconcileResult.Failed(failures) =>
          chapters.update { current =>
            val feedback = current.getOrElse(chapter, emptyFeedback)
            current.updated(chapter, feedback.copy(retirementIssues = feedback.retirementIssues ++ failures))
          } >> publish(retirement.album, chapter)
      .handleErrorWith(error => Logger[F].error(error)("Photo retirement failed"))

    private def record(request: Request, status: Status) =
      chapters.modify { current =>
        current.get(request.chapter).flatMap(_.current(request)) match
          case Some(entry) => (current.updatedWith(request.chapter)(_.map(_.copy(maybeEntry = entry.copy(status = status).some))), true)
          case None        => (current, false)
      }.flatMap(changed => publish(request.album, request.chapter).whenA(changed).as(changed))

  final private class FencedTransaction[F[_]: MonadCancelThrow: Mutex, Db[_]](
      request: Request,
      chapters: Ref[F, Map[ChapterId, Feedback]],
      publish: F[Unit]
  )(using transaction: Transaction[Db, F]) extends Transaction[Db, F]:
    override def run[A](program: Db[A]): F[A] =
      val write = summon[Mutex[F]].lock.surround:
        chapters.get.flatMap: current =>
          if current.get(request.chapter).flatMap(_.current(request)).isDefined then transaction.run(program)
          else new IllegalStateException("Photo import source was superseded").raiseError[F, A]
      write.flatTap(_ => publish)

    override def resolve[A](program: Db[A]): F[A] = transaction.resolve(program).flatTap(_ => publish)

  final case class Request(album: AlbumId, chapter: ChapterId, source: PhotoSource, generation: BigInt)
  object Request:
    given Eq[Request] = Eq.by(request => (request.album.value, request.chapter.value, request.source: String, request.generation))

  enum Scheduling:
    case Queued, Coalesced, NotRequested, Failed

  enum Status:
    case Idle, Queued, Running, Uncertain
    case Finished(result: PhotoManager.RefreshResult)

  final case class ExecutionOutcome(status: Status, retirementIssues: Vector[PhotoWriteReconciler.Issue])

  private enum Work:
    case Import(request: Request)
    case Retire(album: AlbumId, intent: PhotoWriteIntent.Retirement)

  private val emptyFeedback = Feedback(maybeEntry = None, retirementIssues = Vector.empty[PhotoWriteReconciler.Issue])

  final private case class Feedback(maybeEntry: Option[Entry], retirementIssues: Vector[PhotoWriteReconciler.Issue]):
    def current(request: Request): Option[Entry] = maybeEntry.filter(entry => entry.request === request && entry.isActive)

  final private case class Entry(request: Request, status: Status, launched: Boolean):
    def isActive: Boolean = status match
      case Status.Queued | Status.Running => true
      case _                              => false

    def pursues(candidate: Request): Boolean =
      val abandoned = status match
        case Status.Uncertain => true
        case _                => false
      request === candidate && !abandoned
