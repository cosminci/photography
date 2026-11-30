package photography.usecases.chapter

import photography.usecases.photo.ChapterPhotoImport

import cats.data.{EitherT, NonEmptyList}
import cats.{Eq, MonadThrow}
import cats.effect.kernel.MonadCancelThrow
import cats.syntax.all.*
import photography.syntax.EitherSyntax.*
import photography.capabilities.{IdGenerator, MutationLock, Transaction}
import org.typelevel.log4cats.Logger
import photography.domain.album.*
import photography.ports.album.AlbumRepository
import photography.ports.album.AlbumRepository.{ChapterMetadata, PlanningSnapshot}
import photography.ports.chapter.ChapterRepository
import photography.ports.photo.PhotoRepository
import photography.usecases.chapter.ChapterMetadataManager.*
import photography.usecases.photo.ChapterPhotoImport.{Request, Scheduling}

trait ChapterMetadataManager[F[_]]:
  def saveDescription(album: AlbumId, chapter: ChapterId, text: String): F[SaveDescriptionResult]
  def create(album: AlbumId, label: ChapterLabel, countries: NonEmptyList[CountryId], period: Period, sourceFolder: PhotoSource): F[CreateResult]
  def update(
      album: AlbumId,
      chapter: ChapterId,
      label: ChapterLabel,
      countries: NonEmptyList[CountryId],
      period: Period,
      sourceFolder: PhotoSource
  ): F[UpdateResult]
  def refresh(chapter: ChapterId): F[RefreshResult]

object ChapterMetadataManager:
  def make[F[_]: MonadCancelThrow: IdGenerator: Logger, Db[_]: MonadThrow](
      albums: AlbumRepository[F],
      chapters: ChapterRepository.Metadata[Db],
      planning: ChapterPlanning[F],
      photos: ChapterPhotoImport[F],
      photoRepository: PhotoRepository[Db],
      mutationLock: MutationLock[F]
  )(using Transaction[Db, F]): ChapterMetadataManager[F] =
    new LiveChapterMetadataManager(albums, chapters, planning, photos, photoRepository, mutationLock)

  final private class LiveChapterMetadataManager[F[_]: MonadCancelThrow: IdGenerator: Logger, Db[_]: MonadThrow](
      albums: AlbumRepository[F],
      chapters: ChapterRepository.Metadata[Db],
      planning: ChapterPlanning[F],
      photos: ChapterPhotoImport[F],
      photoRepository: PhotoRepository[Db],
      mutationLock: MutationLock[F]
  )(using Transaction[Db, F]) extends ChapterMetadataManager[F]:
    override def saveDescription(album: AlbumId, chapter: ChapterId, text: String): F[SaveDescriptionResult] =
      MonadCancelThrow[F].uncancelable: _ =>
        Transaction[Db, F].run(chapters.saveDescription(album, chapter, text = text)).flatMap:
          case ChapterRepository.SaveDescriptionResult.Saved           => SaveDescriptionResult.Saved.pure[F]
          case ChapterRepository.SaveDescriptionResult.AlbumNotFound   => SaveDescriptionResult.AlbumNotFound.pure[F]
          case ChapterRepository.SaveDescriptionResult.ChapterNotFound => SaveDescriptionResult.ChapterNotFound.pure[F]
          case ChapterRepository.SaveDescriptionResult.Failed          => SaveDescriptionResult.Failed.pure[F]
          case ChapterRepository.SaveDescriptionResult.Uncertain       => SaveDescriptionResult.Uncertain.pure[F]
        .handleErrorWith(error => Logger[F].error(error)("Chapter description commit acknowledgement failed").as(SaveDescriptionResult.Uncertain))

    override def create(
        album: AlbumId,
        label: ChapterLabel,
        countries: NonEmptyList[CountryId],
        period: Period,
        sourceFolder: PhotoSource
    ): F[CreateResult] =
      val creation = mutationLock.runExclusive:
        val program =
          for
            saved <- readAlbum(album).eitherT
            plan  <- planning.planCreation(saved, label, countries, period, sourceFolder).map(_.asRight[Failure]).eitherT
            id    <- persistCreation(album, plan).eitherT
          yield id
        program.value.flatMap: creationResult =>
          creationResult.traverse(id => preparePhotos(album, id, sourceFolder).tupleLeft(id))
      MonadCancelThrow[F].uncancelable: _ =>
        creation.flatMap:
          case Left(failure)            => translateCreateFailure(failure).pure[F]
          case Right((id, preparation)) =>
            launchImport(album, preparation, retirements = Vector.empty[PhotoWriteIntent.Retirement]).map(CreateResult.Created(id, _))

    override def update(
        album: AlbumId,
        chapter: ChapterId,
        label: ChapterLabel,
        countries: NonEmptyList[CountryId],
        period: Period,
        sourceFolder: PhotoSource
    ): F[UpdateResult] =
      def applyPlan(previous: PlanningSnapshot, plan: ChapterPlanning.UpdatePlan) =
        val command = ChapterRepository.Update(album, chapter, label, countries, plan.period, sourceFolder, plan.order)
        applyUpdate(previous, command, sourceChanged = (plan.previousSource: String) =!= sourceFolder)
      val update = mutationLock.runExclusive:
        val updatePlan = readAlbum(album).eitherT.leftWiden[UpdateFailure].subflatMap: current =>
          translateUpdatePlan(planning.planUpdate(current, chapter, label, period, sourceFolder)).map(plan => (current, plan))
        val program: EitherT[F, UpdateFailure, Option[ImportLaunch]] =
          updatePlan.flatMap((previous, plan) => applyPlan(previous, plan))
        program.value
      MonadCancelThrow[F].uncancelable: _ =>
        update.flatMap:
          case Left(failure)       => translateUpdateFailure(failure).pure[F]
          case Right(None)         => UpdateResult.Updated(Scheduling.NotRequested).pure[F]
          case Right(Some(launch)) => launchImport(album, launch.preparation, retirements = launch.retirements).map(UpdateResult.Updated(_))
      .handleErrorWith(error => Logger[F].error(error)("Chapter update failed").as(UpdateResult.Failed))

    override def refresh(chapter: ChapterId): F[RefreshResult] =
      val refresh = mutationLock.runExclusive:
        Transaction[Db, F].run(chapters.findSource(chapter)).flatMap:
          case ChapterRepository.SourceResult.Found(album, source) =>
            preparePhotos(album, chapter, source).tupleLeft(album).map(_.asRight[RefreshResult])
          case ChapterRepository.SourceResult.ChapterNotFound => RefreshResult.ChapterNotFound.asLeft[(AlbumId, ImportPreparation)].pure[F]
          case ChapterRepository.SourceResult.Failed          => RefreshResult.Failed.asLeft[(AlbumId, ImportPreparation)].pure[F]
      MonadCancelThrow[F].uncancelable: _ =>
        refresh.flatMap:
          case Right((album, preparation)) =>
            launchImport(album, preparation, retirements = Vector.empty[PhotoWriteIntent.Retirement]).map(RefreshResult.Scheduled(_))
          case Left(failure) => failure.pure[F]
      .handleErrorWith(error => Logger[F].error(error)("Chapter photo Refresh failed").as(RefreshResult.Failed))

    private def launchImport(album: AlbumId, preparation: ImportPreparation, retirements: Vector[PhotoWriteIntent.Retirement]) =
      val launch = photos.retire(album, retirements = retirements).flatMap: _ =>
        preparation match
          case ImportPreparation.Prepared(request) => photos.launch(request)
          case ImportPreparation.Failed(error)     => Logger[F].error(error)("Saved chapter photo import could not be prepared").as(Scheduling.Failed)
      launch.handleErrorWith(error => Logger[F].error(error)("Saved chapter photo import could not be launched").as(Scheduling.Failed))

    private def readAlbum(id: AlbumId) =
      albums.readPlanning(id).map:
        case AlbumRepository.PlanningResult.Found(album) => album.asRight[Failure]
        case AlbumRepository.PlanningResult.NotFound     => Failure.AlbumNotFound.asLeft[PlanningSnapshot]
        case _: AlbumRepository.PlanningResult.Failed    => Failure.Unavailable.asLeft[PlanningSnapshot]

    private def translateUpdatePlan(result: ChapterPlanning.UpdateResult) =
      result match
        case ChapterPlanning.UpdateResult.Planned(plan)    => plan.asRight[UpdateFailure]
        case ChapterPlanning.UpdateResult.Rejected(reason) => Failure.Conflict(reason).asLeft[ChapterPlanning.UpdatePlan]
        case ChapterPlanning.UpdateResult.ChapterNotFound  => MissingChapter.asLeft[ChapterPlanning.UpdatePlan]

    private def applyUpdate(previous: PlanningSnapshot, command: ChapterRepository.Update, sourceChanged: Boolean) =
      val prepareUpdatedImport = prepareImport(command.album, command.chapter, command.sourceFolder, sourceChanged = sourceChanged)
      for
        retirements      <- prepareRetirements(command.chapter, sourceChanged = sourceChanged).eitherT
        _                <- persistUpdate(previous, command, retirements = retirements, sourceChanged = sourceChanged).eitherT
        maybePreparation <- prepareUpdatedImport.map(_.asRight[UpdateFailure]).eitherT
      yield maybePreparation.map(preparation => ImportLaunch(preparation, retirements = retirements))

    private def persistCreation(album: AlbumId, plan: ChapterPlanning.CreationResult) =
      plan match
        case ChapterPlanning.CreationResult.Rejected(reason)        => Failure.Conflict(reason).asLeft[ChapterId].pure[F]
        case ChapterPlanning.CreationResult.Failed                  => Failure.Unavailable.asLeft[ChapterId].pure[F]
        case ChapterPlanning.CreationResult.Planned(chapter, order) =>
          val save = Transaction[Db, F].run(chapters.create(album, chapter, order)).map:
            case ChapterRepository.CreateResult.Saved            => chapter.id.asRight[Failure]
            case ChapterRepository.CreateResult.AlbumNotFound    => Failure.AlbumNotFound.asLeft[ChapterId]
            case ChapterRepository.CreateResult.UnknownCountries => Failure.Conflict(ChapterConflict.UnknownCountries).asLeft[ChapterId]
            case ChapterRepository.CreateResult.Failed           => Failure.Unavailable.asLeft[ChapterId]
          save.handleErrorWith(error => resolveCreation(album, chapter.id, error))

    private def resolveCreation(album: AlbumId, chapter: ChapterId, error: Throwable) =
      val uncertainResult                         = Failure.Uncertain.asLeft[ChapterId]
      val readBack: F[Either[Failure, ChapterId]] = albums.readPlanning(album).map:
        case AlbumRepository.PlanningResult.Found(current) =>
          Either.cond(current.chapters.exists(_.id.value === chapter.value), right = chapter, Failure.Unavailable)
        case AlbumRepository.PlanningResult.NotFound | _: AlbumRepository.PlanningResult.Failed => uncertainResult
      val resolve = readBack.handleErrorWith: failure =>
        Logger[F].error(failure)("Chapter creation commit resolution failed").as(uncertainResult)
      Logger[F].error(error)("Chapter creation commit acknowledgement failed") >> resolve

    private def persistUpdate(
        previous: PlanningSnapshot,
        command: ChapterRepository.Update,
        retirements: Vector[PhotoWriteIntent.Retirement],
        sourceChanged: Boolean
    ) =
      val update = chapters.update(command).flatTap:
        case ChapterRepository.UpdateResult.Saved => retirements.traverse_(removePhoto)
        case _                                    => ().pure[Db]
      val commit = Transaction[Db, F].run(update).map:
        case ChapterRepository.UpdateResult.Saved            => ().asRight[UpdateFailure]
        case ChapterRepository.UpdateResult.ChapterNotFound  => MissingChapter.asLeft[Unit]
        case ChapterRepository.UpdateResult.AlbumNotFound    => Failure.AlbumNotFound.asLeft[Unit]
        case ChapterRepository.UpdateResult.UnknownCountries => Failure.Conflict(ChapterConflict.UnknownCountries).asLeft[Unit]
        case ChapterRepository.UpdateResult.Failed           => Failure.Unavailable.asLeft[Unit]
      commit.handleErrorWith(error => resolveUpdate(previous, command, error, sourceChanged = sourceChanged))

    private def prepareRetirements(chapter: ChapterId, sourceChanged: Boolean) =
      if !sourceChanged then Vector.empty[PhotoWriteIntent.Retirement].asRight[UpdateFailure].pure[F]
      else
        Transaction[Db, F].run(photoRepository.listChapter(chapter)).flatMap:
          case PhotoRepository.ListResult.Listed(current) =>
            current.traverse(photo => allocateRetirement(photo.chapter, photo.id, photo.thumbnail.location)).map(_.asRight[UpdateFailure])
          case PhotoRepository.ListResult.Failed => (Failure.Unavailable: UpdateFailure).asLeft[Vector[PhotoWriteIntent.Retirement]].pure[F]

    private def allocateRetirement(chapter: ChapterId, photo: PhotoId, location: ThumbnailLocation) =
      IdGenerator[F].generateId.map: id =>
        PhotoWriteIntent.Retirement(PhotoWriteIntentId(id), chapter, photo, location): PhotoWriteIntent.Retirement

    private def removePhoto(intent: PhotoWriteIntent.Retirement) =
      val record = photoRepository.recordWrite(intent).flatMap:
        case PhotoRepository.RecordWriteResult.Recorded => ().pure[Db]
        case PhotoRepository.RecordWriteResult.Failed   => new IllegalStateException("Chapter retirement evidence rejected").raiseError[Db, Unit]
      record >> photoRepository.remove(intent.photo).flatMap:
        case PhotoRepository.RemoveResult.Removed | PhotoRepository.RemoveResult.NotFound => ().pure[Db]
        case PhotoRepository.RemoveResult.Failed => new IllegalStateException("Chapter photo removal rejected").raiseError[Db, Unit]

    private def prepareImport(album: AlbumId, chapter: ChapterId, source: PhotoSource, sourceChanged: Boolean) =
      if !sourceChanged then none[ImportPreparation].pure[F]
      else
        preparePhotos(album, chapter, source).flatTap:
          case _: ImportPreparation.Failed   => photos.suspend(chapter)
          case _: ImportPreparation.Prepared => ().pure[F]
        .map(_.some)

    private def preparePhotos(album: AlbumId, chapter: ChapterId, source: PhotoSource) =
      photos.prepare(album, chapter, source).attempt.map:
        case Right(request) => ImportPreparation.Prepared(request)
        case Left(error)    => ImportPreparation.Failed(error)

    private def resolveUpdate(previous: PlanningSnapshot, command: ChapterRepository.Update, error: Throwable, sourceChanged: Boolean) =
      val uncertainResult: Either[UpdateFailure, Unit] = Failure.Uncertain.asLeft[Unit]
      val suspendPreviousImport                        = photos.suspend(command.chapter).handleErrorWith: failure =>
        Logger[F].error(failure)("Could not suspend photo import after uncertain chapter update")
      val readBack = albums.readPlanning(command.album).map:
        case AlbumRepository.PlanningResult.Found(current) =>
          current.chapters.find(_.id.value === command.chapter.value) match
            case Some(saved) if matchesUpdate(saved, command) && current.chapters.map(_.id.value).toList === command.order.toList.map(_.value) =>
              ().asRight[UpdateFailure]
            case _ if Eq.fromUniversalEquals[PlanningSnapshot].eqv(current, previous) => Failure.Unavailable.asLeft[Unit]
            case _                                                                    => uncertainResult
        case AlbumRepository.PlanningResult.NotFound | _: AlbumRepository.PlanningResult.Failed => uncertainResult
      val resolve = readBack.handleErrorWith: failure =>
        Logger[F].error(failure)("Chapter update commit resolution failed").as(uncertainResult)
      Logger[F].error(error)("Chapter update commit acknowledgement failed") >> resolve.flatTap:
        case Left(Failure.Uncertain) => suspendPreviousImport.whenA(sourceChanged)
        case _                       => ().pure[F]

    private def matchesUpdate(saved: ChapterMetadata, command: ChapterRepository.Update) =
      Eq.fromUniversalEquals[ChapterLabel].eqv(saved.destination.label, command.label) &&
        saved.destination.countries.map(_.id.value) === command.countries.map(_.value) &&
        saved.period.firstDay.isEqual(command.period.firstDay) && (saved.period.days: Long) === command.period.days &&
        (saved.sourceFolder: String) === command.sourceFolder

    private def translateCreateFailure(failure: Failure) = failure match
      case Failure.AlbumNotFound    => CreateResult.AlbumNotFound
      case Failure.Conflict(reason) => CreateResult.Rejected(reason)
      case Failure.Unavailable      => CreateResult.Failed
      case Failure.Uncertain        => CreateResult.Uncertain

    private def translateUpdateFailure(failure: UpdateFailure) = failure match
      case Failure.AlbumNotFound    => UpdateResult.AlbumNotFound
      case MissingChapter           => UpdateResult.ChapterNotFound
      case Failure.Conflict(reason) => UpdateResult.Rejected(reason)
      case Failure.Unavailable      => UpdateResult.Failed
      case Failure.Uncertain        => UpdateResult.Uncertain

  final private case class ImportLaunch(preparation: ImportPreparation, retirements: Vector[PhotoWriteIntent.Retirement])

  private enum ImportPreparation:
    case Prepared(request: Request)
    case Failed(reason: Throwable)

  private enum Failure:
    case AlbumNotFound, Unavailable, Uncertain
    case Conflict(reason: ChapterConflict)

  private case object MissingChapter
  private type UpdateFailure = Failure | MissingChapter.type

  enum CreateResult:
    case Created(id: ChapterId, scheduling: Scheduling)
    case Rejected(reason: ChapterConflict)
    case AlbumNotFound, Failed, Uncertain

  enum SaveDescriptionResult:
    case Saved, AlbumNotFound, ChapterNotFound, Failed, Uncertain

  enum UpdateResult:
    case Updated(scheduling: Scheduling)
    case Rejected(reason: ChapterConflict)
    case ChapterNotFound, AlbumNotFound, Failed, Uncertain

  enum RefreshResult:
    case Scheduled(scheduling: Scheduling)
    case ChapterNotFound, Failed

  enum Period:
    case AlbumYear
    case Dates(value: VisitPeriod)
