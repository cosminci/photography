package photography.usecases.gear

import cats.data.{NonEmptyList, NonEmptyVector}
import cats.effect.std.Mutex
import cats.effect.testkit.TestControl
import cats.effect.{Deferred, IO, Ref}
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.capabilities.{IdGenerator, Transaction}
import photography.domain.album.*
import photography.domain.gear.*
import photography.ports.chapter.ChapterRepository
import photography.ports.gear.GearRepository
import photography.usecases.gear.GearManager.*

import java.util.UUID
import scala.concurrent.duration.*

final class GearManagerComponentTest extends CatsEffectSuite:
  private given Logger[IO] = Slf4jLogger.getLogger[IO]
  private val camera       = Camera(
    CameraId(new UUID(0L, 1L)),
    code = "camera",
    friendlyName = "Camera",
    CameraKind.InterchangeableLens(mount = LensMount.SonyE, sensor = SensorFormat.ApsC)
  )
  private val second   = camera.copy(id = CameraId(new UUID(0L, 2L)), code = "second")
  private val fixed    = camera.copy(id = CameraId(new UUID(0L, 3L)), code = "fixed", kind = CameraKind.FixedLens)
  private val lens     = Lens(LensId(new UUID(0L, 4L)), code = "lens", friendlyName = "Lens", mount = LensMount.SonyE, coverage = SensorFormat.ApsC)
  private val chapter  = ChapterId(new UUID(0L, 5L))
  private val selected = CameraSelection(camera.id, CameraUse.Interchangeable(lenses = NonEmptyVector.one(lens.id)))
  private val unrelatedLens = lens.copy(id = LensId(new UUID(0L, 7L)), code = "unrelated", mount = LensMount.NikonZ)
  private val catalog       = GearCatalog(cameras = Vector(camera, second, fixed), lenses = Vector(lens, unrelatedLens))
  private val saved         = Vector(ChapterGearSelection(chapter, selection = Vector(selected)))

  test("should protect real saved camera selections rather than all possible catalog combinations"):
    val fullFrame    = camera.copy(kind = CameraKind.InterchangeableLens(mount = LensMount.SonyE, sensor = SensorFormat.FullFrame))
    val nikon        = camera.copy(kind = CameraKind.InterchangeableLens(mount = LensMount.NikonZ, sensor = SensorFormat.ApsC))
    val fixedUse     = Vector(ChapterGearSelection(chapter, selection = Vector(CameraSelection(camera.id, CameraUse.FixedLens))))
    val mixedCatalog = catalog.copy(lenses = Vector(lens, unrelatedLens.copy(mount = LensMount.SonyE, coverage = SensorFormat.FullFrame)))
    val mixedUse     = selected.copy(use = CameraUse.Interchangeable(lenses = NonEmptyVector.of(unrelatedLens.id, lens.id)))
    val mixedSaved   = Vector(ChapterGearSelection(chapter, selection = Vector(mixedUse)))
    val cases        = Vector(
      (camera, catalog, saved, true),
      (fullFrame, catalog, saved, false),
      (fullFrame, mixedCatalog, mixedSaved, false),
      (fullFrame, catalog.copy(lenses = Vector(lens.copy(coverage = SensorFormat.FullFrame))), saved, true),
      (nikon, catalog, saved, false),
      (camera.copy(kind = CameraKind.FixedLens), catalog, saved, false),
      (camera.copy(kind = CameraKind.FixedLens), catalog, fixedUse, true),
      (camera, catalog, fixedUse, false),
      (fullFrame, catalog, Vector.empty[ChapterGearSelection], true),
      (camera, catalog, saved :+ ChapterGearSelection(ChapterId(new UUID(0L, 6L)), selection = Vector(selected)), true)
    )

    cases.traverse_ { case (candidate, current, selections, allowed) =>
      val refs     = Refs()
      val expected = if allowed then CameraUpdateResult.Updated else CameraUpdateResult.InvalidatesSelection

      val catalogRead    = GearRepository.CatalogReadResult.Found(current).pure[IO]
      val selectionsRead = ChapterRepository.SelectionsReadResult.Found(selections)

      for
        manager       <- buildManager(refs, selections = selectionsRead, gear = GearReplies(catalogRead = catalogRead))
        result        <- manager.updateCamera(candidate)
        cameraUpdates <- refs.cameraUpdates.get
      yield
        assertEquals(result, expected)
        assertEquals(cameraUpdates, if allowed then Vector(candidate) else Vector.empty[Camera])
    }

  test("should protect a lens shared across saved bodies but allow edits incompatible with unused bodies"):
    val fullFrame = second.copy(kind = CameraKind.InterchangeableLens(mount = LensMount.SonyE, sensor = SensorFormat.FullFrame))
    val current   = catalog.copy(cameras = Vector(camera, fullFrame, fixed), lenses = Vector(lens.copy(coverage = SensorFormat.FullFrame)))
    val shared    = Vector(ChapterGearSelection(chapter, selection = Vector(selected, selected.copy(camera = second.id))))
    val cases     = Vector(
      (lens.copy(coverage = SensorFormat.FullFrame), shared, true),
      (lens, shared, false),
      (lens.copy(mount = LensMount.NikonZ), shared, false),
      (lens, saved, true),
      (lens, saved :+ ChapterGearSelection(ChapterId(new UUID(0L, 8L)), selection = Vector(CameraSelection(fixed.id, CameraUse.FixedLens))), true),
      (lens.copy(mount = LensMount.NikonZ), Vector.empty[ChapterGearSelection], true)
    )

    cases.traverse_ { case (candidate, selections, allowed) =>
      val refs     = Refs()
      val expected = if allowed then LensUpdateResult.Updated else LensUpdateResult.InvalidatesSelection

      val catalogRead    = GearRepository.CatalogReadResult.Found(current).pure[IO]
      val selectionsRead = ChapterRepository.SelectionsReadResult.Found(selections)

      for
        manager     <- buildManager(refs, selections = selectionsRead, gear = GearReplies(catalogRead = catalogRead))
        result      <- manager.updateLens(candidate)
        lensUpdates <- refs.lensUpdates.get
      yield
        assertEquals(result, expected)
        assertEquals(lensUpdates, if allowed then Vector(candidate) else Vector.empty[Lens])
    }

  test("should distinguish missing catalog targets, failed catalogs and failed saved-selection reads without writes"):
    import CameraUpdateResult.{Failed as CameraFailed, NotFound as CameraNotFound}
    import LensUpdateResult.{Failed as LensFailed, NotFound as LensNotFound}

    val emptyCatalog     = GearCatalog(cameras = Vector.empty[Camera], lenses = Vector.empty[Lens])
    val emptyCatalogRead = GearRepository.CatalogReadResult.Found(emptyCatalog)
    val savedSelections  = ChapterRepository.SelectionsReadResult.Found(saved)
    val failedCatalog    = GearRepository.CatalogReadResult.Failed
    val failedSelections = ChapterRepository.SelectionsReadResult.Failed
    val catalogRead      = GearRepository.CatalogReadResult.Found(catalog)
    val cases            = Vector(
      (catalog = emptyCatalogRead, selections = savedSelections, camera = CameraNotFound, lens = LensNotFound),
      (catalog = failedCatalog, selections = savedSelections, camera = CameraFailed, lens = LensFailed),
      (catalog = catalogRead, selections = failedSelections, camera = CameraFailed, lens = LensFailed)
    )

    cases.traverse_ { case (current, selections, expectedCamera, expectedLens) =>
      val refs = Refs()

      for
        manager       <- buildManager(refs, selections = selections, gear = GearReplies(catalogRead = current.pure[IO]))
        cameraResult  <- manager.updateCamera(camera)
        lensResult    <- manager.updateLens(lens)
        cameraUpdates <- refs.cameraUpdates.get
        lensUpdates   <- refs.lensUpdates.get
      yield
        assertEquals(cameraResult, expectedCamera)
        assertEquals(lensResult, expectedLens)
        assertEquals(cameraUpdates, Vector.empty[Camera])
        assertEquals(lensUpdates, Vector.empty[Lens])
    }

  test("should create cameras and lenses with generated identity and preserve every persistence outcome"):
    val cameras = Vector(
      GearRepository.CameraCreateResult.Created   -> CameraCreateResult.Created(camera),
      GearRepository.CameraCreateResult.Conflict  -> CameraCreateResult.Conflict,
      GearRepository.CameraCreateResult.Failed    -> CameraCreateResult.Failed,
      GearRepository.CameraCreateResult.Uncertain -> CameraCreateResult.Uncertain
    )
    val lenses = Vector(
      GearRepository.LensCreateResult.Created   -> LensCreateResult.Created(lens),
      GearRepository.LensCreateResult.Conflict  -> LensCreateResult.Conflict,
      GearRepository.LensCreateResult.Failed    -> LensCreateResult.Failed,
      GearRepository.LensCreateResult.Uncertain -> LensCreateResult.Uncertain
    )

    cameras.traverse_ { case (response, expected) =>
      val refs = Refs()
      for
        manager         <- buildManager(refs, gear = GearReplies(cameras = CameraReplies(create = response)))
        result          <- manager.createCamera(camera.code, camera.friendlyName, camera.kind)
        cameraCreations <- refs.cameraCreations.get
      yield
        assertEquals(result, expected)
        assertEquals(cameraCreations, Vector(camera))
    } >> lenses.traverse_ { case (response, expected) =>
      val refs = Refs()
      for
        manager       <- buildManager(refs, generatedId = lens.id.value, gear = GearReplies(lenses = LensReplies(create = response)))
        result        <- manager.createLens(lens.code, lens.friendlyName, lens.mount, lens.coverage)
        lensCreations <- refs.lensCreations.get
      yield
        assertEquals(result, expected)
        assertEquals(lensCreations, Vector(lens))
    }

  test("should expose all camera and lens update outcomes without repeating writes"):
    val cameras = Vector(
      GearRepository.CameraUpdateResult.Updated   -> CameraUpdateResult.Updated,
      GearRepository.CameraUpdateResult.NotFound  -> CameraUpdateResult.NotFound,
      GearRepository.CameraUpdateResult.Conflict  -> CameraUpdateResult.Conflict,
      GearRepository.CameraUpdateResult.Failed    -> CameraUpdateResult.Failed,
      GearRepository.CameraUpdateResult.Uncertain -> CameraUpdateResult.Uncertain
    )
    val lenses = Vector(
      GearRepository.LensUpdateResult.Updated   -> LensUpdateResult.Updated,
      GearRepository.LensUpdateResult.NotFound  -> LensUpdateResult.NotFound,
      GearRepository.LensUpdateResult.Conflict  -> LensUpdateResult.Conflict,
      GearRepository.LensUpdateResult.Failed    -> LensUpdateResult.Failed,
      GearRepository.LensUpdateResult.Uncertain -> LensUpdateResult.Uncertain
    )

    cameras.traverse_ { case (response, expected) =>
      val refs = Refs()
      for
        manager       <- buildManager(refs, gear = GearReplies(cameras = CameraReplies(update = response)))
        result        <- manager.updateCamera(camera)
        cameraUpdates <- refs.cameraUpdates.get
      yield
        assertEquals(result, expected)
        assertEquals(cameraUpdates, Vector(camera))
    } >> lenses.traverse_ { case (response, expected) =>
      val refs = Refs()
      for
        manager     <- buildManager(refs, gear = GearReplies(lenses = LensReplies(update = response)))
        result      <- manager.updateLens(lens)
        lensUpdates <- refs.lensUpdates.get
      yield
        assertEquals(result, expected)
        assertEquals(lensUpdates, Vector(lens))
    }

  test("should preserve independent deletion outcomes including actual database references"):
    val cameras = Vector(
      GearRepository.CameraDeleteResult.Deleted   -> CameraDeleteResult.Deleted,
      GearRepository.CameraDeleteResult.NotFound  -> CameraDeleteResult.NotFound,
      GearRepository.CameraDeleteResult.Used      -> CameraDeleteResult.Used,
      GearRepository.CameraDeleteResult.Failed    -> CameraDeleteResult.Failed,
      GearRepository.CameraDeleteResult.Uncertain -> CameraDeleteResult.Uncertain
    )
    val lenses = Vector(
      GearRepository.LensDeleteResult.Deleted   -> LensDeleteResult.Deleted,
      GearRepository.LensDeleteResult.NotFound  -> LensDeleteResult.NotFound,
      GearRepository.LensDeleteResult.Used      -> LensDeleteResult.Used,
      GearRepository.LensDeleteResult.Failed    -> LensDeleteResult.Failed,
      GearRepository.LensDeleteResult.Uncertain -> LensDeleteResult.Uncertain
    )

    cameras.traverse_ { case (response, expected) =>
      val refs = Refs()
      for
        manager <- buildManager(refs, gear = GearReplies(cameras = CameraReplies(delete = response)))
        result  <- manager.deleteCamera(camera.id)
        writes  <- refs.deletedCameras.get
      yield
        assertEquals(result, expected)
        assertEquals(writes, Vector(camera.id))
    } >> lenses.traverse_ { case (response, expected) =>
      val refs = Refs()
      for
        manager <- buildManager(refs, gear = GearReplies(lenses = LensReplies(delete = response)))
        result  <- manager.deleteLens(lens.id)
        writes  <- refs.deletedLenses.get
      yield
        assertEquals(result, expected)
        assertEquals(writes, Vector(lens.id))
    }

  test("should return current catalog and explicit read failure"):
    val cases = Vector(
      GearRepository.CatalogReadResult.Found(catalog) -> CatalogResult.Found(catalog),
      GearRepository.CatalogReadResult.Failed         -> CatalogResult.Failed
    )

    cases.traverse_ { case (response, expected) =>
      buildManager(Refs(), gear = GearReplies(catalogRead = response.pure[IO])).flatMap(_.readCatalog).map(assertEquals(_, expected))
    }

  test("should keep waiting mutations cancelable and finish an acquired catalog decision before cancellation"):
    val mutations = Vector[GearManager[IO] => IO[Unit]](
      _.updateCamera(camera).void,
      _.deleteCamera(camera.id).void,
      _.updateLens(lens).void,
      _.deleteLens(lens.id).void
    )

    mutations.traverse_ { mutate =>
      TestControl.executeEmbed:
        val refs         = Refs()
        val catalogFound = GearRepository.CatalogReadResult.Found(catalog)
        for
          reading       <- Deferred[IO, Unit]
          release       <- Deferred[IO, GearRepository.CatalogReadResult]
          manager       <- buildManager(refs, gear = GearReplies(catalogRead = reading.complete(()) >> release.get))
          pending       <- manager.updateCamera(camera).start
          _             <- reading.get
          waiting       <- mutate(manager).start
          _             <- IO.sleep(1.millis)
          _             <- waiting.cancel
          cancelling    <- pending.cancel.start
          before        <- refs.cameraUpdates.get
          _             <- release.complete(catalogFound)
          _             <- pending.join
          _             <- cancelling.joinWithNever
          after         <- refs.cameraUpdates.get
          cameraDeletes <- refs.deletedCameras.get
          lenses        <- refs.lensUpdates.get
          lensDeletes   <- refs.deletedLenses.get
        yield
          assertEquals(before, Vector.empty[Camera])
          assertEquals(after, Vector(camera))
          assertEquals(cameraDeletes, Vector.empty[CameraId])
          assertEquals(lenses, Vector.empty[Lens])
          assertEquals(lensDeletes, Vector.empty[LensId])
    }

  test("should fail protected catalog edits before writes when saved selection transaction acquisition fails"):
    val refs    = Refs()
    val failure = new IllegalStateException("Selection acquisition failed")

    for
      manager      <- buildManager(refs, transact = [A] => (_: IO[A]) => failure.raiseError[IO, A])
      cameraResult <- manager.updateCamera(camera)
      lensResult   <- manager.updateLens(lens)
      cameras      <- refs.cameraUpdates.get
      lenses       <- refs.lensUpdates.get
    yield
      assertEquals(cameraResult, CameraUpdateResult.Failed)
      assertEquals(lensResult, LensUpdateResult.Failed)
      assertEquals(cameras, Vector.empty[Camera])
      assertEquals(lenses, Vector.empty[Lens])

  final private case class Refs():
    val cameraCreations: Ref[IO, Vector[Camera]]  = Ref.unsafe(Vector.empty)
    val cameraUpdates: Ref[IO, Vector[Camera]]    = Ref.unsafe(Vector.empty)
    val lensCreations: Ref[IO, Vector[Lens]]      = Ref.unsafe(Vector.empty)
    val lensUpdates: Ref[IO, Vector[Lens]]        = Ref.unsafe(Vector.empty)
    val deletedCameras: Ref[IO, Vector[CameraId]] = Ref.unsafe(Vector.empty)
    val deletedLenses: Ref[IO, Vector[LensId]]    = Ref.unsafe(Vector.empty)

  private def buildManager(
      refs: Refs,
      generatedId: UUID = camera.id.value,
      gear: GearReplies = GearReplies(),
      selections: ChapterRepository.SelectionsReadResult = ChapterRepository.SelectionsReadResult.Found(saved),
      transact: [A] => IO[A] => IO[A] = [A] => (program: IO[A]) => program
  ) =
    given Transaction[IO, IO] with
      override def run[A](program: IO[A]): IO[A]     = transact[A](program)
      override def resolve[A](program: IO[A]): IO[A] = failUnexpected
    given IdGenerator[IO] with
      override def generateId: IO[UUID] = generatedId.pure[IO]
    val repository = new GearRepository[IO]:
      override def createCamera(value: Camera): IO[GearRepository.CameraCreateResult] =
        refs.cameraCreations.update(_ :+ value).as(gear.cameras.create)
      override def updateCamera(value: Camera): IO[GearRepository.CameraUpdateResult] = refs.cameraUpdates.update(_ :+ value).as(gear.cameras.update)
      override def deleteCamera(id: CameraId): IO[GearRepository.CameraDeleteResult]  = refs.deletedCameras.update(_ :+ id).as(gear.cameras.delete)
      override def createLens(value: Lens): IO[GearRepository.LensCreateResult]       = refs.lensCreations.update(_ :+ value).as(gear.lenses.create)
      override def updateLens(value: Lens): IO[GearRepository.LensUpdateResult]       = refs.lensUpdates.update(_ :+ value).as(gear.lenses.update)
      override def deleteLens(id: LensId): IO[GearRepository.LensDeleteResult]        = refs.deletedLenses.update(_ :+ id).as(gear.lenses.delete)
      override def readCatalog: IO[GearRepository.CatalogReadResult]                  = gear.catalogRead
    val chapters = new ChapterRepository[IO]:
      override def readSelections: IO[ChapterRepository.SelectionsReadResult]                                                  = selections.pure[IO]
      override def readGear(album: AlbumId, id: ChapterId): IO[ChapterRepository.GearReadResult]                               = failUnexpected
      override def replaceGear(album: AlbumId, id: ChapterId, selection: GearSelection): IO[ChapterRepository.GearWriteResult] = failUnexpected
      override def saveDescription(album: AlbumId, id: ChapterId, text: String): IO[ChapterRepository.SaveDescriptionResult]   = failUnexpected
      override def findSource(id: ChapterId): IO[ChapterRepository.SourceResult]                                               = failUnexpected
      override def create(album: AlbumId, value: ChapterRepository.NewChapter, order: NonEmptyList[ChapterId]): IO[ChapterRepository.CreateResult] =
        failUnexpected
      override def update(command: ChapterRepository.Update): IO[ChapterRepository.UpdateResult] = failUnexpected
    Mutex[IO].map { mutex =>
      given Mutex[IO] = mutex
      GearManager.make(repository, chapters)
    }

  final private case class GearReplies(
      catalogRead: IO[GearRepository.CatalogReadResult] = GearRepository.CatalogReadResult.Found(catalog).pure[IO],
      cameras: CameraReplies = CameraReplies(),
      lenses: LensReplies = LensReplies()
  )
  final private case class CameraReplies(
      create: GearRepository.CameraCreateResult = GearRepository.CameraCreateResult.Created,
      update: GearRepository.CameraUpdateResult = GearRepository.CameraUpdateResult.Updated,
      delete: GearRepository.CameraDeleteResult = GearRepository.CameraDeleteResult.Deleted
  )
  final private case class LensReplies(
      create: GearRepository.LensCreateResult = GearRepository.LensCreateResult.Created,
      update: GearRepository.LensUpdateResult = GearRepository.LensUpdateResult.Updated,
      delete: GearRepository.LensDeleteResult = GearRepository.LensDeleteResult.Deleted
  )

  private def failUnexpected[A]: IO[A] = new AssertionError("Unexpected chapter operation").raiseError[IO, A]
