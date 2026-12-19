package photography.usecases.gear

import cats.effect.kernel.MonadCancelThrow
import cats.effect.std.Mutex
import cats.syntax.all.*
import org.typelevel.log4cats.Logger
import photography.capabilities.{IdGenerator, Transaction}
import photography.domain.gear.*
import photography.ports.chapter.ChapterRepository
import photography.ports.gear.GearRepository
import photography.syntax.EitherSyntax.*
import photography.syntax.EitherSyntax.Pure.*
import photography.usecases.gear.GearManager.*

trait GearManager[F[_]]:
  def createCamera(code: CameraExifCode, name: CameraName, kind: CameraKind): F[CameraCreateResult]
  def updateCamera(camera: Camera): F[CameraUpdateResult]
  def deleteCamera(id: CameraId): F[CameraDeleteResult]
  def createLens(code: LensExifCode, name: LensName, mount: LensMount, coverage: SensorFormat): F[LensCreateResult]
  def updateLens(lens: Lens): F[LensUpdateResult]
  def deleteLens(id: LensId): F[LensDeleteResult]
  def readCatalog: F[CatalogResult]

object GearManager:
  def make[F[_]: MonadCancelThrow: Mutex: IdGenerator: Logger, Db[_]](gear: GearRepository[F], chapters: ChapterRepository[Db])(using
      Transaction[Db, F]
  ): GearManager[F] =
    new LiveGearManager(gear, chapters)

  final private class LiveGearManager[F[_]: MonadCancelThrow: Mutex: IdGenerator: Logger, Db[_]](
      gear: GearRepository[F],
      chapters: ChapterRepository[Db]
  )(using Transaction[Db, F]) extends GearManager[F]:
    override def createCamera(code: CameraExifCode, name: CameraName, kind: CameraKind): F[CameraCreateResult] =
      IdGenerator[F].generateId.flatMap: id =>
        val camera = Camera(CameraId(id), code, name, kind)
        gear.createCamera(camera).map:
          case GearRepository.CameraCreateResult.Created   => CameraCreateResult.Created(camera)
          case GearRepository.CameraCreateResult.Conflict  => CameraCreateResult.Conflict
          case GearRepository.CameraCreateResult.Failed    => CameraCreateResult.Failed
          case GearRepository.CameraCreateResult.Uncertain => CameraCreateResult.Uncertain

    override def updateCamera(camera: Camera): F[CameraUpdateResult] =
      summon[Mutex[F]].lock.surround:
        MonadCancelThrow[F].uncancelable: _ =>
          val update =
            for
              catalog <- readFoundCatalog.orFail(ifEmpty = CameraUpdateResult.Failed)
              _       <- catalog.cameras.exists(_.id.value === camera.id.value).ensure[F, CameraUpdateResult](ifFalse = CameraUpdateResult.NotFound)
              saved   <- readSavedSelections.orFail(ifEmpty = CameraUpdateResult.Failed)
              _ <- preservesCameraSelections(catalog, camera, saved).ensure[F, CameraUpdateResult](ifFalse = CameraUpdateResult.InvalidatesSelection)
              result <- saveCamera(camera).lift[CameraUpdateResult]
            yield result
          update.merge

    override def deleteCamera(id: CameraId): F[CameraDeleteResult] =
      summon[Mutex[F]].lock.surround:
        MonadCancelThrow[F].uncancelable: _ =>
          gear.deleteCamera(id).map:
            case GearRepository.CameraDeleteResult.Deleted   => CameraDeleteResult.Deleted
            case GearRepository.CameraDeleteResult.NotFound  => CameraDeleteResult.NotFound
            case GearRepository.CameraDeleteResult.Used      => CameraDeleteResult.Used
            case GearRepository.CameraDeleteResult.Failed    => CameraDeleteResult.Failed
            case GearRepository.CameraDeleteResult.Uncertain => CameraDeleteResult.Uncertain

    override def createLens(code: LensExifCode, name: LensName, mount: LensMount, coverage: SensorFormat): F[LensCreateResult] =
      IdGenerator[F].generateId.flatMap: id =>
        val lens = Lens(LensId(id), code, name, mount = mount, coverage = coverage)
        gear.createLens(lens).map:
          case GearRepository.LensCreateResult.Created   => LensCreateResult.Created(lens)
          case GearRepository.LensCreateResult.Conflict  => LensCreateResult.Conflict
          case GearRepository.LensCreateResult.Failed    => LensCreateResult.Failed
          case GearRepository.LensCreateResult.Uncertain => LensCreateResult.Uncertain

    override def updateLens(lens: Lens): F[LensUpdateResult] =
      summon[Mutex[F]].lock.surround:
        MonadCancelThrow[F].uncancelable: _ =>
          val update =
            for
              catalog <- readFoundCatalog.orFail(ifEmpty = LensUpdateResult.Failed)
              _       <- catalog.lenses.exists(_.id.value === lens.id.value).ensure[F, LensUpdateResult](ifFalse = LensUpdateResult.NotFound)
              saved   <- readSavedSelections.orFail(ifEmpty = LensUpdateResult.Failed)
              _       <- preservesLensSelections(catalog, lens, saved).ensure[F, LensUpdateResult](ifFalse = LensUpdateResult.InvalidatesSelection)
              result  <- saveLens(lens).lift[LensUpdateResult]
            yield result
          update.merge

    override def deleteLens(id: LensId): F[LensDeleteResult] =
      summon[Mutex[F]].lock.surround:
        MonadCancelThrow[F].uncancelable: _ =>
          gear.deleteLens(id).map:
            case GearRepository.LensDeleteResult.Deleted   => LensDeleteResult.Deleted
            case GearRepository.LensDeleteResult.NotFound  => LensDeleteResult.NotFound
            case GearRepository.LensDeleteResult.Used      => LensDeleteResult.Used
            case GearRepository.LensDeleteResult.Failed    => LensDeleteResult.Failed
            case GearRepository.LensDeleteResult.Uncertain => LensDeleteResult.Uncertain

    override def readCatalog: F[CatalogResult] =
      gear.readCatalog.map:
        case GearRepository.CatalogReadResult.Found(current) => CatalogResult.Found(current)
        case GearRepository.CatalogReadResult.Failed         => CatalogResult.Failed

    private def preservesCameraSelections(catalog: GearCatalog, camera: Camera, saved: Vector[ChapterGearSelection]) =
      val updated  = catalog.copy(cameras = catalog.cameras.map(current => if current.id.value === camera.id.value then camera else current))
      val selected = saved.flatMap(_.selection).filter(_.camera.value === camera.id.value)
      preservesSelections(updated, selections = selected)

    private def preservesLensSelections(catalog: GearCatalog, lens: Lens, saved: Vector[ChapterGearSelection]) =
      val updated  = catalog.copy(lenses = catalog.lenses.map(current => if current.id.value === lens.id.value then lens else current))
      val selected = saved.flatMap(_.selection).filter: entry =>
        entry.use match
          case CameraUse.FixedLens               => false
          case CameraUse.Interchangeable(lenses) => lenses.exists(_.value === lens.id.value)
      preservesSelections(updated, selections = selected)

    private def saveCamera(camera: Camera) =
      gear.updateCamera(camera).map:
        case GearRepository.CameraUpdateResult.Updated   => CameraUpdateResult.Updated
        case GearRepository.CameraUpdateResult.NotFound  => CameraUpdateResult.NotFound
        case GearRepository.CameraUpdateResult.Conflict  => CameraUpdateResult.Conflict
        case GearRepository.CameraUpdateResult.Failed    => CameraUpdateResult.Failed
        case GearRepository.CameraUpdateResult.Uncertain => CameraUpdateResult.Uncertain

    private def saveLens(lens: Lens) =
      gear.updateLens(lens).map:
        case GearRepository.LensUpdateResult.Updated   => LensUpdateResult.Updated
        case GearRepository.LensUpdateResult.NotFound  => LensUpdateResult.NotFound
        case GearRepository.LensUpdateResult.Conflict  => LensUpdateResult.Conflict
        case GearRepository.LensUpdateResult.Failed    => LensUpdateResult.Failed
        case GearRepository.LensUpdateResult.Uncertain => LensUpdateResult.Uncertain

    private def preservesSelections(catalog: GearCatalog, selections: Vector[CameraSelection]) =
      selections.forall(entry => catalog.validateSelection(Vector(entry)).isRight)

    private def readFoundCatalog =
      gear.readCatalog.map:
        case GearRepository.CatalogReadResult.Found(catalog) => catalog.some
        case GearRepository.CatalogReadResult.Failed         => none[GearCatalog]

    private def readSavedSelections =
      Transaction[Db, F].run(chapters.readSelections).map:
        case ChapterRepository.SelectionsReadResult.Found(saved) => saved.some
        case ChapterRepository.SelectionsReadResult.Failed       => none[Vector[ChapterGearSelection]]
      .handleErrorWith: error =>
        Logger[F].error(error)("Saved chapter selections read failed").as(none[Vector[ChapterGearSelection]])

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
