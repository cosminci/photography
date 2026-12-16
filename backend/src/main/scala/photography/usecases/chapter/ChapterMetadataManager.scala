package photography.usecases.chapter

import cats.MonadThrow
import cats.data.EitherT
import cats.data.NonEmptyList
import cats.effect.kernel.MonadCancelThrow
import cats.effect.std.Mutex
import cats.syntax.all.*
import org.typelevel.log4cats.Logger
import photography.capabilities.IdGenerator
import photography.capabilities.Transaction
import photography.domain.album.*
import photography.ports.album.AlbumRepository
import photography.ports.album.AlbumRepository.ChapterMetadata
import photography.ports.album.AlbumRepository.PlanningSnapshot
import photography.ports.chapter.ChapterRepository
import photography.ports.photo.PhotoRepository
import photography.syntax.EitherSyntax.*
import photography.usecases.chapter.ChapterMetadataManager.*
import photography.usecases.photo.ChapterPhotoImporter
import photography.usecases.photo.ChapterPhotoImporter.Request
import photography.usecases.photo.ChapterPhotoImporter.Scheduling

trait ChapterMetadataManager[F[_]]:
  def saveDescription(album: AlbumId, chapter: ChapterId, text: String): F[SaveDescriptionResult]
  def create(album: AlbumId, name: DestinationName, countries: NonEmptyList[CountryId], period: Period, sourceFolder: PhotoSource): F[CreateResult]
  def update(
      album: AlbumId,
      chapter: ChapterId,
      name: DestinationName,
      countries: NonEmptyList[CountryId],
      period: Period,
      sourceFolder: PhotoSource
  ): F[UpdateResult]
  def refresh(chapter: ChapterId): F[RefreshResult]

object ChapterMetadataManager:
  def make[F[_]: MonadCancelThrow: IdGenerator: Mutex: Logger, Db[_]: MonadThrow](
      albums: AlbumRepository[F],
      chapters: ChapterRepository.Metadata[Db],
      planner: ChapterPlanner[F],
      importer: ChapterPhotoImporter[F],
      photos: PhotoRepository[Db]
  )(using Transaction[Db, F]): ChapterMetadataManager[F] =
    new LiveChapterMetadataManager(albums, chapters, planner, importer, photos)

  final private class LiveChapterMetadataManager[F[_]: MonadCancelThrow: IdGenerator: Mutex: Logger, Db[_]: MonadThrow](
      albums: AlbumRepository[F],
      chapters: ChapterRepository.Metadata[Db],
      planner: ChapterPlanner[F],
      importer: ChapterPhotoImporter[F],
      photos: PhotoRepository[Db]
  )(using Transaction[Db, F]) extends ChapterMetadataManager[F]:
    override def saveDescription(album: AlbumId, chapter: ChapterId, text: String): F[SaveDescriptionResult] =
      MonadCancelThrow[F].uncancelable: _ =>
        Transaction[Db, F].run(chapters.saveDescription(album, chapter, text = text)).flatMap:
          case ChapterRepository.SaveDescriptionResult.Saved           => SaveDescriptionResult.Saved.pure[F]
          case ChapterRepository.SaveDescriptionResult.AlbumNotFound   => SaveDescriptionResult.AlbumNotFound.pure[F]
          case ChapterRepository.SaveDescriptionResult.ChapterNotFound => SaveDescriptionResult.ChapterNotFound.pure[F]
          case ChapterRepository.SaveDescriptionResult.Failed(cause)   =>
            Logger[F].error(cause)("Chapter description write failed").as(SaveDescriptionResult.Failed)
          case ChapterRepository.SaveDescriptionResult.Uncertain => SaveDescriptionResult.Uncertain.pure[F]
        .handleErrorWith(error => Logger[F].error(error)("Chapter description commit acknowledgement failed").as(SaveDescriptionResult.Uncertain))

    override def create(
        album: AlbumId,
        name: DestinationName,
        countries: NonEmptyList[CountryId],
        period: Period,
        sourceFolder: PhotoSource
    ): F[CreateResult] =
      val creation = summon[Mutex[F]].lock.surround:
        val program =
          for
            saved <- readAlbum(album).eitherT
            plan  <- planner.planCreation(saved, name, countries, period, sourceFolder).lift[Failure]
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
        name: DestinationName,
        countries: NonEmptyList[CountryId],
        period: Period,
        sourceFolder: PhotoSource
    ): F[UpdateResult] =
      def applyPlan(plan: ChapterPlanner.UpdatePlan) =
        val command = ChapterRepository.Update(album, chapter, name, countries, plan.period, sourceFolder, plan.order)
        applyUpdate(plan.previousSource, command)
      val update = summon[Mutex[F]].lock.surround:
        val updatePlan = readAlbum(album).eitherT.leftWiden[UpdateFailure].subflatMap: current =>
          translateUpdatePlan(planner.planUpdate(current, chapter, name, period, sourceFolder))
        val program: EitherT[F, UpdateFailure, Option[ImportLaunch]] =
          for
            plan        <- updatePlan
            maybeLaunch <- applyPlan(plan)
          yield maybeLaunch
        program.value
      MonadCancelThrow[F].uncancelable: _ =>
        update.flatMap:
          case Left(failure)       => translateUpdateFailure(failure).pure[F]
          case Right(None)         => UpdateResult.Updated(Scheduling.NotRequested).pure[F]
          case Right(Some(launch)) => launchImport(album, launch.preparation, retirements = launch.retirements).map(UpdateResult.Updated(_))
      .handleErrorWith(error => Logger[F].error(error)("Chapter update failed").as(UpdateResult.Failed))

    override def refresh(chapter: ChapterId): F[RefreshResult] =
      val refresh = summon[Mutex[F]].lock.surround:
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

    private def launchImport(album: AlbumId, preparation: ImportPreparation, retirements: Vector[PhotoWriteIntent.Retirement]) =
      val launch = importer.retirePhotos(album, retirements = retirements).flatMap: _ =>
        preparation match
          case ImportPreparation.Prepared(request) => importer.launch(request)
          case ImportPreparation.Failed(error)     => Logger[F].error(error)("Saved chapter photo import could not be prepared").as(Scheduling.Failed)
      launch.handleErrorWith(error => Logger[F].error(error)("Saved chapter photo import could not be launched").as(Scheduling.Failed))

    private def readAlbum(id: AlbumId) =
      albums.readPlanning(id).map:
        case AlbumRepository.PlanningResult.Found(album) => album.asRight[Failure]
        case AlbumRepository.PlanningResult.NotFound     => Failure.AlbumNotFound.asLeft[PlanningSnapshot]
        case _: AlbumRepository.PlanningResult.Failed    => Failure.Unavailable.asLeft[PlanningSnapshot]

    private def translateUpdatePlan(result: ChapterPlanner.UpdateResult) =
      result match
        case ChapterPlanner.UpdateResult.Planned(plan)    => plan.asRight[UpdateFailure]
        case ChapterPlanner.UpdateResult.Rejected(reason) => Failure.Conflict(reason).asLeft[ChapterPlanner.UpdatePlan]
        case ChapterPlanner.UpdateResult.ChapterNotFound  => MissingChapter.asLeft[ChapterPlanner.UpdatePlan]

    private def applyUpdate(previousSource: PhotoSource, command: ChapterRepository.Update) =
      val sourceChanged = (previousSource: String) =!= command.sourceFolder
      for
        retirements      <- prepareRetirements(command.chapter, sourceChanged = sourceChanged).lift[UpdateFailure]
        _                <- persistUpdate(previousSource, command, retirements = retirements).eitherT
        maybePreparation <- prepareImport(command.album, command.chapter, command.sourceFolder, sourceChanged = sourceChanged).lift[UpdateFailure]
      yield maybePreparation.map(preparation => ImportLaunch(preparation, retirements = retirements))

    private def persistCreation(album: AlbumId, plan: ChapterPlanner.CreationResult) =
      val save = plan match
        case ChapterPlanner.CreationResult.Rejected(reason)        => Failure.Conflict(reason).asLeft[ChapterId].pure[F]
        case ChapterPlanner.CreationResult.Failed                  => Failure.Unavailable.asLeft[ChapterId].pure[F]
        case ChapterPlanner.CreationResult.Planned(chapter, order) =>
          Transaction[Db, F].run(chapters.create(album, chapter, order)).map:
            case ChapterRepository.CreateResult.Saved            => chapter.id.asRight[Failure]
            case ChapterRepository.CreateResult.AlbumNotFound    => Failure.AlbumNotFound.asLeft[ChapterId]
            case ChapterRepository.CreateResult.UnknownCountries => Failure.Conflict(ChapterConflict.UnknownCountries).asLeft[ChapterId]
            case ChapterRepository.CreateResult.Failed           => Failure.Unavailable.asLeft[ChapterId]
      save.handleErrorWith(error => Logger[F].error(error)("Chapter creation failed").as(Failure.Unavailable.asLeft[ChapterId]))

    private def persistUpdate(
        previousSource: PhotoSource,
        command: ChapterRepository.Update,
        retirements: Vector[PhotoWriteIntent.Retirement]
    ) =
      val update = chapters.update(command).flatTap:
        case ChapterRepository.UpdateResult.Saved => retirements.traverse_(removePhoto)
        case _                                    => ().pure[Db]
      val commit = Transaction[Db, F].run(update).handleErrorWith: error =>
        resolveUpdate(previousSource, command, error)
      commit.map:
        case ChapterRepository.UpdateResult.Saved            => ().asRight[UpdateFailure]
        case ChapterRepository.UpdateResult.ChapterNotFound  => MissingChapter.asLeft[Unit]
        case ChapterRepository.UpdateResult.AlbumNotFound    => Failure.AlbumNotFound.asLeft[Unit]
        case ChapterRepository.UpdateResult.UnknownCountries => Failure.Conflict(ChapterConflict.UnknownCountries).asLeft[Unit]
        case ChapterRepository.UpdateResult.Failed           => Failure.Unavailable.asLeft[Unit]

    private def prepareRetirements(chapter: ChapterId, sourceChanged: Boolean) =
      if !sourceChanged then Vector.empty[PhotoWriteIntent.Retirement].pure[F]
      else
        Transaction[Db, F].run(photos.listChapter(chapter)).flatMap:
          case PhotoRepository.ListResult.Listed(current) =>
            current.traverse(photo => allocateRetirement(photo.chapter, photo.id, photo.thumbnail.location))
          case PhotoRepository.ListResult.Failed =>
            new IllegalStateException("Chapter photo listing failed").raiseError[F, Vector[PhotoWriteIntent.Retirement]]

    private def allocateRetirement(chapter: ChapterId, photo: PhotoId, location: ThumbnailLocation) =
      IdGenerator[F].generateId.map: id =>
        PhotoWriteIntent.Retirement(PhotoWriteIntentId(id), chapter, photo, location): PhotoWriteIntent.Retirement

    private def removePhoto(intent: PhotoWriteIntent.Retirement) =
      val record = photos.recordWrite(intent).flatMap:
        case PhotoRepository.RecordWriteResult.Recorded => ().pure[Db]
        case PhotoRepository.RecordWriteResult.Failed   => new IllegalStateException("Chapter retirement evidence rejected").raiseError[Db, Unit]
      record >> photos.remove(intent.photo).flatMap:
        case PhotoRepository.WriteResult.Applied => ().pure[Db]
        case PhotoRepository.WriteResult.Failed  => new IllegalStateException("Chapter photo removal rejected").raiseError[Db, Unit]

    private def prepareImport(album: AlbumId, chapter: ChapterId, source: PhotoSource, sourceChanged: Boolean) =
      if !sourceChanged then none[ImportPreparation].pure[F]
      else
        preparePhotos(album, chapter, source).flatTap:
          case _: ImportPreparation.Failed   => importer.suspend(chapter)
          case _: ImportPreparation.Prepared => ().pure[F]
        .map(_.some)

    private def preparePhotos(album: AlbumId, chapter: ChapterId, source: PhotoSource) =
      importer.prepare(album, chapter, source).attempt.map:
        case Right(request) => ImportPreparation.Prepared(request)
        case Left(error)    => ImportPreparation.Failed(error)

    private def resolveUpdate(previousSource: PhotoSource, command: ChapterRepository.Update, error: Throwable) =
      val uncertain =
        if (previousSource: String) === command.sourceFolder then ChapterRepository.UpdateResult.Failed.pure[F]
        else importer.suspend(command.chapter).as(ChapterRepository.UpdateResult.Failed)
      Logger[F].error(error)("Chapter update commit acknowledgement failed") >> albums.readPlanning(command.album).flatMap:
        case AlbumRepository.PlanningResult.Found(current) =>
          current.chapters.find(_.id.value === command.chapter.value) match
            case Some(saved) if matchesUpdate(saved, command) && current.chapters.map(_.id.value).toList === command.order.toList.map(_.value) =>
              ChapterRepository.UpdateResult.Saved.pure[F]
            case Some(saved) if (saved.sourceFolder: String) === previousSource => ChapterRepository.UpdateResult.Failed.pure[F]
            case _                                                              => uncertain
        case _ => uncertain
      .handleErrorWith: failure =>
        Logger[F].error(failure)("Chapter update commit resolution failed") >> uncertain

    private def matchesUpdate(saved: ChapterMetadata, command: ChapterRepository.Update) =
      (saved.destination.name: String) === command.name &&
        saved.destination.countries.map(_.id.value) === command.countries.map(_.value) &&
        saved.period.firstDay.isEqual(command.period.firstDay) && (saved.period.days: Long) === command.period.days &&
        (saved.sourceFolder: String) === command.sourceFolder

    private def translateCreateFailure(failure: Failure) = failure match
      case Failure.AlbumNotFound    => CreateResult.AlbumNotFound
      case Failure.Conflict(reason) => CreateResult.Rejected(reason)
      case Failure.Unavailable      => CreateResult.Failed

    private def translateUpdateFailure(failure: UpdateFailure) = failure match
      case Failure.AlbumNotFound    => UpdateResult.AlbumNotFound
      case MissingChapter           => UpdateResult.ChapterNotFound
      case Failure.Conflict(reason) => UpdateResult.Rejected(reason)
      case Failure.Unavailable      => UpdateResult.Failed

  final private case class ImportLaunch(preparation: ImportPreparation, retirements: Vector[PhotoWriteIntent.Retirement])

  private enum ImportPreparation:
    case Prepared(request: Request)
    case Failed(reason: Throwable)

  private enum Failure:
    case AlbumNotFound, Unavailable
    case Conflict(reason: ChapterConflict)

  private case object MissingChapter
  private type UpdateFailure = Failure | MissingChapter.type

  enum CreateResult:
    case Created(id: ChapterId, scheduling: Scheduling)
    case Rejected(reason: ChapterConflict)
    case AlbumNotFound, Failed

  enum SaveDescriptionResult:
    case Saved, AlbumNotFound, ChapterNotFound, Failed, Uncertain

  enum UpdateResult:
    case Updated(scheduling: Scheduling)
    case Rejected(reason: ChapterConflict)
    case ChapterNotFound, AlbumNotFound, Failed

  enum RefreshResult:
    case Scheduled(scheduling: Scheduling)
    case ChapterNotFound, Failed

  enum Period:
    case AlbumYear
    case Dates(value: VisitPeriod)
