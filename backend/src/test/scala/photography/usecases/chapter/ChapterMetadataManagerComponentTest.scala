package photography.usecases.chapter
import cats.data.NonEmptyList
import cats.effect.*
import cats.effect.std.Mutex
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import io.github.iltotore.iron.*
import munit.CatsEffectSuite
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.capabilities.{IdGenerator, Transaction}
import photography.domain.album.*
import photography.domain.layout.*
import photography.ports.chapter.ChapterRepository
import photography.ports.photo.PhotoRepository
import photography.usecases.chapter.ChapterMetadataManager.*
import photography.usecases.chapter.ChapterPlanner.UpdateState
import photography.usecases.photo.ChapterPhotoImporter
import photography.usecases.photo.ChapterPhotoImporter.{ExecutionOutcome, Request, Scheduling}

import java.time.LocalDate
import java.util.UUID
import scala.concurrent.duration.*

final class ChapterMetadataManagerComponentTest extends CatsEffectSuite:
  private val albumId   = AlbumId(buildUuid(index = 1))
  private val chapterId = ChapterId(buildUuid(index = 20))

  test("should commit the complete creation plan before preparing or launching the import"):
    val refs  = Refs()
    val order = NonEmptyList.of(newChapter.id, chapterId)
    val plan  = PlannerReplies(creation = ChapterPlanner.CreationResult.Planned(newChapter, order).pure[IO])
    val save  = (refs.preparations.get, refs.launches.get).mapN { (prepared, launched) =>
      assertEquals(prepared, Vector.empty)
      assertEquals(launched, Vector.empty)
    }.as(ChapterRepository.CreateResult.Saved)

    TestControl.executeEmbed:
      for
        manager   <- buildManager(refs, ChapterReplies(creation = save), plan)
        result    <- manager.create(albumId, newDetails)
        creations <- refs.creations.get
        launches  <- refs.launches.get
      yield
        assertEquals(result, CreateResult.Created(newChapter.id, Scheduling.Queued))
        assertEquals(creations, Vector((album = albumId, chapter = newChapter, order = order)))
        assertEquals(launches, Vector(Request(albumId, newChapter.id, newChapter.details.sourceFolder, generation = BigInt(0))))

  private lazy val newChapter =
    val box     = SlotBox(x = 0.0, y = 0.0, width = 100.0, height = 100.0)
    val opening = Spread.ChapterStart(
      SpreadId(buildUuid(index = 11)),
      SpreadTemplateId(buildUuid(index = 4)),
      photoSlots = Vector.empty[SpreadSlot.Photo],
      SpreadSlot.Text(TextSpreadSlotId(buildUuid(index = 13)), box),
      placements = Vector.empty[SpreadPlacement]
    )
    val saved = ChapterRepository.Details(name = "Kyoto", countries, period, sourceFolder = "/photos/new")
    ChapterRepository.NewChapter(ChapterId(buildUuid(index = 10)), saved, opening)
  private lazy val newDetails = details.copy(name = newChapter.details.name, sourceFolder = newChapter.details.sourceFolder)

  test("should persist the planner's resolved edit and order with the requested countries and source"):
    val refs       = Refs()
    val countryIds = NonEmptyList.one(countries.head)
    val resolved   = VisitPeriod(firstDay = LocalDate.of(2026, 1, 1), days = 365)
    val order      = NonEmptyList.of(chapterId, newChapter.id)
    val plan       = ChapterPlanner.UpdateResult.Planned(updatePlan.copy(period = resolved, order = order))
    val expected   = ChapterRepository.Update(
      albumId,
      chapterId,
      ChapterRepository.Details(details.name, countryIds, resolved, savedSource),
      order
    )

    for
      manager <- buildManager(refs, planner = PlannerReplies(update = plan))
      result  <- manager.update(albumId, chapterId, details.copy(countries = countryIds, period = Period.AlbumYear))
      updates <- refs.updates.get
    yield
      assertEquals(result, UpdateResult.Updated(Scheduling.NotRequested))
      assertEquals(updates, Vector(expected))

  private lazy val savedSource: PhotoSource = "/photos/capitals"
  private lazy val period                   = VisitPeriod(firstDay = LocalDate.of(2026, 5, 1), days = 2)
  private lazy val countries                = NonEmptyList.of(CountryId(buildUuid(index = 21)), CountryId(buildUuid(index = 22)))
  private lazy val details                  = Details(name = "Asian capitals", countries, Period.Dates(period), savedSource)
  private lazy val updatePlan               = ChapterPlanner.UpdatePlan(savedSource, period, order = NonEmptyList.one(chapterId))
  private def plannedUpdate(name: DestinationName, source: PhotoSource) =
    ChapterRepository.Update(albumId, chapterId, ChapterRepository.Details(name, countries, period, source), updatePlan.order)

  test("should retire photos with the chapter update and dispatch only committed source-change retirements"):
    val saved         = ChapterRepository.UpdateResult.Saved
    val applied       = PhotoRepository.WriteResult.Applied
    val unknown       = ChapterRepository.UpdateResult.UnknownCountries
    val writeFailed   = PhotoRepository.WriteResult.Failed
    val rejected      = UpdateResult.Rejected(ChapterConflict.UnknownCountries)
    val unchanged     = UpdateResult.Updated(Scheduling.NotRequested)
    val queued        = UpdateResult.Updated(Scheduling.Queued)
    val noRetirements = Vector.empty[PhotoWriteIntent.Retirement]
    val scenarios     = Vector(
      (source = savedSource, update = saved, write = applied, expected = unchanged, retired = noRetirements, launches = false),
      (source = changedSource, update = saved, write = applied, expected = queued, retired = Vector(retirement), launches = true),
      (source = changedSource, update = unknown, write = applied, expected = rejected, retired = noRetirements, launches = false),
      (source = changedSource, update = saved, write = writeFailed, expected = UpdateResult.Failed, retired = Vector(retirement), launches = false)
    )

    scenarios.traverse_ { case (source, update, write, expected, retirements, launches) =>
      val refs      = Refs()
      val attempted = plannedUpdate(details.name, source)
      val built     = buildManager(
        refs,
        ChapterReplies(update = update.pure[IO]),
        PlannerReplies(confirmations = Map(attempted -> ChapterPlanner.UpdateState.NotApplied(savedSource).pure[IO])),
        photos = PhotoReplies(PhotoRepository.ListResult.Listed(photos = Vector(photo)), retirement = write.pure[IO])
      )

      TestControl.executeEmbed:
        for
          manager    <- built
          result     <- manager.update(albumId, chapterId, details.copy(sourceFolder = source))
          dispatched <- refs.retirements.get
          prepared   <- refs.preparations.get
          retired    <- refs.retiredPhotos.get
        yield
          assertEquals(result, expected)
          assertEquals(dispatched, Vector((album = albumId, retirements = Vector(retirement))).filter(_ => launches))
          assertEquals(retired, retirements)
          assertEquals(prepared, Vector((album = albumId, chapter = chapterId, source = source)).filter(_ => launches))
    }

  private lazy val changedSource: PhotoSource = "/photos/changed"
  private lazy val photo                      =
    val metadata  = PhotoMetadata(hash = "source", maybeCapturedLocal = None, PhotoDimensions(width = 10, height = 10))
    val thumbnail =
      val thumbnailMetadataResult = ThumbnailMetadata.from(ThumbnailDimensions(width = 5, height = 5), ThumbnailQuality.Low, bytes = 1)
      Thumbnail(ThumbnailLocation(buildUuid(index = 90)), version = "v", thumbnailMetadataResult.fold(message => fail(message), identity))
    val original = OriginalPhotoLocation(savedSource, filename = "one.jpg")
    Photo(PhotoId(buildUuid(index = 91)), chapterId, OriginalPhoto(original, metadata), thumbnail, maybeCaption = None)
  private lazy val retirement = PhotoWriteIntent.Retirement(PhotoWriteIntentId(buildUuid(index = 10)), chapterId, photo.id, photo.thumbnail.location)

  test("should prevent concurrent creations from assigning the same source"):
    val refs     = Refs()
    val order    = NonEmptyList.one(newChapter.id)
    val assigned = Ref.unsafe[IO, Boolean](false)
    val expected = Set(CreateResult.Created(newChapter.id, Scheduling.Queued), CreateResult.Rejected(ChapterConflict.FolderAssigned))
    val plan     = assigned.get.flatMap: taken =>
      val result: ChapterPlanner.CreationResult =
        if taken then ChapterPlanner.CreationResult.Rejected(ChapterConflict.FolderAssigned)
        else ChapterPlanner.CreationResult.Planned(newChapter, order)
      IO.cede.as(result)

    TestControl.executeEmbed:
      val save = assigned.set(true).as(ChapterRepository.CreateResult.Saved)

      for
        manager   <- buildManager(refs, ChapterReplies(creation = save), PlannerReplies(creation = plan))
        results   <- (manager.create(albumId, newDetails), manager.create(albumId, newDetails)).parMapN((first, second) => Set(first, second))
        creations <- refs.creations.get
      yield
        assertEquals(results, expected)
        assertEquals(creations, Vector((albumId, newChapter, order)))

  test("should hand committed source retirement to application execution before honoring request cancellation"):
    Vector(false, true).traverse_ { cancelsAtCommit =>
      val refs   = Refs()
      val photos = PhotoReplies(PhotoRepository.ListResult.Listed(photos = Vector(photo)))

      def handingOffAt(entered: Deferred[IO, Unit], handedOff: Deferred[IO, Unit]) =
        val handoff = entered.complete(()) >> IO.sleep(1.second) >> handedOff.complete(()).void
        val update  = (if cancelsAtCommit then handoff else IO.unit).as(ChapterRepository.UpdateResult.Saved)
        val launch  = (if cancelsAtCommit then IO.unit else handoff).as(Scheduling.Queued)
        buildManager(refs, ChapterReplies(update = update), importer = ImporterReplies(scheduling = launch), photos = photos)

      TestControl.executeEmbed:
        for
          entered      <- Deferred[IO, Unit]
          handedOff    <- Deferred[IO, Unit]
          manager      <- handingOffAt(entered, handedOff)
          worker       <- manager.update(albumId, chapterId, details.copy(sourceFolder = changedSource)).flatTap(_ => IO.cede).start
          _            <- entered.get
          _            <- worker.cancel
          outcome      <- worker.join
          maybeHandoff <- handedOff.tryGet
          prepared     <- refs.preparations.get
          dispatched   <- refs.retirements.get
        yield
          assert(outcome.isCanceled)
          assertEquals(maybeHandoff, ().some)
          assertEquals(prepared, Vector((album = albumId, chapter = chapterId, source = changedSource)))
          assertEquals(dispatched, Vector((album = albumId, retirements = Vector(retirement))))
    }

  test("should resolve lost update acknowledgements and suspend old writes when the saved state is uncertain"):
    val error       = new IllegalStateException("Lost commit acknowledgement")
    val applied     = UpdateState.Applied.pure[IO]
    val unknown     = UpdateState.Unknown.pure[IO]
    val notApplied  = UpdateState.NotApplied(savedSource).pure[IO]
    val resolutions = Vector(
      (source = changedSource, confirmation = applied, expected = UpdateResult.Updated(Scheduling.Queued), suspends = false),
      (source = savedSource, confirmation = applied, expected = UpdateResult.Updated(Scheduling.NotRequested), suspends = false),
      (source = changedSource, confirmation = notApplied, expected = UpdateResult.Failed, suspends = false),
      (source = changedSource, confirmation = UpdateState.NotApplied("/photos/elsewhere").pure[IO], expected = UpdateResult.Failed, suspends = true),
      (source = changedSource, confirmation = unknown, expected = UpdateResult.Failed, suspends = true),
      (source = changedSource, confirmation = error.raiseError[IO, UpdateState], expected = UpdateResult.Failed, suspends = true),
      (source = savedSource, confirmation = unknown, expected = UpdateResult.Failed, suspends = false)
    )

    resolutions.traverse_ { case (source, confirmation, expected, suspends) =>
      val refs                  = Refs()
      val name: DestinationName = "Renamed"
      val update                = error.raiseError[IO, ChapterRepository.UpdateResult]
      val attempted             = plannedUpdate(name, source)
      val launched              = PartialFunction.cond(expected) { case UpdateResult.Updated(Scheduling.Queued) => true }

      for
        manager   <- buildManager(refs, ChapterReplies(update = update), PlannerReplies(confirmations = Map(attempted -> confirmation)))
        result    <- manager.update(albumId, chapterId, details.copy(name = name, sourceFolder = source))
        suspended <- refs.suspensions.get
        prepared  <- refs.preparations.get
      yield
        assertEquals(result, expected)
        assertEquals(suspended, if suspends then Vector(chapterId) else Vector.empty[ChapterId])
        assertEquals(prepared, Vector((album = albumId, chapter = chapterId, source = source)).filter(_ => launched))
    }

  test("should report rejected and unavailable creations without preparing an import"):
    val error            = new IllegalStateException("Write failed")
    val conflict         = ChapterConflict.FolderAssigned
    val unknownCountries = CreateResult.Rejected(ChapterConflict.UnknownCountries)
    val saved            = ChapterRepository.CreateResult.Saved.pure[IO]
    val order            = NonEmptyList.one(newChapter.id)
    val planned          = ChapterPlanner.CreationResult.Planned(newChapter, order)
    val scenarios        = Vector(
      (plan = ChapterPlanner.CreationResult.Rejected(conflict), write = saved, expected = CreateResult.Rejected(conflict), persists = false),
      (plan = ChapterPlanner.CreationResult.AlbumNotFound, write = saved, expected = CreateResult.AlbumNotFound, persists = false),
      (plan = ChapterPlanner.CreationResult.Failed, write = saved, expected = CreateResult.Failed, persists = false),
      (plan = planned, write = ChapterRepository.CreateResult.AlbumNotFound.pure[IO], expected = CreateResult.AlbumNotFound, persists = true),
      (plan = planned, write = ChapterRepository.CreateResult.Failed.pure[IO], expected = CreateResult.Failed, persists = true),
      (plan = planned, write = ChapterRepository.CreateResult.UnknownCountries.pure[IO], expected = unknownCountries, persists = true),
      (plan = planned, write = error.raiseError[IO, ChapterRepository.CreateResult], expected = CreateResult.Failed, persists = true)
    )

    scenarios.traverse_ { case (plan, write, expected, persists) =>
      val refs = Refs()

      for
        manager      <- buildManager(refs, ChapterReplies(creation = write), PlannerReplies(creation = plan.pure[IO]))
        result       <- manager.create(albumId, newDetails)
        creations    <- refs.creations.get
        preparations <- refs.preparations.get
        launches     <- refs.launches.get
      yield
        assertEquals(result, expected)
        assertEquals(creations, Vector((album = albumId, chapter = newChapter, order = order)).filter(_ => persists))
        assertEquals(preparations, Vector.empty)
        assertEquals(launches, Vector.empty)
    }

  test("should report rejected and unavailable updates without preparing an import"):
    val conflict         = ChapterConflict.FolderAssigned
    val unknownCountries = UpdateResult.Rejected(ChapterConflict.UnknownCountries)
    val saved            = ChapterRepository.UpdateResult.Saved.pure[IO]
    val planned          = ChapterPlanner.UpdateResult.Planned(updatePlan)
    val attempted        = ChapterRepository.Update(albumId, chapterId, newChapter.details, updatePlan.order)
    val scenarios        = Vector(
      (plan = ChapterPlanner.UpdateResult.Rejected(conflict), write = saved, expected = UpdateResult.Rejected(conflict), persists = false),
      (plan = ChapterPlanner.UpdateResult.ChapterNotFound, write = saved, expected = UpdateResult.ChapterNotFound, persists = false),
      (plan = ChapterPlanner.UpdateResult.AlbumNotFound, write = saved, expected = UpdateResult.AlbumNotFound, persists = false),
      (plan = ChapterPlanner.UpdateResult.Failed, write = saved, expected = UpdateResult.Failed, persists = false),
      (plan = planned, write = ChapterRepository.UpdateResult.ChapterNotFound.pure[IO], expected = UpdateResult.ChapterNotFound, persists = true),
      (plan = planned, write = ChapterRepository.UpdateResult.AlbumNotFound.pure[IO], expected = UpdateResult.AlbumNotFound, persists = true),
      (plan = planned, write = ChapterRepository.UpdateResult.Failed.pure[IO], expected = UpdateResult.Failed, persists = true),
      (plan = planned, write = ChapterRepository.UpdateResult.UnknownCountries.pure[IO], expected = unknownCountries, persists = true)
    )

    scenarios.traverse_ { case (plan, write, expected, persists) =>
      val refs = Refs()

      for
        manager      <- buildManager(refs, ChapterReplies(update = write), PlannerReplies(update = plan))
        result       <- manager.update(albumId, chapterId, newDetails)
        updates      <- refs.updates.get
        preparations <- refs.preparations.get
        launches     <- refs.launches.get
      yield
        assertEquals(result, expected)
        assertEquals(updates, Vector(attempted).filter(_ => persists))
        assertEquals(preparations, Vector.empty)
        assertEquals(launches, Vector.empty)
    }

  test("should stop a source-change update before persistence when photo listing fails"):
    val refs = Refs()

    for
      manager <- buildManager(refs, photos = PhotoReplies(PhotoRepository.ListResult.Failed))
      result  <- manager.update(albumId, chapterId, details.copy(sourceFolder = changedSource))
      updates <- refs.updates.get
    yield
      assertEquals(result, UpdateResult.Failed)
      assertEquals(updates, Vector.empty)

  test("should preserve saved creation when launch fails and resolve Refresh from the saved source"):
    val error    = new RuntimeException("scheduling failed")
    val failures = Vector(
      ImporterReplies(scheduling = Scheduling.Failed.pure[IO]),
      ImporterReplies(scheduling = error.raiseError[IO, Scheduling]),
      ImporterReplies(preparation = error.raiseError[IO, Unit]),
      ImporterReplies(dispatch = error.raiseError[IO, Unit])
    )

    val noRetirements        = (album = albumId, retirements = Vector.empty[PhotoWriteIntent.Retirement])
    val expectedRetirements  = Vector(noRetirements, noRetirements, (album = albumId, retirements = Vector(retirement)))
    val expectedPreparations = Vector(
      (album = albumId, chapter = newChapter.id, source = newChapter.details.sourceFolder),
      (album = albumId, chapter = chapterId, source = savedSource),
      (album = albumId, chapter = chapterId, source = changedSource)
    )

    failures.traverse_ { importer =>
      val refs   = Refs()
      val photos = PhotoReplies(PhotoRepository.ListResult.Listed(photos = Vector(photo)))
      val built  = buildManager(refs, importer = importer, photos = photos)

      for
        manager       <- built
        createResult  <- manager.create(albumId, newDetails)
        refreshResult <- manager.refresh(chapterId)
        updateResult  <- manager.update(albumId, chapterId, details.copy(sourceFolder = changedSource))
        preparations  <- refs.preparations.get
        retirements   <- refs.retirements.get
      yield
        assertEquals(createResult, CreateResult.Created(newChapter.id, Scheduling.Failed))
        assertEquals(refreshResult, RefreshResult.Scheduled(Scheduling.Failed))
        assertEquals(updateResult, UpdateResult.Updated(Scheduling.Failed))
        assertEquals(retirements, expectedRetirements)
        assertEquals(preparations, expectedPreparations)
    }

  test("should launch refresh from the saved source after releasing coordination and report missing or unavailable sources"):
    val saved = ChapterRepository.SourceResult.Found(albumId, savedSource)
    Vector(
      (source = saved, expected = RefreshResult.Scheduled(Scheduling.Queued), launches = true),
      (source = ChapterRepository.SourceResult.ChapterNotFound, expected = RefreshResult.ChapterNotFound, launches = false),
      (source = ChapterRepository.SourceResult.Failed, expected = RefreshResult.Failed, launches = false)
    ).traverse_ { case (source, expected, launches) =>
      val refs = Refs()

      TestControl.executeEmbed:
        for
          manager  <- buildManager(refs, ChapterReplies(source = source))
          result   <- manager.refresh(chapterId)
          launched <- refs.launches.get
        yield
          assertEquals(result, expected)
          assertEquals(launched, Vector(Request(albumId, chapterId, savedSource, generation = BigInt(0))).filter(_ => launches))
    }

  test("should save the exact description without holding coordination and report each write outcome"):
    val failure = new IllegalStateException("Description write rejected")
    val cases   = Vector(
      (text = "日本\nVacanță", reply = ChapterRepository.SaveDescriptionResult.Saved.pure[IO], expected = SaveDescriptionResult.Saved),
      (text = "", reply = ChapterRepository.SaveDescriptionResult.AlbumNotFound.pure[IO], expected = SaveDescriptionResult.AlbumNotFound),
      (text = " ", reply = ChapterRepository.SaveDescriptionResult.ChapterNotFound.pure[IO], expected = SaveDescriptionResult.ChapterNotFound),
      (text = "Kept", reply = ChapterRepository.SaveDescriptionResult.Failed(failure).pure[IO], expected = SaveDescriptionResult.Failed),
      (text = "Saved?", reply = ChapterRepository.SaveDescriptionResult.Uncertain.pure[IO], expected = SaveDescriptionResult.Uncertain),
      (text = "Lost?", reply = failure.raiseError[IO, ChapterRepository.SaveDescriptionResult], expected = SaveDescriptionResult.Uncertain)
    )

    cases.traverse_ { case (text, reply, expected) =>
      val refs = Refs()

      TestControl.executeEmbed:
        for
          manager <- buildManager(refs, ChapterReplies(description = reply))
          result  <- manager.saveDescription(albumId, chapterId, text = text)
          saves   <- refs.descriptions.get
        yield
          assertEquals(result, expected)
          assertEquals(saves, Vector((album = albumId, chapter = chapterId, text = text)))
    }

  test("should finish the description transaction handoff before honoring cancellation"):
    def committingAt(entered: Deferred[IO, Unit], committed: Deferred[IO, Unit]) =
      val committing = entered.complete(()) >> IO.sleep(1.second) >> committed.complete(()).as(ChapterRepository.SaveDescriptionResult.Saved)
      buildManager(Refs(), ChapterReplies(description = committing))

    TestControl.executeEmbed:
      for
        entered     <- Deferred[IO, Unit]
        committed   <- Deferred[IO, Unit]
        manager     <- committingAt(entered, committed)
        worker      <- manager.saveDescription(albumId, chapterId, text = "Description").start
        _           <- entered.get
        _           <- worker.cancel
        maybeCommit <- committed.tryGet
      yield assertEquals(maybeCommit, ().some)

  private def buildUuid(index: Long) = new UUID(0L, index)

  final private case class Refs():
    val retirements: Ref[IO, Vector[(album: AlbumId, retirements: Vector[PhotoWriteIntent.Retirement])]]                    = Ref.unsafe(Vector.empty)
    val retiredPhotos: Ref[IO, Vector[PhotoWriteIntent.Retirement]]                                                         = Ref.unsafe(Vector.empty)
    val suspensions: Ref[IO, Vector[ChapterId]]                                                                             = Ref.unsafe(Vector.empty)
    val preparations: Ref[IO, Vector[(album: AlbumId, chapter: ChapterId, source: PhotoSource)]]                            = Ref.unsafe(Vector.empty)
    val launches: Ref[IO, Vector[Request]]                                                                                  = Ref.unsafe(Vector.empty)
    val creations: Ref[IO, Vector[(album: AlbumId, chapter: ChapterRepository.NewChapter, order: NonEmptyList[ChapterId])]] = Ref.unsafe(Vector.empty)

    val updates: Ref[IO, Vector[ChapterRepository.Update]]                                = Ref.unsafe(Vector.empty)
    val descriptions: Ref[IO, Vector[(album: AlbumId, chapter: ChapterId, text: String)]] = Ref.unsafe(Vector.empty)

  final private case class ChapterReplies(
      source: ChapterRepository.SourceResult = ChapterRepository.SourceResult.Found(albumId, savedSource),
      creation: IO[ChapterRepository.CreateResult] = ChapterRepository.CreateResult.Saved.pure[IO],
      update: IO[ChapterRepository.UpdateResult] = ChapterRepository.UpdateResult.Saved.pure[IO],
      description: IO[ChapterRepository.SaveDescriptionResult] = ChapterRepository.SaveDescriptionResult.Saved.pure[IO]
  )
  final private case class PlannerReplies(
      creation: IO[ChapterPlanner.CreationResult] = ChapterPlanner.CreationResult.Planned(newChapter, NonEmptyList.one(newChapter.id)).pure[IO],
      update: ChapterPlanner.UpdateResult = ChapterPlanner.UpdateResult.Planned(updatePlan),
      confirmations: Map[ChapterRepository.Update, IO[UpdateState]] = Map.empty[ChapterRepository.Update, IO[UpdateState]]
  )
  final private case class ImporterReplies(
      preparation: IO[Unit] = IO.unit,
      scheduling: IO[Scheduling] = Scheduling.Queued.pure[IO],
      dispatch: IO[Unit] = IO.unit
  )
  final private case class PhotoReplies(
      listing: PhotoRepository.ListResult = PhotoRepository.ListResult.Listed(photos = Vector.empty[Photo]),
      retirement: IO[PhotoRepository.WriteResult] = PhotoRepository.WriteResult.Applied.pure[IO]
  )

  private def buildManager(
      refs: Refs,
      chapters: ChapterReplies = ChapterReplies(),
      planner: PlannerReplies = PlannerReplies(),
      importer: ImporterReplies = ImporterReplies(),
      photos: PhotoReplies = PhotoReplies()
  ) = Mutex[IO].map: mutex =>
    given Mutex[IO]  = mutex
    given Logger[IO] = Slf4jLogger.getLogger[IO]
    given IdGenerator[IO] with
      override def generateId: IO[UUID] = buildUuid(index = 10L).pure[IO]
    val repository = new ChapterRepository.Metadata[IO]:
      override def saveDescription(parent: AlbumId, id: ChapterId, text: String): IO[ChapterRepository.SaveDescriptionResult] =
        val command = (album = parent, chapter = id, text = text)
        refs.descriptions.update(_ :+ command) >> mutex.lock.surround(chapters.description)
      override def findSource(id: ChapterId): IO[ChapterRepository.SourceResult] =
        if id.value === chapterId.value then chapters.source.pure[IO]
        else new AssertionError(s"Unexpected source lookup for ${id.value}").raiseError[IO, ChapterRepository.SourceResult]
      override def create(
          parent: AlbumId,
          chapter: ChapterRepository.NewChapter,
          order: NonEmptyList[ChapterId]
      ): IO[ChapterRepository.CreateResult] =
        val command = (album = parent, chapter = chapter, order = order)
        refs.creations.update(_ :+ command) >> chapters.creation
      override def update(command: ChapterRepository.Update): IO[ChapterRepository.UpdateResult] =
        refs.updates.update(_ :+ command) >> chapters.update
    given Transaction[IO, IO] with
      override def run[A](program: IO[A]): IO[A]     = program
      override def resolve[A](program: IO[A]): IO[A] = program
    val imports = new ChapterPhotoImporter[IO]:
      override def prepare(parent: AlbumId, id: ChapterId, source: PhotoSource): IO[Request] =
        val command = (album = parent, chapter = id, source = source)
        refs.preparations.update(_ :+ command) >> importer.preparation.as(Request(parent, id, source, generation = BigInt(0)))
      override def launch(request: Request): IO[Scheduling] =
        refs.launches.update(_ :+ request) >> mutex.lock.surround(importer.scheduling)
      override def retirePhotos(parent: AlbumId, retirements: Vector[PhotoWriteIntent.Retirement]): IO[Unit] =
        val command = (album = parent, retirements = retirements)
        refs.retirements.update(_ :+ command) >> importer.dispatch
      override def suspend(id: ChapterId): IO[Unit]                 = refs.suspensions.update(_ :+ id)
      override def readOutcome(id: ChapterId): IO[ExecutionOutcome] =
        new AssertionError("Unexpected import outcome lookup").raiseError[IO, ExecutionOutcome]
    val library = new PhotoRepository.ChapterPhotos[IO]:
      override def listChapter(id: ChapterId): IO[PhotoRepository.ListResult] =
        if id.value === chapterId.value then photos.listing.pure[IO]
        else new AssertionError(s"Unexpected photo inventory for ${id.value}").raiseError[IO, PhotoRepository.ListResult]
      override def retire(intent: PhotoWriteIntent.Retirement): IO[PhotoRepository.WriteResult] =
        refs.retiredPhotos.update(_ :+ intent) >> photos.retirement
    val planning = new ChapterPlanner[IO]:
      override def planCreation(album: AlbumId, details: Details): IO[ChapterPlanner.CreationResult]            = planner.creation
      override def planUpdate(album: AlbumId, id: ChapterId, details: Details): IO[ChapterPlanner.UpdateResult] = planner.update.pure[IO]
      override def confirmUpdate(command: ChapterRepository.Update): IO[UpdateState]                            =
        planner.confirmations.getOrElse(command, new AssertionError(s"Unexpected update confirmation $command").raiseError[IO, UpdateState])
    ChapterMetadataManager.make(repository, planning, imports, library)
