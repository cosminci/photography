package photography.usecases.photo

import photography.ports.photo.PhotoThumbnailGenerator

import cats.MonadThrow
import cats.effect.Async
import cats.syntax.all.*
import io.github.iltotore.iron.*
import io.github.iltotore.iron.autoRefine
import io.github.iltotore.iron.constraint.numeric.GreaterEqual
import org.typelevel.log4cats.Logger
import photography.capabilities.{IdGenerator, Transaction}
import photography.domain.album.*
import photography.ports.photo.{PhotoRepository, PhotoStorage, ThumbnailStorage}
import photography.usecases.photo.PhotoManager.*

trait PhotoManager[F[_]]:
  def read(photo: PhotoId): F[ReadResult]
  def saveCaption(chapter: ChapterId, photo: PhotoId, text: String): F[SaveCaptionResult]
  def refresh(chapter: ChapterId, source: PhotoSource): F[RefreshResult]

object PhotoManager:
  def make[F[_]: Async: IdGenerator: Logger, Db[_]: MonadThrow](
      originals: PhotoStorage[F],
      thumbnails: ThumbnailStorage[F],
      photos: PhotoRepository[Db],
      generator: PhotoThumbnailGenerator[F],
      reconciler: PhotoWriteReconciler[F]
  )(using Transaction[Db, F]): PhotoManager[F] = new LivePhotoManager(originals, thumbnails, photos, generator, reconciler)

  final private class LivePhotoManager[F[_]: Async: IdGenerator: Logger, Db[_]: MonadThrow](
      originals: PhotoStorage[F],
      thumbnails: ThumbnailStorage[F],
      photos: PhotoRepository[Db],
      generator: PhotoThumbnailGenerator[F],
      reconciler: PhotoWriteReconciler[F]
  )(using Transaction[Db, F]) extends PhotoManager[F]:
    override def read(photo: PhotoId): F[ReadResult] =
      Transaction[Db, F].resolve(photos.find(photo)).flatMap:
        case PhotoRepository.FindResult.Found(value)  => ReadResult.Found(value).pure[F]
        case PhotoRepository.FindResult.NotFound      => ReadResult.NotFound.pure[F]
        case PhotoRepository.FindResult.Failed(error) => Logger[F].error(error)("Photo read failed").as(ReadResult.Failed)
      .handleErrorWith(error => Logger[F].error(error)("Photo read failed").as(ReadResult.Failed))

    override def saveCaption(chapter: ChapterId, photo: PhotoId, text: String): F[SaveCaptionResult] =
      Async[F].uncancelable: _ =>
        Transaction[Db, F].run(photos.saveCaption(chapter, photo, text = text)).flatMap:
          case PhotoRepository.SaveCaptionResult.Saved         => SaveCaptionResult.Saved.pure[F]
          case PhotoRepository.SaveCaptionResult.PhotoNotFound => SaveCaptionResult.PhotoNotFound.pure[F]
          case PhotoRepository.SaveCaptionResult.Failed(cause) => Logger[F].error(cause)("Photo caption write failed").as(SaveCaptionResult.Failed)
          case PhotoRepository.SaveCaptionResult.Uncertain     => SaveCaptionResult.Uncertain.pure[F]
        .handleErrorWith(error => Logger[F].error(error)("Photo caption commit acknowledgement failed").as(SaveCaptionResult.Uncertain))

    override def refresh(chapter: ChapterId, source: PhotoSource): F[RefreshResult] =
      originals.discoverOriginals(source).flatMap:
        case PhotoStorage.DiscoveryResult.Failed(cause) =>
          Logger[F].error(cause)(s"Photo discovery failed for chapter ${chapter.value} at $source").as {
            RefreshResult(
              unsupportedCount = 0,
              issues = Vector(Issue.Discovery)
            )
          }
        case PhotoStorage.DiscoveryResult.Complete(discovered, unsupported) =>
          reconcile(chapter, discovered = discovered).map(issues => RefreshResult(unsupportedCount = unsupported, issues = issues))
      .handleErrorWith: error =>
        Logger[F].error(error)("Photo reconciliation failed").as(RefreshResult(unsupportedCount = 0, issues = Vector(Issue.Unexpected)))

    private def reconcile(chapter: ChapterId, discovered: Vector[OriginalPhotoLocation]) =
      Transaction[Db, F].run(photos.listChapter(chapter)).flatMap:
        case PhotoRepository.ListResult.Failed           => Vector(Issue.Persistence).pure[F]
        case PhotoRepository.ListResult.Listed(existing) =>
          val removed = existing.filterNot(photo => discovered.contains(photo.original))
          val updates = discovered.traverse: original =>
            val maybePrevious = existing.find(_.original === original)
            refreshPhoto(chapter, original, maybePrevious = maybePrevious)
          (updates, removed.traverse(retire)).mapN((updated, retired) => updated.flatten ++ retired.flatten)
      .handleErrorWith(error => Logger[F].error(error)("Photo reconciliation failed").as(Vector(Issue.Persistence)))

    private def refreshPhoto(chapter: ChapterId, original: OriginalPhotoLocation, maybePrevious: Option[Photo]) =
      val refresh = originals.readOriginal(original).flatMap:
        case PhotoStorage.ReadResult.Read(content, metadata) =>
          val unchanged = maybePrevious.exists: photo =>
            (photo.metadata.hash: String) === (metadata.hash: String) && photo.thumbnail.quality === generator.quality
          if unchanged then Vector.empty[Issue].pure[F]
          else generateThumbnail(chapter, original, content, metadata, maybePrevious = maybePrevious)
        case PhotoStorage.ReadResult.Undecodable   => Vector(Issue.Undecodable(original.filename)).pure[F]
        case PhotoStorage.ReadResult.Unstable      => Vector(Issue.Unstable(original.filename)).pure[F]
        case PhotoStorage.ReadResult.Failed(cause) =>
          Logger[F].error(cause)(s"Photo read failed for chapter ${chapter.value}: ${original.filename}").as(Vector(Issue.Read(original.filename)))
      refresh.handleErrorWith { error =>
        Logger[F].error(error)(s"Photo reconciliation failed for chapter ${chapter.value}: ${original.filename}").as(Vector(Issue.Unexpected))
      }

    private def generateThumbnail(
        chapter: ChapterId,
        original: OriginalPhotoLocation,
        content: PhotoContent,
        metadata: PhotoMetadata,
        maybePrevious: Option[Photo]
    ) =
      generator.generate(content).flatMap:
        case PhotoThumbnailGenerator.GenerationResult.Failed(cause) =>
          Logger[F].error(cause)(
            s"Photo generation failed for chapter ${chapter.value}: ${original.filename}"
          ).as(Vector(Issue.Generation(original.filename)))
        case PhotoThumbnailGenerator.GenerationResult.Generated(image) =>
          allocatePublication(chapter, maybePrevious = maybePrevious).flatMap: intent =>
            val photo = (thumbnail: Thumbnail) =>
              Photo(intent.photo, chapter, original, metadata, thumbnail, maybeCaption = maybePrevious.flatMap(_.maybeCaption))
            publish(intent, photo, image)

    private def allocatePublication(chapter: ChapterId, maybePrevious: Option[Photo]) =
      val identity = maybePrevious.fold(IdGenerator[F].generateId.map(PhotoId(_)))(_.id.pure[F])
      for
        id       <- identity
        location <- IdGenerator[F].generateId.map(ThumbnailLocation(_))
        writeId  <- IdGenerator[F].generateId.map(PhotoWriteIntentId(_))
      yield PhotoWriteIntent.Publication(
        writeId,
        chapter,
        id,
        location,
        maybePrevious = maybePrevious.map(_.thumbnail.location)
      ): PhotoWriteIntent.Publication

    private def publish(intent: PhotoWriteIntent.Publication, photo: Thumbnail => Photo, image: EncodedThumbnail) =
      Async[F].uncancelable: _ =>
        Transaction[Db, F].run(recordWrite(intent)) >>
          thumbnails.storeThumbnail(intent.location, image).handleError(ThumbnailStorage.StoreResult.Failed(_)).flatMap:
            case ThumbnailStorage.StoreResult.Failed(cause) =>
              Logger[F].error(cause)(s"Photo thumbnail storage failed for chapter ${intent.chapter.value}, photo ${intent.photo.value}") >>
                finishWrite(intent).map(Issue.Storage +: _)
            case ThumbnailStorage.StoreResult.Stored(thumbnail) =>
              Transaction[Db, F].run(photos.save(photo(thumbnail))).attempt.flatMap:
                case Right(PhotoRepository.WriteResult.Applied) => finishWrite(intent)
                case Right(PhotoRepository.WriteResult.Failed)  => finishWrite(intent).map(Issue.Persistence +: _)
                case Left(error)                                =>
                  Logger[F].error(error)("Photo persistence failed") >> finishWrite(intent).map(Issue.Persistence +: _)
      .handleErrorWith(error => Logger[F].error(error)("Photo reconciliation failed").as(Vector(Issue.Persistence)))

    private def retire(photo: Photo) =
      Async[F].uncancelable: _ =>
        IdGenerator[F].generateId.map(PhotoWriteIntentId(_)).flatMap: id =>
          val intent: PhotoWriteIntent.Retirement = PhotoWriteIntent.Retirement(id, photo.chapter, photo.id, photo.thumbnail.location)
          val remove                              = recordWrite(intent) >> photos.remove(photo.id).flatMap:
            case PhotoRepository.WriteResult.Applied => ().pure[Db]
            case PhotoRepository.WriteResult.Failed  => new IllegalStateException("Photo removal rejected").raiseError[Db, Unit]
          Transaction[Db, F].run(remove).attempt.flatMap:
            case Right(())   => finishWrite(intent)
            case Left(error) =>
              Logger[F].error(error)("Photo retirement failed") >>
                finishWrite(intent).map(Issue.Persistence +: _)
      .handleErrorWith(error => Logger[F].error(error)("Photo reconciliation failed").as(Vector(Issue.Persistence)))

    private def recordWrite(intent: PhotoWriteIntent) =
      photos.recordWrite(intent).flatMap:
        case PhotoRepository.RecordWriteResult.Recorded => ().pure[Db]
        case PhotoRepository.RecordWriteResult.Failed   => new IllegalStateException("Photo write evidence rejected").raiseError[Db, Unit]

    private def finishWrite(intent: PhotoWriteIntent) =
      reconciler.reconcile(intent).map:
        case PhotoWriteReconciler.ReconcileResult.Reconciled     => Vector.empty[Issue]
        case PhotoWriteReconciler.ReconcileResult.Failed(issues) => issues.map(Issue.Finalization(_))

  enum SaveCaptionResult:
    case Saved, PhotoNotFound, Failed, Uncertain

  enum ReadResult:
    case Found(photo: Photo)
    case NotFound, Failed

  final case class RefreshResult(unsupportedCount: Int :| GreaterEqual[0], issues: Vector[Issue])

  enum Issue:
    case Discovery, Persistence, Storage, Unexpected
    case Read(filename: PhotoFilename)
    case Generation(filename: PhotoFilename)
    case Undecodable(filename: PhotoFilename)
    case Unstable(filename: PhotoFilename)
    case Finalization(cause: PhotoWriteReconciler.Issue)
