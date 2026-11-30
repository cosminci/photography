package photography.usecases.chapter
import photography.usecases.photo.ChapterPhotoImport
import photography.usecases.photo.PhotoWriteRecovery

import cats.data.NonEmptyList
import cats.Id
import cats.effect.{Deferred, IO, Outcome, Ref}
import cats.effect.std.Mutex
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import io.github.iltotore.iron.*
import munit.CatsEffectSuite
import photography.capabilities.{IdGenerator, MutationLock, Transaction}
import photography.domain.album.*
import photography.domain.layout.*
import photography.ports.album.AlbumRepository
import photography.ports.album.AlbumRepository.{ChapterMetadata, PlanningSnapshot}
import photography.ports.chapter.ChapterRepository
import photography.ports.photo.PhotoRepository
import photography.usecases.chapter.ChapterMetadataManager.{CreateResult, Period, RefreshResult, SaveDescriptionResult, UpdateResult}
import photography.usecases.photo.ChapterPhotoImport.{ExecutionOutcome, Request, Scheduling, Status}
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger

import java.nio.file.Path
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

final class ChapterMetadataManagerComponentTest extends CatsEffectSuite:
  private val logger    = Slf4jLogger.getLogger[IO]
  private val countries = NonEmptyList.of(
    Country(CountryId(buildUuid(index = 21)), code = "JP", name = "Japan", AbsoluteLocation(Path.of("/flags/jp.svg"))),
    Country(CountryId(buildUuid(index = 22)), code = "KR", name = "South Korea", AbsoluteLocation(Path.of("/flags/kr.svg"))),
    Country(CountryId(buildUuid(index = 23)), code = "TW", name = "Taiwan", AbsoluteLocation(Path.of("/flags/tw.svg"))),
    Country(CountryId(buildUuid(index = 24)), code = "SG", name = "Singapore", AbsoluteLocation(Path.of("/flags/sg.svg")))
  )
  private val box     = SlotBox(x = 0.0, y = 0.0, width = 100.0, height = 100.0)
  private val albumId = AlbumId(buildUuid(index = 1))
  private val album   = PlanningSnapshot(year = 2026, chapters = Vector.empty[ChapterMetadata], spreadCount = 1)
  private val chapter =
    ChapterMetadata(
      ChapterId(buildUuid(index = 20)),
      Destination(ChapterLabel.Vacation("Asian capitals"), countries = countries),
      VisitPeriod(firstDay = LocalDate.of(2026, 5, 1), days = 2),
      sourceFolder = "/photos/capitals",
      description = ""
    )
  private val newChapter =
    val opening = Spread.ChapterStart(
      SpreadId(buildUuid(index = 11)),
      SpreadTemplateId(buildUuid(index = 4)),
      photoSlots = Vector.empty[SpreadSlot.Photo],
      SpreadSlot.Text(TextSpreadSlotId(buildUuid(index = 13)), box),
      placements = Vector.empty[SpreadPlacement]
    )
    ChapterRepository.NewChapter(
      ChapterId(buildUuid(index = 10)),
      ChapterLabel.Vacation("Kyoto"),
      countries.map(_.id),
      chapter.period,
      description = "",
      sourceFolder = "/photos/new",
      opening
    )
  private val updatePlan = ChapterPlanning.UpdatePlan(chapter.sourceFolder, chapter.period, order = NonEmptyList.one(chapter.id))
  private val photo      =
    val metadata  = PhotoMetadata(hash = "source", maybeCapturedLocal = None, PhotoDimensions(width = 10, height = 10))
    val thumbnail =
      val metadataResult = ThumbnailMetadata.from(ThumbnailDimensions(width = 5, height = 5), ThumbnailQuality.Low, bytes = 1)
      Thumbnail(ThumbnailLocation(buildUuid(index = 90)), version = "v", metadataResult.fold(rejection => fail(rejection.diagnostic), identity))
    val photoId  = PhotoId(buildUuid(index = 91))
    val original = OriginalPhotoLocation(chapter.sourceFolder, filename = "one.jpg")
    Photo(photoId, chapter.id, original, metadata, thumbnail, maybeCaption = None)

  test("should journal and dispatch only committed source-change retirements"):
    val intent           = PhotoWriteIntent.Retirement(PhotoWriteIntentId(buildUuid(index = 10)), chapter.id, photo.id, photo.thumbnail.location)
    val retirementWrites = Vector(RetirementCall.Record(intent), RetirementCall.Remove(photo.id))

    def buildScenario(
        expected: UpdateResult,
        writes: Vector[RetirementCall],
        changed: Boolean = true,
        metadata: ChapterRepository.UpdateResult = ChapterRepository.UpdateResult.Saved,
        journal: PhotoRepository.RecordWriteResult = PhotoRepository.RecordWriteResult.Recorded,
        removal: PhotoRepository.RemoveResult = PhotoRepository.RemoveResult.Removed
    ) = (changed = changed, metadata = metadata, journal = journal, removal = removal, expected = expected, writes = writes)

    val retained = buildScenario(UpdateResult.Updated(Scheduling.NotRequested), Vector.empty, changed = false)
    val retired  = buildScenario(UpdateResult.Updated(Scheduling.Queued), retirementWrites)
    val rejected =
      buildScenario(UpdateResult.Rejected(ChapterConflict.UnknownCountries), Vector.empty, metadata = ChapterRepository.UpdateResult.UnknownCountries)
    val journalFailed = buildScenario(UpdateResult.Failed, Vector(RetirementCall.Record(intent)), journal = PhotoRepository.RecordWriteResult.Failed)
    val removalFailed = buildScenario(UpdateResult.Failed, retirementWrites, removal = PhotoRepository.RemoveResult.Failed)
    val scenarios     = Vector(retained, retired, rejected, journalFailed, removalFailed)
    scenarios.traverse_ { scenario =>
      val refs                = Refs()
      val source: PhotoSource = if scenario.changed then "/photos/changed" else chapter.sourceFolder
      val label               = chapter.destination.label
      val countryIds          = countries.map(_.id)
      val visit               = Period.Dates(chapter.period)
      val updated             = scenario.expected match
        case _: UpdateResult.Updated => true
        case _                       => false
      val succeeds = scenario.changed && updated

      val createManager = buildManager(
        refs,
        current = album.copy(chapters = Vector(chapter)),
        updateWrite = scenario.metadata,
        listed = PhotoRepository.ListResult.Listed(photos = Vector(photo)).pure[IO],
        recording = scenario.journal.pure[IO],
        removal = scenario.removal.pure[IO]
      )
      for
        manager    <- createManager
        result     <- manager.update(albumId, chapter.id, label, countries = countryIds, visit, source)
        dispatched <- refs.retirements.get
        prepared   <- refs.preparations.get
        listed     <- refs.photoReads.get
        observed   <- refs.retirementWrites.get
      yield
        assertEquals(result, scenario.expected)
        assertEquals(dispatched, if succeeds then Vector(intent) else Vector.empty[PhotoWriteIntent.Retirement])
        assertEquals(observed, scenario.writes)
        assertEquals(prepared, if succeeds then Vector((chapter.id, source)) else Vector.empty[(ChapterId, PhotoSource)])
        assertEquals(listed, if scenario.changed then Vector(chapter.id) else Vector.empty[ChapterId])
    }

  test("should resolve lost update acknowledgements and suspend old writes when the saved state is uncertain"):
    Vector("/photos/changed": PhotoSource, chapter.sourceFolder).traverse_ { source =>
      Vector(
        "committed",
        "rolled-back",
        "different-metadata",
        "different-order",
        "incomplete-update",
        "unreadable",
        "missing",
        "unknown",
        "absent-chapter",
        "exception"
      ).traverse_ { resolution =>
        val refs     = Refs()
        val other    = chapter.copy(id = newChapter.id, sourceFolder = newChapter.sourceFolder)
        val current  = album.copy(chapters = Vector(chapter, other))
        val error    = new IllegalStateException("Lost commit acknowledgement")
        val label    = ChapterLabel.Vacation("Renamed")
        val saved    = chapter.copy(destination = chapter.destination.copy(label = label), sourceFolder = source)
        val plan     = updatePlan.copy(order = NonEmptyList.of(other.id, chapter.id))
        val planning = buildPlanning(refs, updateResult = ChapterPlanning.UpdateResult.Planned(plan))
        val response = resolution match
          case "committed"          => AlbumRepository.PlanningResult.Found(current.copy(chapters = Vector(other, saved))).pure[IO]
          case "rolled-back"        => AlbumRepository.PlanningResult.Found(current).pure[IO]
          case "different-metadata" =>
            val unexpected = chapter.copy(destination = chapter.destination.copy(label = ChapterLabel.Vacation("Another name")))
            AlbumRepository.PlanningResult.Found(current.copy(chapters = Vector(unexpected, other))).pure[IO]
          case "different-order" =>
            AlbumRepository.PlanningResult.Found(current.copy(chapters = Vector(other, chapter))).pure[IO]
          case "incomplete-update" =>
            AlbumRepository.PlanningResult.Found(current.copy(chapters = Vector(saved, other))).pure[IO]
          case "unreadable"     => AlbumRepository.PlanningResult.Failed(AlbumRepository.Failure.DatabaseFailure).pure[IO]
          case "missing"        => AlbumRepository.PlanningResult.NotFound.pure[IO]
          case "absent-chapter" =>
            AlbumRepository.PlanningResult.Found(current.copy(chapters = Vector.empty[ChapterMetadata])).pure[IO]
          case "unknown" =>
            val unexpected = chapter.copy(sourceFolder = "/photos/elsewhere")
            AlbumRepository.PlanningResult.Found(current.copy(chapters = Vector(unexpected))).pure[IO]
          case _ => error.raiseError[IO, AlbumRepository.PlanningResult]
        val responses = Ref.unsafe[IO, List[IO[AlbumRepository.PlanningResult]]](
          List(AlbumRepository.PlanningResult.Found(current).pure[IO], response)
        )
        val read = responses.getAndUpdate(_.drop(1))
          .flatMap(_.headOption.liftTo[IO](new AssertionError("Unexpected planning read"))).flatten
        val update        = error.raiseError[IO, Unit]
        val sourceChanged = (source: String) =!= chapter.sourceFolder
        val scheduling    = if sourceChanged then Scheduling.Queued else Scheduling.NotRequested
        val expected      = resolution match
          case "committed"   => UpdateResult.Updated(scheduling)
          case "rolled-back" => UpdateResult.Failed
          case _             => UpdateResult.Uncertain
        val suspends   = sourceChanged && resolution =!= "committed" && resolution =!= "rolled-back"
        val suspend    = if resolution === "exception" then error.raiseError[IO, Unit] else IO.unit
        val countryIds = countries.map(_.id)
        val visit      = Period.Dates(chapter.period)

        for
          manager   <- buildManager(refs, maybeRead = read.some, maybePlanning = planning.some, update = update, suspend = suspend)
          result    <- manager.update(albumId, chapter.id, label, countries = countryIds, visit, source)
          suspended <- refs.suspensions.get
          prepared  <- refs.preparations.get
          reads     <- refs.planningReads.get
        yield
          assertEquals(result, expected)
          assertEquals(reads, Vector(albumId, albumId))
          assertEquals(suspended, if suspends then Vector(chapter.id) else Vector.empty[ChapterId])
          assertEquals(prepared.size, if resolution === "committed" && sourceChanged then 1 else 0)
      }
    }

  test("should resolve lost creation acknowledgements by reading the planned chapter identity"):
    val failure           = new IllegalStateException("Lost commit acknowledgement")
    val saved             = chapter.copy(id = newChapter.id)
    val committedReadBack = AlbumRepository.PlanningResult.Found(album.copy(chapters = Vector(saved))).pure[IO]
    val recoveredCreation = CreateResult.Created(newChapter.id, Scheduling.Queued)
    val cases             = Vector(
      (readBack = committedReadBack, expected = recoveredCreation),
      (readBack = AlbumRepository.PlanningResult.Found(album).pure[IO], expected = CreateResult.Failed),
      (readBack = AlbumRepository.PlanningResult.Failed(AlbumRepository.Failure.DatabaseFailure).pure[IO], expected = CreateResult.Uncertain),
      (readBack = AlbumRepository.PlanningResult.NotFound.pure[IO], expected = CreateResult.Uncertain),
      (readBack = failure.raiseError[IO, AlbumRepository.PlanningResult], expected = CreateResult.Uncertain)
    )
    cases.traverse_ { case (readBack = readBack, expected = expected) =>
      val refs = Refs()
      val read = refs.planningReads.get.flatMap: reads =>
        if reads.size === 1 then AlbumRepository.PlanningResult.Found(album).pure[IO] else readBack
      val source: PhotoSource = "/photos/new"
      val expectedLaunches    = expected match
        case _: CreateResult.Created => Vector(newChapter.id)
        case _                       => Vector.empty[ChapterId]

      for
        manager  <- buildManager(refs, maybeRead = read.some, save = failure.raiseError[IO, Unit])
        created  <- manager.create(albumId, newChapter.label, countries = countries.map(_.id), Period.Dates(chapter.period), sourceFolder = source)
        launches <- refs.launches.get
      yield
        assertEquals(created, expected)
        assertEquals(launches.map(_.chapter), expectedLaunches)
    }

  test("should stop before mutation when photo listing fails and report failed chapter creation explicitly"):
    Vector(
      PhotoRepository.ListResult.Failed.pure[IO],
      new IllegalStateException("Read failed").raiseError[IO, PhotoRepository.ListResult]
    ).traverse_ { listed =>
      val refs                       = Refs()
      val error                      = new IllegalStateException("Write failed")
      val label                      = chapter.destination.label
      val countryIds                 = countries.map(_.id)
      val visit                      = Period.Dates(chapter.period)
      val changedSource: PhotoSource = "/photos/changed"

      for
        manager <- buildManager(refs, current = album.copy(chapters = Vector(chapter)), listed = listed, save = error.raiseError[IO, Unit])
        created <- manager.create(albumId, newChapter.label, countries = countryIds, visit, sourceFolder = "/photos/new")
        updated <- manager.update(albumId, chapter.id, label, countries = countryIds, visit, changedSource)
        writes  <- refs.updates.get
      yield
        assertEquals(created, CreateResult.Failed)
        assertEquals(updated, UpdateResult.Failed)
        assertEquals(writes, Vector.empty)
    }

  test("should hand committed source retirement to application execution before honoring request cancellation"):
    Vector(false, true).traverse_ { cancelsAtCommit =>
      val refs = Refs()

      (Deferred[IO, Unit], Deferred[IO, Unit]).tupled.flatMap { case (entered, release) =>
        val current                    = album.copy(chapters = Vector(chapter))
        val photoListing               = PhotoRepository.ListResult.Listed(photos = Vector(photo)).pure[IO]
        val label                      = chapter.destination.label
        val countryIds                 = countries.map(_.id)
        val visit                      = Period.Dates(chapter.period)
        val changedSource: PhotoSource = "/photos/changed"
        val handoff                    = entered.complete(()).void >> release.get
        val update                     = if cancelsAtCommit then handoff else IO.unit
        val scheduling                 = (if cancelsAtCommit then IO.unit else handoff).as(Scheduling.Queued)
        val program                    =
          for
            manager      <- buildManager(refs, current = current, listed = photoListing, update = update, scheduling = scheduling)
            worker       <- manager.update(albumId, chapter.id, label, countries = countryIds, visit, changedSource).flatTap(_ => IO.cede).start
            _            <- entered.get
            cancellation <- worker.cancel.start
            _            <- cancellation.join
            outcome      <- worker.join
            prepared     <- refs.preparations.get
            dispatched   <- refs.retirements.get
          yield
            assert(outcome.isCanceled)
            assertEquals(prepared, Vector((chapter.id, "/photos/changed": PhotoSource)))
            assertEquals(dispatched.map(_.location), Vector(photo.thumbnail.location))

        for
          control      <- TestControl.execute(program)
          _            <- control.tick
          maybeWaiting <- control.results
          _            <- release.complete(())
          _            <- control.tick
          maybeResult  <- control.results
        yield
          assertEquals(maybeWaiting, None)
          assertEquals(maybeResult, Outcome.succeeded[Id, Throwable, Unit](()).some)
      }
    }

  test("should pass saved facts and requested metadata to planning, commit its complete plan, then launch the import"):
    val refs       = Refs()
    val order      = NonEmptyList.of(newChapter.id, chapter.id)
    val current    = album.copy(chapters = Vector(chapter))
    val countryIds = countries.map(_.id)
    val period     = Period.Dates(chapter.period)
    val planning   = buildPlanning(refs, creation = ChapterPlanning.CreationResult.Planned(newChapter, order).pure[IO])
    val save       = refs.preparations.get.flatMap(refs.preparedBeforeCommit.set)

    for
      manager  <- buildManager(refs, current = current, maybePlanning = planning.some, save = save)
      result   <- manager.create(albumId, newChapter.label, countries = countryIds, period, newChapter.sourceFolder)
      plans    <- refs.planningCreations.get
      writes   <- refs.creations.get
      before   <- refs.preparedBeforeCommit.get
      launched <- refs.launches.get
    yield
      assertEquals(result, CreateResult.Created(newChapter.id, Scheduling.Queued))
      assertEquals(plans, Vector(CreationCall(current, newChapter.label, countryIds, period, newChapter.sourceFolder)))
      assertEquals(writes, Vector((albumId, newChapter, order)))
      assertEquals(before, Vector.empty)
      assertEquals(launched, Vector(Request(albumId, newChapter.id, newChapter.sourceFolder, generation = BigInt(0))))

  test("should persist the planner's resolved edit and order with the requested countries and source"):
    val refs       = Refs()
    val current    = album.copy(chapters = Vector(chapter.copy(id = newChapter.id, sourceFolder = newChapter.sourceFolder), chapter))
    val countryIds = NonEmptyList.one(countries.head.id)
    val resolved   = VisitPeriod(firstDay = LocalDate.of(2026, 1, 1), days = 365)
    val order      = NonEmptyList.of(chapter.id, newChapter.id)
    val plan       = updatePlan.copy(period = resolved, order = order)
    val planning   = buildPlanning(refs, updateResult = ChapterPlanning.UpdateResult.Planned(plan))
    val expected   = ChapterRepository.Update(albumId, chapter.id, chapter.destination.label, countryIds, resolved, chapter.sourceFolder, order)

    for
      manager <- buildManager(refs, current = current, maybePlanning = planning.some)
      result  <- manager.update(albumId, chapter.id, chapter.destination.label, countryIds, Period.AlbumYear, chapter.sourceFolder)
      writes  <- refs.updates.get
    yield
      assertEquals(result, UpdateResult.Updated(Scheduling.NotRequested))
      val planningUpdates = refs.planningUpdates.get()
      val expectedUpdates =
        Vector(UpdateCall(current.year, current.chapters, chapter.id, chapter.destination.label, Period.AlbumYear, chapter.sourceFolder))
      assertEquals(planningUpdates, expectedUpdates)
      assertEquals(writes, Vector(expected))

  test("should stop rejected and unavailable plans before photo reads, persistence or import preparation"):
    val conflict = ChapterConflict.FolderAssigned
    val rejected = (
      creation = ChapterPlanning.CreationResult.Rejected(conflict),
      update = ChapterPlanning.UpdateResult.Rejected(conflict),
      expected = (created = CreateResult.Rejected(conflict), updated = UpdateResult.Rejected(conflict))
    )
    val unavailable = (
      creation = ChapterPlanning.CreationResult.Failed,
      update = ChapterPlanning.UpdateResult.ChapterNotFound,
      expected = (created = CreateResult.Failed, updated = UpdateResult.ChapterNotFound)
    )
    val scenarios = Vector(rejected, unavailable)
    scenarios.traverse_ { scenario =>
      val refs     = Refs()
      val planning = buildPlanning(refs, creation = scenario.creation.pure[IO], updateResult = scenario.update)

      for
        manager  <- buildManager(refs, maybePlanning = planning.some)
        created  <- manager.create(albumId, chapter.destination.label, countries.map(_.id), Period.AlbumYear, chapter.sourceFolder)
        updated  <- manager.update(albumId, chapter.id, chapter.destination.label, countries.map(_.id), Period.AlbumYear, chapter.sourceFolder)
        creates  <- refs.creations.get
        updates  <- refs.updates.get
        reads    <- refs.photoReads.get
        prepared <- refs.preparations.get
      yield
        assertEquals((created = created, updated = updated), scenario.expected)
        assertEquals(creates, Vector.empty)
        assertEquals(updates, Vector.empty)
        assertEquals(reads, Vector.empty)
        assertEquals(prepared, Vector.empty)
    }

  test("should serialize concurrent creations through acquisition, planning and commit"):
    val refs      = Refs()
    val committed = album.copy(chapters = Vector(chapter.copy(id = newChapter.id, sourceFolder = newChapter.sourceFolder)), spreadCount = 2)
    val snapshots = Ref.unsafe[IO, List[PlanningSnapshot]](List(album, committed))
    val read      = snapshots.getAndUpdate(_.drop(1)).flatMap(_.headOption.liftTo[IO](new AssertionError("Unexpected acquisition")))
      .flatMap(saved => IO.cede.as(AlbumRepository.PlanningResult.Found(saved)))
    val plannedCreations = List(
      ChapterPlanning.CreationResult.Planned(newChapter, NonEmptyList.one(newChapter.id)),
      ChapterPlanning.CreationResult.Rejected(ChapterConflict.FolderAssigned)
    )
    val responses = Ref.unsafe[IO, List[ChapterPlanning.CreationResult]](plannedCreations)
    val creation  = responses.getAndUpdate(_.drop(1)).flatMap(_.headOption.liftTo[IO](new AssertionError("Unexpected planning")))
    val planning  = buildPlanning(refs, creation = creation)

    def createConcurrently(manager: ChapterMetadataManager[IO]) =
      Vector.fill(2)(()).parTraverse { _ =>
        manager.create(albumId, newChapter.label, countries.map(_.id), Period.Dates(chapter.period), newChapter.sourceFolder)
      }

    for
      manager <- buildManager(refs, maybeRead = read.some, maybePlanning = planning.some)
      results <- createConcurrently(manager)
      plans   <- refs.planningCreations.get
      reads   <- refs.planningReads.get
      events  <- refs.planningEvents.get
      writes  <- refs.creations.get
    yield
      assertEquals(results.toSet, Set(CreateResult.Created(newChapter.id, Scheduling.Queued), CreateResult.Rejected(ChapterConflict.FolderAssigned)))
      assertEquals(plans.map(_.saved), Vector(album, committed))
      assertEquals(reads, Vector.fill(2)(albumId))
      assertEquals(events, Vector("acquire", "plan", "commit", "acquire", "plan"))
      assertEquals(writes, Vector((albumId, newChapter, NonEmptyList.one(newChapter.id))))

  test("should report missing metadata and rejected writes without preparing or launching imports"):
    val current          = album.copy(chapters = Vector(chapter))
    val period           = Period.Dates(chapter.period)
    val found            = AlbumRepository.PlanningResult.Found(current)
    val saved            = (creation = ChapterRepository.CreateResult.Saved, update = ChapterRepository.UpdateResult.Saved)
    val missingAlbum     = (created = CreateResult.AlbumNotFound, updated = UpdateResult.AlbumNotFound)
    val failed           = (created = CreateResult.Failed, updated = UpdateResult.Failed)
    val absentWrites     = (creation = ChapterRepository.CreateResult.AlbumNotFound, update = ChapterRepository.UpdateResult.AlbumNotFound)
    val failedWrites     = (creation = ChapterRepository.CreateResult.Failed, update = ChapterRepository.UpdateResult.Failed)
    val unknownCountries = (creation = ChapterRepository.CreateResult.UnknownCountries, update = ChapterRepository.UpdateResult.UnknownCountries)
    val rejected         =
      (created = CreateResult.Rejected(ChapterConflict.UnknownCountries), updated = UpdateResult.Rejected(ChapterConflict.UnknownCountries))
    val missingChapter = (
      read = found,
      writes = (creation = absentWrites.creation, update = ChapterRepository.UpdateResult.ChapterNotFound),
      expected = (created = CreateResult.AlbumNotFound, updated = UpdateResult.ChapterNotFound)
    )
    val scenarios = Vector(
      (read = AlbumRepository.PlanningResult.NotFound, writes = saved, expected = missingAlbum),
      (read = AlbumRepository.PlanningResult.Failed(AlbumRepository.Failure.DatabaseFailure), writes = saved, expected = failed),
      (read = found, writes = absentWrites, expected = missingAlbum),
      (read = found, writes = failedWrites, expected = failed),
      missingChapter,
      (read = found, writes = unknownCountries, expected = rejected)
    )
    scenarios.traverse_ { scenario =>
      val observations = Refs()
      val maybeRead    = scenario.read.pure[IO].some

      for
        manager  <- buildManager(observations, maybeRead = maybeRead, createWrite = scenario.writes.creation, updateWrite = scenario.writes.update)
        created  <- manager.create(albumId, newChapter.label, countries = countries.map(_.id), period, sourceFolder = "/photos/new")
        updated  <- manager.update(albumId, chapter.id, newChapter.label, countries = countries.map(_.id), period, sourceFolder = "/photos/new")
        prepared <- observations.preparations.get
        launched <- observations.launches.get
      yield
        assertEquals((created = created, updated = updated), scenario.expected)
        assertEquals(prepared, Vector.empty)
        assertEquals(launched, Vector.empty)
    }

  test("should preserve saved creation when launch fails and resolve Refresh from the saved source"):
    val error      = new RuntimeException("scheduling failed")
    val countryIds = countries.map(_.id)
    val label      = chapter.destination.label
    val period     = Period.Dates(chapter.period)
    val failures   = Vector(
      (preparation = IO.unit, scheduling = Scheduling.Failed.pure[IO], retirement = IO.unit),
      (preparation = IO.unit, scheduling = error.raiseError[IO, Scheduling], retirement = IO.unit),
      (preparation = error.raiseError[IO, Unit], scheduling = Scheduling.Queued.pure[IO], retirement = IO.unit),
      (preparation = IO.unit, scheduling = Scheduling.Queued.pure[IO], retirement = error.raiseError[IO, Unit])
    )

    failures.traverse_ { failure =>
      val refs    = Refs()
      val listing = PhotoRepository.ListResult.Listed(photos = Vector(photo)).pure[IO]
      val manager = buildManager(
        refs,
        current = album.copy(chapters = Vector(chapter)),
        preparation = failure.preparation,
        scheduling = failure.scheduling,
        retirement = failure.retirement,
        listed = listing
      )

      for
        service   <- manager
        created   <- service.create(albumId, newChapter.label, countries = countryIds, period, sourceFolder = "/photos/new")
        refreshed <- service.refresh(chapter.id)
        updated   <- service.update(albumId, chapter.id, label, countries = countryIds, period, sourceFolder = "/photos/changed")
        prepared  <- refs.preparations.get
        retired   <- refs.retirements.get
      yield
        assertEquals(created, CreateResult.Created(ChapterId(buildUuid(index = 10)), Scheduling.Failed))
        assertEquals(refreshed, RefreshResult.Scheduled(Scheduling.Failed))
        assertEquals(updated, UpdateResult.Updated(Scheduling.Failed))
        assertEquals(retired.map(_.location), Vector(photo.thumbnail.location))
        val expectedSources = Vector(
          (ChapterId(buildUuid(index = 10)), "/photos/new": PhotoSource),
          (chapter.id, chapter.sourceFolder),
          (chapter.id, "/photos/changed": PhotoSource)
        )
        assertEquals(prepared, expectedSources)
    }

  test("should report missing and unavailable saved sources without preparing an import"):
    Vector(
      (source = ChapterRepository.SourceResult.ChapterNotFound.pure[IO], expected = RefreshResult.ChapterNotFound),
      (source = ChapterRepository.SourceResult.Failed.pure[IO], expected = RefreshResult.Failed),
      (source = new IllegalStateException("Source lookup failed").raiseError[IO, ChapterRepository.SourceResult], expected = RefreshResult.Failed)
    ).traverse_ { case (source, expected) =>
      val refs = Refs()

      for
        manager  <- buildManager(refs, maybeSource = source.some)
        result   <- manager.refresh(chapter.id)
        prepared <- refs.preparations.get
      yield
        assertEquals(result, expected)
        assertEquals(prepared, Vector.empty[(ChapterId, PhotoSource)])
    }

  test("should save description alone with exact text and explicit outcomes without metadata or import work"):
    val cases = Vector(
      ChapterRepository.SaveDescriptionResult.Saved           -> SaveDescriptionResult.Saved,
      ChapterRepository.SaveDescriptionResult.AlbumNotFound   -> SaveDescriptionResult.AlbumNotFound,
      ChapterRepository.SaveDescriptionResult.ChapterNotFound -> SaveDescriptionResult.ChapterNotFound,
      ChapterRepository.SaveDescriptionResult.Failed          -> SaveDescriptionResult.Failed,
      ChapterRepository.SaveDescriptionResult.Uncertain       -> SaveDescriptionResult.Uncertain
    )

    cases.traverse_ { case (response, expected) =>
      val refs = Refs()

      for
        manager      <- buildManager(refs, descriptionWrite = response.pure[IO])
        saved        <- manager.saveDescription(albumId, chapter.id, text = "日本\nVacanță")
        cleared      <- manager.saveDescription(albumId, chapter.id, text = "")
        writes       <- refs.descriptions.get
        updates      <- refs.updates.get
        reads        <- refs.photoReads.get
        preparations <- refs.preparations.get
        launches     <- refs.launches.get
        errors       <- refs.errors.get
      yield
        assertEquals(Vector(saved, cleared), Vector(expected, expected))
        assertEquals(writes, Vector((albumId, chapter.id, "日本\nVacanță"), (albumId, chapter.id, "")))
        assertEquals(updates, Vector.empty)
        assertEquals(reads, Vector.empty)
        assertEquals(preparations, Vector.empty)
        assertEquals(launches, Vector.empty)
        assertEquals(errors, Vector.empty[Throwable])
    }

  test("should report uncertain description acknowledgement without retrying the mutation"):
    val refs                = Refs()
    val lostAcknowledgement = new IllegalStateException("Lost acknowledgement").raiseError[IO, ChapterRepository.SaveDescriptionResult]

    for
      manager <- buildManager(refs, descriptionWrite = lostAcknowledgement)
      result  <- manager.saveDescription(albumId, chapter.id, text = "Saved?")
      writes  <- refs.descriptions.get
    yield
      assertEquals(result, SaveDescriptionResult.Uncertain)
      assertEquals(writes, Vector((albumId, chapter.id, "Saved?")))

  test("should save descriptions within authoritative mutation coordination without reacquiring its mutex"):
    TestControl.executeEmbed:
      val refs = Refs()

      for
        mutex   <- Mutex[IO]
        manager <- buildManager(refs, coordination = mutex.pure[IO])
        result  <- mutex.lock.surround(manager.saveDescription(albumId, chapter.id, text = "Protected description"))
        writes  <- refs.descriptions.get
      yield
        assertEquals(result, SaveDescriptionResult.Saved)
        assertEquals(writes, Vector((albumId, chapter.id, "Protected description")))

  test("should finish the description transaction handoff before honoring cancellation"):
    TestControl.executeEmbed:
      val refs           = Refs()
      val handoffSignals = (Deferred[IO, Unit], Deferred[IO, Unit], Deferred[IO, Unit], Deferred[IO, Unit]).tupled

      handoffSignals.flatMap { case (entered, release, committed, cancelStarted) =>
        val committing = entered.complete(()).void >> release.get >> committed.complete(()).as(ChapterRepository.SaveDescriptionResult.Saved)

        for
          manager        <- buildManager(refs, descriptionWrite = committing)
          worker         <- manager.saveDescription(albumId, chapter.id, text = "Description").start
          _              <- entered.get
          cancellation   <- (cancelStarted.complete(()).void >> worker.cancel).start
          _              <- cancelStarted.get >> IO.cede
          _              <- release.complete(())
          _              <- cancellation.join
          maybeCompleted <- committed.tryGet
        yield assertEquals(maybeCompleted, ().some)
      }

  final private case class CreationCall(
      saved: PlanningSnapshot,
      label: ChapterLabel,
      countries: NonEmptyList[CountryId],
      period: Period,
      folder: PhotoSource
  )
  final private case class UpdateCall(
      year: AlbumYear,
      chapters: Vector[ChapterMetadata],
      id: ChapterId,
      label: ChapterLabel,
      period: Period,
      folder: PhotoSource
  )
  private enum RetirementCall:
    case Record(intent: PhotoWriteIntent)
    case Remove(photo: PhotoId)

  final private case class Refs():
    val planningCreations: Ref[IO, Vector[CreationCall]]                = Ref.unsafe(Vector.empty)
    val planningUpdates                                                 = new AtomicReference(Vector.empty[UpdateCall])
    val planningReads: Ref[IO, Vector[AlbumId]]                         = Ref.unsafe(Vector.empty)
    val planningEvents: Ref[IO, Vector[String]]                         = Ref.unsafe(Vector.empty)
    val sourceReads: Ref[IO, Vector[ChapterId]]                         = Ref.unsafe(Vector.empty)
    val preparedBeforeCommit: Ref[IO, Vector[(ChapterId, PhotoSource)]] = Ref.unsafe(Vector.empty)
    val errors: Ref[IO, Vector[Throwable]]                              = Ref.unsafe(Vector.empty)
    val descriptions: Ref[IO, Vector[(AlbumId, ChapterId, String)]]     = Ref.unsafe(Vector.empty)
    val retirements: Ref[IO, Vector[PhotoWriteIntent.Retirement]]       = Ref.unsafe(Vector.empty)
    val retirementWrites: Ref[IO, Vector[RetirementCall]]               = Ref.unsafe(Vector.empty)
    val suspensions: Ref[IO, Vector[ChapterId]]                         = Ref.unsafe(Vector.empty)
    val photoReads: Ref[IO, Vector[ChapterId]]                          = Ref.unsafe(Vector.empty)
    val preparations: Ref[IO, Vector[(ChapterId, PhotoSource)]]         = Ref.unsafe(Vector.empty)
    val launches: Ref[IO, Vector[Request]]                              = Ref.unsafe(Vector.empty)
    val creations: Ref[IO, Vector[(album: AlbumId, chapter: ChapterRepository.NewChapter, order: NonEmptyList[ChapterId])]] = Ref.unsafe(Vector.empty)

    val updates: Ref[IO, Vector[ChapterRepository.Update]] = Ref.unsafe(Vector.empty)

  private def buildManager(
      refs: Refs,
      current: PlanningSnapshot = album,
      maybeRead: Option[IO[AlbumRepository.PlanningResult]] = None,
      maybeSource: Option[IO[ChapterRepository.SourceResult]] = None,
      createWrite: ChapterRepository.CreateResult = ChapterRepository.CreateResult.Saved,
      updateWrite: ChapterRepository.UpdateResult = ChapterRepository.UpdateResult.Saved,
      descriptionWrite: IO[ChapterRepository.SaveDescriptionResult] = ChapterRepository.SaveDescriptionResult.Saved.pure[IO],
      maybePlanning: Option[ChapterPlanning[IO]] = None,
      preparation: IO[Unit] = IO.unit,
      scheduling: IO[Scheduling] = Scheduling.Queued.pure[IO],
      retirement: IO[Unit] = IO.unit,
      save: IO[Unit] = IO.unit,
      update: IO[Unit] = IO.unit,
      suspend: IO[Unit] = IO.unit,
      listed: IO[PhotoRepository.ListResult] = PhotoRepository.ListResult.Listed(photos = Vector.empty[Photo]).pure[IO],
      recording: IO[PhotoRepository.RecordWriteResult] = PhotoRepository.RecordWriteResult.Recorded.pure[IO],
      removal: IO[PhotoRepository.RemoveResult] = PhotoRepository.RemoveResult.Removed.pure[IO],
      coordination: IO[Mutex[IO]] = Mutex[IO]
  ) =
    given Logger[IO] = buildLogger(refs)
    given IdGenerator[IO] with
      private val next                  = Ref.unsafe[IO, Long](10L)
      override def generateId: IO[UUID] = next.getAndUpdate(_ + 1L).map(buildUuid)
    val albums = new AlbumRepository[IO]:
      override def saveSynopsis(value: AlbumId, text: String): IO[AlbumRepository.SaveSynopsisResult] =
        new AssertionError("Unexpected synopsis save").raiseError[IO, AlbumRepository.SaveSynopsisResult]
      override def saveAuthors(value: AlbumId, authors: AlbumAuthors): IO[AlbumRepository.SaveAuthorsResult] =
        new AssertionError("Unexpected authors save").raiseError[IO, AlbumRepository.SaveAuthorsResult]
      override def readPlanning(value: AlbumId): IO[AlbumRepository.PlanningResult] =
        refs.planningReads.update(_ :+ value) >> refs.planningEvents.update(_ :+ "acquire") >>
          maybeRead.getOrElse(AlbumRepository.PlanningResult.Found(current).pure[IO])
      override def list(offset: Int, limit: Int): IO[AlbumRepository.ListResult] =
        new AssertionError("Unexpected list").raiseError[IO, AlbumRepository.ListResult]
      override def create(value: Album, cover: Cover): IO[AlbumRepository.CreateResult] =
        new AssertionError("Unexpected album creation").raiseError[IO, AlbumRepository.CreateResult]
      override def rename(value: AlbumId, title: AlbumTitle): IO[AlbumRepository.RenameResult] =
        new AssertionError("Unexpected album rename").raiseError[IO, AlbumRepository.RenameResult]
    val writeUpdate   = update
    val suspendImport = suspend
    val repository    = new ChapterRepository.Metadata[IO]:
      override def saveDescription(
          parent: AlbumId,
          id: ChapterId,
          text: String
      ): IO[ChapterRepository.SaveDescriptionResult] =
        refs.descriptions.update(_ :+ (parent, id, text)) >> descriptionWrite
      override def findSource(id: ChapterId): IO[ChapterRepository.SourceResult] =
        refs.sourceReads.update(_ :+ id) >> maybeSource.getOrElse(ChapterRepository.SourceResult.Found(albumId, chapter.sourceFolder).pure[IO])
      override def create(
          parent: AlbumId,
          chapter: ChapterRepository.NewChapter,
          order: NonEmptyList[ChapterId]
      ): IO[ChapterRepository.CreateResult] =
        refs.creations.update(_ :+ (parent, chapter, order)) >> refs.planningEvents.update(_ :+ "commit") >> save.as(createWrite)
      override def update(command: ChapterRepository.Update): IO[ChapterRepository.UpdateResult] =
        refs.updates.update(_ :+ command) >> writeUpdate.as(updateWrite)
    coordination.map: mutex =>
      val mutationLock = MutationLock.fromMutex(mutex)
      given Transaction[IO, IO] with
        override def run[A](program: IO[A]): IO[A]     = program
        override def resolve[A](program: IO[A]): IO[A] = program
      val imports = new ChapterPhotoImport[IO]:
        override def prepare(parent: AlbumId, id: ChapterId, source: PhotoSource): IO[Request] =
          refs.preparations.update(_ :+ (id, source)) >>
            preparation.as(Request(parent, id, source, generation = BigInt(0)))
        override def launch(request: Request): IO[Scheduling] =
          mutex.lock.surround(refs.launches.update(_ :+ request) >> scheduling)
        override def retire(parent: AlbumId, retirements: Vector[PhotoWriteIntent.Retirement]): IO[Unit] =
          refs.retirements.update(_ ++ retirements) >> retirement
        override def suspend(id: ChapterId): IO[Unit]                = refs.suspensions.update(_ :+ id) >> suspendImport
        override def readStatus(id: ChapterId): IO[ExecutionOutcome] =
          ExecutionOutcome(Status.Idle, retirementIssues = Vector.empty[PhotoWriteRecovery.Issue]).pure[IO]
      val photoRepository = new PhotoRepository[IO]:
        override def find(photo: PhotoId): IO[PhotoRepository.FindResult] =
          new AssertionError("Unexpected photo read").raiseError[IO, PhotoRepository.FindResult]
        override def saveCaption(
            chapter: ChapterId,
            id: PhotoId,
            text: String
        ): IO[PhotoRepository.SaveCaptionResult] =
          new AssertionError("Unexpected caption save").raiseError[IO, PhotoRepository.SaveCaptionResult]
        override def listChapter(id: ChapterId): IO[PhotoRepository.ListResult] =
          refs.photoReads.update(_ :+ id) >> listed
        override def save(photo: Photo): IO[PhotoRepository.WriteResult] =
          new AssertionError("Unexpected photo save").raiseError[IO, PhotoRepository.WriteResult]
        override def remove(id: PhotoId): IO[PhotoRepository.RemoveResult] =
          refs.retirementWrites.update(_ :+ RetirementCall.Remove(id)) >> removal
        override def recordWrite(intent: PhotoWriteIntent): IO[PhotoRepository.RecordWriteResult] =
          refs.retirementWrites.update(_ :+ RetirementCall.Record(intent)) >> recording
        override def completeWrite(id: PhotoWriteIntentId): IO[PhotoRepository.CompleteWriteResult] =
          new AssertionError("Unexpected completion").raiseError[IO, PhotoRepository.CompleteWriteResult]
        override def listUnfinishedWrites: IO[PhotoRepository.ListUnfinishedWritesResult] =
          new AssertionError("Unexpected global listing").raiseError[IO, PhotoRepository.ListUnfinishedWritesResult]
      ChapterMetadataManager.make(albums, repository, maybePlanning.getOrElse(buildPlanning(refs)), imports, photoRepository, mutationLock)

  private def buildPlanning(
      refs: Refs,
      creation: IO[ChapterPlanning.CreationResult] = ChapterPlanning.CreationResult.Planned(newChapter, NonEmptyList.one(newChapter.id)).pure[IO],
      updateResult: ChapterPlanning.UpdateResult = ChapterPlanning.UpdateResult.Planned(updatePlan)
  ) =
    new ChapterPlanning[IO]:
      override def planCreation(
          saved: PlanningSnapshot,
          label: ChapterLabel,
          countries: NonEmptyList[CountryId],
          period: Period,
          folder: PhotoSource
      ): IO[ChapterPlanning.CreationResult] =
        refs.planningCreations.update(_ :+ CreationCall(saved, label, countries, period, folder)) >> refs.planningEvents.update(_ :+ "plan") >>
          creation
      override def planUpdate(
          saved: PlanningSnapshot,
          id: ChapterId,
          label: ChapterLabel,
          period: Period,
          folder: PhotoSource
      ): ChapterPlanning.UpdateResult =
        val _ = refs.planningUpdates.updateAndGet(_ :+ UpdateCall(saved.year, saved.chapters, id, label, period, folder))
        updateResult

  private def buildUuid(index: Long) = new UUID(0L, index)

  private def buildLogger(refs: Refs) =
    new Logger[IO]:
      override def error(cause: Throwable)(message: => String): IO[Unit] = refs.errors.update(_ :+ cause) >> logger.error(cause)(message)
      override def warn(cause: Throwable)(message: => String): IO[Unit]  = logger.warn(cause)(message)
      override def info(cause: Throwable)(message: => String): IO[Unit]  = logger.info(cause)(message)
      override def debug(cause: Throwable)(message: => String): IO[Unit] = logger.debug(cause)(message)
      override def trace(cause: Throwable)(message: => String): IO[Unit] = logger.trace(cause)(message)
      override def error(message: => String): IO[Unit]                   = logger.error(message)
      override def warn(message: => String): IO[Unit]                    = logger.warn(message)
      override def info(message: => String): IO[Unit]                    = logger.info(message)
      override def debug(message: => String): IO[Unit]                   = logger.debug(message)
      override def trace(message: => String): IO[Unit]                   = logger.trace(message)
