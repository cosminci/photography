package photography.usecases.gear

import cats.effect.kernel.MonadCancelThrow
import cats.syntax.all.*
import photography.capabilities.{IdGenerator, MutationLock, Transaction}
import org.typelevel.log4cats.Logger
import photography.domain.gear.*
import photography.ports.chapter.ChapterRepository
import photography.ports.gear.GearRepository
import photography.usecases.gear.GearManager.*

trait GearManager[F[_]] extends GearManager.SelectionCheck[F]:
  def createCamera(code: CameraExifCode, name: CameraName, kind: CameraKind): F[CameraCreateResult]
  def updateCamera(camera: Camera): F[CameraUpdateResult]
  def deleteCamera(id: CameraId): F[CameraDeleteResult]
  def createLens(code: LensExifCode, name: LensName, mount: LensMount, coverage: SensorFormat): F[LensCreateResult]
  def updateLens(lens: Lens): F[LensUpdateResult]
  def deleteLens(id: LensId): F[LensDeleteResult]
  def readCatalog: F[CatalogResult]

object GearManager:
  trait SelectionCheck[F[_]]:
    def checkSelection(entries: Vector[CameraSelection]): F[SelectionResult]

  def make[F[_]: MonadCancelThrow: IdGenerator: Logger, Db[_]](
      repository: GearRepository[F],
      chapters: ChapterRepository[Db],
      mutationLock: MutationLock[F]
  )(using
      Transaction[Db, F]
  ): GearManager[F] =
    new LiveGearManager(repository, chapters, mutationLock)

  final private class LiveGearManager[F[_]: MonadCancelThrow: IdGenerator: Logger, Db[_]](
      repository: GearRepository[F],
      chapters: ChapterRepository[Db],
      mutationLock: MutationLock[F]
  )(using Transaction[Db, F]) extends GearManager[F]:
    override def createCamera(code: CameraExifCode, name: CameraName, kind: CameraKind): F[CameraCreateResult] =
      IdGenerator[F].generateId.flatMap: id =>
        val camera = Camera(CameraId(id), code, name, kind)
        repository.createCamera(camera).map:
          case GearRepository.CameraCreateResult.Created   => CameraCreateResult.Created(camera)
          case GearRepository.CameraCreateResult.Conflict  => CameraCreateResult.Conflict
          case GearRepository.CameraCreateResult.Failed    => CameraCreateResult.Failed
          case GearRepository.CameraCreateResult.Uncertain => CameraCreateResult.Uncertain

    override def updateCamera(camera: Camera): F[CameraUpdateResult] =
      mutationLock.runExclusive:
        MonadCancelThrow[F].uncancelable: _ =>
          repository.readCatalog.flatMap:
            case GearRepository.CatalogReadResult.Failed         => CameraUpdateResult.Failed.pure[F]
            case GearRepository.CatalogReadResult.Found(catalog) =>
              if !catalog.cameras.exists(_.id.value === camera.id.value) then CameraUpdateResult.NotFound.pure[F]
              else
                readSavedSelections.flatMap:
                  case ChapterRepository.SelectionsReadResult.Failed       => CameraUpdateResult.Failed.pure[F]
                  case ChapterRepository.SelectionsReadResult.Found(saved) =>
                    if preservesCameraSelections(catalog, camera, saved) then saveCamera(camera)
                    else CameraUpdateResult.InvalidatesSelection.pure[F]

    override def deleteCamera(id: CameraId): F[CameraDeleteResult] =
      mutationLock.runExclusive:
        MonadCancelThrow[F].uncancelable: _ =>
          repository.deleteCamera(id).map:
            case GearRepository.CameraDeleteResult.Deleted   => CameraDeleteResult.Deleted
            case GearRepository.CameraDeleteResult.NotFound  => CameraDeleteResult.NotFound
            case GearRepository.CameraDeleteResult.Used      => CameraDeleteResult.Used
            case GearRepository.CameraDeleteResult.Failed    => CameraDeleteResult.Failed
            case GearRepository.CameraDeleteResult.Uncertain => CameraDeleteResult.Uncertain

    override def createLens(code: LensExifCode, name: LensName, mount: LensMount, coverage: SensorFormat): F[LensCreateResult] =
      IdGenerator[F].generateId.flatMap: id =>
        val lens = Lens(LensId(id), code, name, mount = mount, coverage = coverage)
        repository.createLens(lens).map:
          case GearRepository.LensCreateResult.Created   => LensCreateResult.Created(lens)
          case GearRepository.LensCreateResult.Conflict  => LensCreateResult.Conflict
          case GearRepository.LensCreateResult.Failed    => LensCreateResult.Failed
          case GearRepository.LensCreateResult.Uncertain => LensCreateResult.Uncertain

    override def updateLens(lens: Lens): F[LensUpdateResult] =
      mutationLock.runExclusive:
        MonadCancelThrow[F].uncancelable: _ =>
          repository.readCatalog.flatMap:
            case GearRepository.CatalogReadResult.Failed         => LensUpdateResult.Failed.pure[F]
            case GearRepository.CatalogReadResult.Found(catalog) =>
              if !catalog.lenses.exists(_.id.value === lens.id.value) then LensUpdateResult.NotFound.pure[F]
              else
                readSavedSelections.flatMap:
                  case ChapterRepository.SelectionsReadResult.Failed       => LensUpdateResult.Failed.pure[F]
                  case ChapterRepository.SelectionsReadResult.Found(saved) =>
                    if preservesLensSelections(catalog, lens, saved) then saveLens(lens)
                    else LensUpdateResult.InvalidatesSelection.pure[F]

    override def deleteLens(id: LensId): F[LensDeleteResult] =
      mutationLock.runExclusive:
        MonadCancelThrow[F].uncancelable: _ =>
          repository.deleteLens(id).map:
            case GearRepository.LensDeleteResult.Deleted   => LensDeleteResult.Deleted
            case GearRepository.LensDeleteResult.NotFound  => LensDeleteResult.NotFound
            case GearRepository.LensDeleteResult.Used      => LensDeleteResult.Used
            case GearRepository.LensDeleteResult.Failed    => LensDeleteResult.Failed
            case GearRepository.LensDeleteResult.Uncertain => LensDeleteResult.Uncertain

    override def readCatalog: F[CatalogResult] =
      repository.readCatalog.map:
        case GearRepository.CatalogReadResult.Found(current) => CatalogResult.Found(current)
        case GearRepository.CatalogReadResult.Failed         => CatalogResult.Failed

    override def checkSelection(entries: Vector[CameraSelection]): F[SelectionResult] =
      repository.readCatalog.map:
        case GearRepository.CatalogReadResult.Failed         => SelectionResult.Failed
        case GearRepository.CatalogReadResult.Found(catalog) =>
          GearSelection.from(entries).flatTap(_.entries.traverse_(entry => checkCamera(catalog, entry)))
            .fold(SelectionResult.Rejected(_), SelectionResult.Accepted(_))

    private def preservesCameraSelections(catalog: GearCatalog, camera: Camera, saved: Vector[ChapterGearSelection]) =
      val updated  = catalog.copy(cameras = catalog.cameras.map(current => if current.id.value === camera.id.value then camera else current))
      val selected = saved.flatMap(_.selection.entries).filter(_.camera.value === camera.id.value)
      preservesSelections(updated, selections = selected)

    private def preservesLensSelections(catalog: GearCatalog, lens: Lens, saved: Vector[ChapterGearSelection]) =
      val updated  = catalog.copy(lenses = catalog.lenses.map(current => if current.id.value === lens.id.value then lens else current))
      val selected = saved.flatMap(_.selection.entries).filter: entry =>
        entry.use match
          case CameraUse.FixedLens               => false
          case CameraUse.Interchangeable(lenses) => lenses.exists(_.value === lens.id.value)
      preservesSelections(updated, selections = selected)

    private def saveCamera(camera: Camera) =
      repository.updateCamera(camera).map:
        case GearRepository.CameraUpdateResult.Updated   => CameraUpdateResult.Updated
        case GearRepository.CameraUpdateResult.NotFound  => CameraUpdateResult.NotFound
        case GearRepository.CameraUpdateResult.Conflict  => CameraUpdateResult.Conflict
        case GearRepository.CameraUpdateResult.Failed    => CameraUpdateResult.Failed
        case GearRepository.CameraUpdateResult.Uncertain => CameraUpdateResult.Uncertain

    private def saveLens(lens: Lens) =
      repository.updateLens(lens).map:
        case GearRepository.LensUpdateResult.Updated   => LensUpdateResult.Updated
        case GearRepository.LensUpdateResult.NotFound  => LensUpdateResult.NotFound
        case GearRepository.LensUpdateResult.Conflict  => LensUpdateResult.Conflict
        case GearRepository.LensUpdateResult.Failed    => LensUpdateResult.Failed
        case GearRepository.LensUpdateResult.Uncertain => LensUpdateResult.Uncertain

    private def preservesSelections(catalog: GearCatalog, selections: Vector[CameraSelection]) =
      selections.forall(entry => checkCamera(catalog, entry).isRight)

    private def checkCamera(catalog: GearCatalog, entry: CameraSelection): Either[GearSelection.Failure, Unit] =
      catalog.cameras.find(_.id.value === entry.camera.value).toRight(GearSelection.Failure.UnknownCamera).flatMap: camera =>
        (camera.kind, entry.use) match
          case (CameraKind.FixedLens, CameraUse.FixedLens)                                 => ().asRight[GearSelection.Failure]
          case (kind: CameraKind.InterchangeableLens, CameraUse.Interchangeable(selected)) => selected.traverse_(checkLens(catalog, kind, _))
          case _                                                                           => GearSelection.Failure.CameraKindMismatch.asLeft[Unit]

    private def checkLens(catalog: GearCatalog, kind: CameraKind.InterchangeableLens, id: LensId) =
      catalog.lenses.find(_.id.value === id.value).toRight(GearSelection.Failure.UnknownLens).flatMap: lens =>
        val compatible = kind.mount === lens.mount && (kind.sensor === SensorFormat.ApsC || lens.coverage === SensorFormat.FullFrame)
        Either.cond(compatible, right = (), GearSelection.Failure.IncompatibleLens)

    private def readSavedSelections =
      Transaction[Db, F].run(chapters.readSelections).handleErrorWith: error =>
        Logger[F].error(error)("Saved chapter selections read failed").as(ChapterRepository.SelectionsReadResult.Failed)

  enum CameraCreateResult:
    case Created(camera: Camera)
    case Conflict, Failed, Uncertain
  enum CameraUpdateResult:
    case Updated, NotFound, Conflict, InvalidatesSelection, Failed, Uncertain
  enum CameraDeleteResult:
    case Deleted, NotFound, Used, Failed, Uncertain
  enum LensCreateResult:
    case Created(lens: Lens)
    case Conflict, Failed, Uncertain
  enum LensUpdateResult:
    case Updated, NotFound, Conflict, InvalidatesSelection, Failed, Uncertain
  enum LensDeleteResult:
    case Deleted, NotFound, Used, Failed, Uncertain
  enum CatalogResult:
    case Found(catalog: GearCatalog)
    case Failed
  enum SelectionResult:
    case Accepted(selection: GearSelection)
    case Rejected(reason: GearSelection.Failure)
    case Failed
