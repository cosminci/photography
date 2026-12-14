package photography.usecases.chapter
import photography.usecases.photo.ChapterPhotoImporter

import cats.data.NonEmptyList
import cats.Id
import cats.effect.{Deferred, IO, Outcome, Ref}
import cats.effect.std.Mutex
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import io.github.iltotore.iron.*
import munit.CatsEffectSuite
import photography.capabilities.{IdGenerator, Transaction}
import photography.domain.album.*
import photography.domain.layout.*
import photography.ports.album.AlbumRepository
import photography.ports.album.AlbumRepository.{ChapterMetadata, PlanningSnapshot}
import photography.ports.chapter.ChapterRepository
import photography.ports.photo.PhotoRepository
import photography.usecases.chapter.ChapterMetadataManager.{CreateResult, Period, RefreshResult, SaveDescriptionResult, UpdateResult}
import photography.usecases.photo.ChapterPhotoImporter.{ExecutionOutcome, Request, Scheduling}
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger

import java.nio.file.Path
import java.time.LocalDate
import java.util.UUID

final class ChapterMetadataManagerComponentTest extends CatsEffectSuite:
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
      Destination(name = "Asian capitals", countries = countries),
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
      name = "Kyoto",
      countries.map(_.id),
      chapter.period,
      description = "",
      sourceFolder = "/photos/new",
      opening
    )
  private val updatePlan = ChapterPlanner.UpdatePlan(chapter.sourceFolder, chapter.period, order = NonEmptyList.one(chapter.id))
  private val photo      =
    val metadata  = PhotoMetadata(hash = "source", maybeCapturedLocal = None, PhotoDimensions(width = 10, height = 10))
    val thumbnail =
      val thumbnailMetadataResult = ThumbnailMetadata.from(ThumbnailDimensions(width = 5, height = 5), ThumbnailQuality.Low, bytes = 1)
      Thumbnail(ThumbnailLocation(buildUuid(index = 90)), version = "v", thumbnailMetadataResult.fold(message => fail(message), identity))
    val photoId  = PhotoId(buildUuid(index = 91))
    val original = OriginalPhotoLocation(chapter.sourceFolder, filename = "one.jpg")
    Photo(photoId, chapter.id, original, metadata, thumbnail, maybeCaption = None)

  test("should journal and dispatch only committed source-change retirements"):
    val saved           = ChapterRepository.UpdateResult.Saved
    val recorded        = PhotoRepository.RecordWriteResult.Recorded
    val removed         = PhotoRepository.WriteResult.Applied
    val intent          = PhotoWriteIntent.Retirement(PhotoWriteIntentId(buildUuid(index = 10)), chapter.id, photo.id, photo.thumbnail.location)
    val unchangedSource = (
      changed = false,
      metadata = saved,
      journal = recorded,
      removal = removed,
      expected = UpdateResult.Updated(Scheduling.NotRequested),
      journaled = Vector.empty[PhotoWriteIntent],
      removed = Vector.empty[PhotoId]
    )
    val changedSource = (
      changed = true,
      metadata = saved,
      journal = recorded,
      removal = removed,
      expected = UpdateResult.Updated(Scheduling.Queued),
      journaled = Vector(intent: PhotoWriteIntent),
      removed = Vector(photo.id)
    )
    val unknownCountries = (
      changed = true,
      metadata = ChapterRepository.UpdateResult.UnknownCountries,
      journal = recorded,
      removal = removed,
      expected = UpdateResult.Rejected(ChapterConflict.UnknownCountries),
      journaled = Vector.empty[PhotoWriteIntent],
      removed = Vector.empty[PhotoId]
    )
    val failedJournal = (
      changed = true,
      metadata = saved,
      journal = PhotoRepository.RecordWriteResult.Failed,
      removal = removed,
      expected = UpdateResult.Failed,
      journaled = Vector(intent: PhotoWriteIntent),
      removed = Vector.empty[PhotoId]
    )
    val failedRemoval = (
      changed = true,
      metadata = saved,
      journal = recorded,
      removal = PhotoRepository.WriteResult.Failed,
      expected = UpdateResult.Failed,
      journaled = Vector(intent: PhotoWriteIntent),
      removed = Vector(photo.id)
    )
    val scenarios = Vector(
      unchangedSource,
      changedSource,
      unknownCountries,
      failedJournal,
      failedRemoval
    )
    scenarios.traverse_ { case (changed, metadataResult, journalResult, removalResult, expected, journaled, removed) =>
      val refs                = Refs()
      val source: PhotoSource = if changed then "/photos/changed" else chapter.sourceFolder
      val name                = chapter.destination.name
      val countryIds          = countries.map(_.id)
      val visit               = Period.Dates(chapter.period)
      val updated             = expected match
        case _: UpdateResult.Updated => true
        case _                       => false
      val succeeds = changed && updated

      val remove = refs.journalEntries.get.flatMap { recorded =>
        IO(assertEquals(recorded, Vector(intent: PhotoWriteIntent))).as(removalResult)
      }
      TestControl.executeEmbed:
        Mutex[IO].flatMap: mutex =>
          val manager = buildManager(
            refs,
            planningRead = savedChapterPlanning,
            metadataWrite = metadataResult,
            chapterPhotos = PhotoRepository.ListResult.Listed(photos = Vector(photo)),
            journalWrite = journalResult,
            removal = remove,
            scheduling = mutex.lock.surround(Scheduling.Queued.pure[IO])
          )(using mutex)

          for
            result         <- manager.update(albumId, chapter.id, name, countries = countryIds, visit, source)
            dispatched     <- refs.retirements.get
            preparations   <- refs.preparations.get
            journalEntries <- refs.journalEntries.get
            removals       <- refs.removals.get
          yield
            assertEquals(result, expected)
            val expectedRetirements  = Vector((album = albumId, retirements = Vector(intent)))
            val expectedPreparations = Vector((album = albumId, chapter = chapter.id, source = source))
            assertEquals(dispatched, if succeeds then expectedRetirements else Vector.empty)
            assertEquals(journalEntries, journaled)
            assertEquals(removals, removed)
            assertEquals(preparations, if succeeds then expectedPreparations else Vector.empty)
    }

  test("should resolve lost update acknowledgements and suspend old writes when the saved state is uncertain"):
    Vector("/photos/changed": PhotoSource, chapter.sourceFolder).traverse_ { source =>
      Vector("committed", "rolled-back", "unreadable", "missing", "unknown", "absent-chapter", "exception").traverse_ { resolution =>
        val refs     = Refs()
        val current  = album.copy(chapters = Vector(chapter))
        val error    = new IllegalStateException("Lost commit acknowledgement")
        val saved    = chapter.copy(destination = chapter.destination.copy(name = "Renamed"), sourceFolder = source)
        val response = resolution match
          case "committed"      => AlbumRepository.PlanningResult.Found(current.copy(chapters = Vector(saved))).pure[IO]
          case "rolled-back"    => AlbumRepository.PlanningResult.Found(current).pure[IO]
          case "unreadable"     => AlbumRepository.PlanningResult.Failed(AlbumRepository.Failure.DatabaseFailure).pure[IO]
          case "missing"        => AlbumRepository.PlanningResult.NotFound.pure[IO]
          case "absent-chapter" =>
            AlbumRepository.PlanningResult.Found(current.copy(chapters = Vector.empty[ChapterMetadata])).pure[IO]
          case "unknown" =>
            val relocated = chapter.copy(sourceFolder = "/photos/elsewhere")
            AlbumRepository.PlanningResult.Found(current.copy(chapters = Vector(relocated))).pure[IO]
          case _ => error.raiseError[IO, AlbumRepository.PlanningResult]
        val responses = Ref.unsafe[IO, List[IO[AlbumRepository.PlanningResult]]](
          List(AlbumRepository.PlanningResult.Found(current).pure[IO], response)
        )
        val read = responses.getAndUpdate(_.drop(1))
          .flatMap(_.headOption.liftTo[IO](new AssertionError("Unexpected planning read"))).flatten
        val update                = error.raiseError[IO, ChapterRepository.UpdateResult]
        val sourceChanged         = (source: String) =!= chapter.sourceFolder
        val scheduling            = if sourceChanged then Scheduling.Queued else Scheduling.NotRequested
        val expected              = if resolution === "committed" then UpdateResult.Updated(scheduling) else UpdateResult.Failed
        val suspends              = sourceChanged && resolution =!= "committed" && resolution =!= "rolled-back"
        val name: DestinationName = "Renamed"
        val countryIds            = countries.map(_.id)
        val visit                 = Period.Dates(chapter.period)

        for
          manager   <- Mutex[IO].map(mutex => buildManager(refs, planningRead = read, metadataWrite = update)(using mutex))
          result    <- manager.update(albumId, chapter.id, name, countries = countryIds, visit, source)
          suspended <- refs.suspensions.get
          prepared  <- refs.preparations.get
        yield
          assertEquals(result, expected)
          assertEquals(suspended, if suspends then Vector(chapter.id) else Vector.empty[ChapterId])
          val expectedPreparations = Vector((album = albumId, chapter = chapter.id, source = source))
          assertEquals(prepared, if resolution === "committed" && sourceChanged then expectedPreparations else Vector.empty)
      }
    }

  test("should stop before mutation when photo listing fails and report failed chapter creation explicitly"):
    Vector[PhotoRepository.ListResult | IO[PhotoRepository.ListResult]](
      PhotoRepository.ListResult.Failed,
      new IllegalStateException("Read failed").raiseError[IO, PhotoRepository.ListResult]
    ).traverse_ { chapterPhotos =>
      val refs                       = Refs()
      val error                      = new IllegalStateException("Write failed")
      val name                       = chapter.destination.name
      val countryIds                 = countries.map(_.id)
      val visit                      = Period.Dates(chapter.period)
      val changedSource: PhotoSource = "/photos/changed"
      Mutex[IO].flatMap: mutex =>
        val manager = buildManager(
          refs,
          planningRead = savedChapterPlanning,
          chapterPhotos = chapterPhotos,
          creationWrite = error.raiseError[IO, ChapterRepository.CreateResult]
        )(using mutex)

        for
          created <- manager.create(albumId, name = "Kyoto", countries = countryIds, visit, sourceFolder = "/photos/new")
          updated <- manager.update(albumId, chapter.id, name, countries = countryIds, visit, changedSource)
          updates <- refs.updates.get
        yield
          assertEquals(created, CreateResult.Failed)
          assertEquals(updated, UpdateResult.Failed)
          assertEquals(updates, Vector.empty)
    }

  test("should hand committed source retirement to application execution before honoring request cancellation"):
    Vector(false, true).traverse_ { cancelsAtCommit =>
      val refs = Refs()

      (Deferred[IO, Unit], Deferred[IO, Unit]).tupled.flatMap { case (entered, release) =>
        val current                    = album.copy(chapters = Vector(chapter))
        val photoListing               = PhotoRepository.ListResult.Listed(photos = Vector(photo))
        val name                       = chapter.destination.name
        val countryIds                 = countries.map(_.id)
        val visit                      = Period.Dates(chapter.period)
        val changedSource: PhotoSource = "/photos/changed"
        val handoff                    = entered.complete(()).void >> release.get
        val update                     = (if cancelsAtCommit then handoff else IO.unit).as(ChapterRepository.UpdateResult.Saved)
        val launch                     = (if cancelsAtCommit then IO.unit else handoff).as(Scheduling.Queued)
        val updateChapter              = Mutex[IO].flatMap { mutex =>
          val manager = buildManager(
            refs,
            planningRead = AlbumRepository.PlanningResult.Found(current),
            chapterPhotos = photoListing,
            metadataWrite = update,
            scheduling = mutex.lock.surround(launch)
          )(using mutex)

          for
            worker       <- manager.update(albumId, chapter.id, name, countries = countryIds, visit, changedSource).flatTap(_ => IO.cede).start
            _            <- entered.get
            cancellation <- worker.cancel.start
            _            <- cancellation.join
            outcome      <- worker.join
            prepared     <- refs.preparations.get
            dispatched   <- refs.retirements.get
          yield
            assert(outcome.isCanceled)
            val intent = PhotoWriteIntent.Retirement(PhotoWriteIntentId(buildUuid(index = 10)), chapter.id, photo.id, photo.thumbnail.location)
            assertEquals(prepared, Vector((album = albumId, chapter = chapter.id, source = changedSource)))
            assertEquals(dispatched, Vector((album = albumId, retirements = Vector(intent))))
        }

        for
          control             <- TestControl.execute(updateChapter)
          _                   <- control.tick
          maybeWaitingOutcome <- control.results
          _                   <- release.complete(())
          _                   <- control.tick
          maybeImportOutcome  <- control.results
        yield
          assertEquals(maybeWaitingOutcome, None)
          assertEquals(maybeImportOutcome, Outcome.succeeded[Id, Throwable, Unit](()).some)
      }
    }

  test("should commit the complete creation plan before preparing or launching the import"):
    val refs       = Refs()
    val order      = NonEmptyList.of(newChapter.id, chapter.id)
    val countryIds = countries.map(_.id)
    val period     = Period.Dates(chapter.period)
    val current    = album.copy(chapters = Vector(chapter))
    val creation   = ChapterPlanner.CreationResult.Planned(newChapter, order)
    val save       = (refs.preparations.get, refs.launches.get).mapN { (prepared, launched) =>
      assertEquals(prepared, Vector.empty)
      assertEquals(launched, Vector.empty)
    }.as(ChapterRepository.CreateResult.Saved)

    def planCreation(request: CreationRequest) =
      IO {
        assertEquals(request, CreationRequest(current, newChapter.name, countryIds, period, newChapter.sourceFolder))
      }.as(creation)

    TestControl.executeEmbed:
      Mutex[IO].flatMap: mutex =>
        val scheduling = mutex.lock.surround(Scheduling.Queued.pure[IO])
        val manager    = buildManager(
          refs,
          planningRead = AlbumRepository.PlanningResult.Found(current),
          creationResult = planCreation,
          creationWrite = save,
          scheduling = scheduling
        )(using mutex)

        for
          result    <- manager.create(albumId, newChapter.name, countries = countryIds, period, newChapter.sourceFolder)
          creations <- refs.creations.get
          launches  <- refs.launches.get
        yield
          assertEquals(result, CreateResult.Created(newChapter.id, Scheduling.Queued))
          assertEquals(creations, Vector((album = albumId, chapter = newChapter, order = order)))
          assertEquals(launches, Vector(Request(albumId, newChapter.id, newChapter.sourceFolder, generation = BigInt(0))))

  test("should persist the planner's resolved edit and order with the requested countries and source"):
    val refs       = Refs()
    val current    = album.copy(chapters = Vector(chapter.copy(id = newChapter.id, sourceFolder = newChapter.sourceFolder), chapter))
    val countryIds = NonEmptyList.one(countries.head.id)
    val resolved   = VisitPeriod(firstDay = LocalDate.of(2026, 1, 1), days = 365)
    val order      = NonEmptyList.of(chapter.id, newChapter.id)
    val plan       = updatePlan.copy(period = resolved, order = order)
    val expected   = ChapterRepository.Update(albumId, chapter.id, chapter.destination.name, countryIds, resolved, chapter.sourceFolder, order)

    def planUpdate(request: UpdateRequest) =
      assertEquals(request, UpdateRequest(current, chapter.id, chapter.destination.name, Period.AlbumYear, chapter.sourceFolder))
      ChapterPlanner.UpdateResult.Planned(plan)

    val planningRead = AlbumRepository.PlanningResult.Found(current)
    Mutex[IO].flatMap: mutex =>
      val manager = buildManager(refs, planningRead = planningRead, updateResult = planUpdate)(using mutex)

      for
        result  <- manager.update(albumId, chapter.id, chapter.destination.name, countryIds, Period.AlbumYear, chapter.sourceFolder)
        updates <- refs.updates.get
      yield
        assertEquals(result, UpdateResult.Updated(Scheduling.NotRequested))
        assertEquals(updates, Vector(expected))

  test("should stop rejected and unavailable plans before persistence or import preparation"):
    val conflict         = ChapterConflict.FolderAssigned
    val rejectedPlanning = (
      creation = ChapterPlanner.CreationResult.Rejected(conflict),
      update = ChapterPlanner.UpdateResult.Rejected(conflict),
      expected = (created = CreateResult.Rejected(conflict), updated = UpdateResult.Rejected(conflict))
    )
    val failedPlanning = (
      creation = ChapterPlanner.CreationResult.Failed,
      update = ChapterPlanner.UpdateResult.ChapterNotFound,
      expected = (created = CreateResult.Failed, updated = UpdateResult.ChapterNotFound)
    )
    val scenarios = Vector(
      rejectedPlanning,
      failedPlanning
    )
    scenarios.traverse_ { case (creation, update, expected) =>
      val refs = Refs()
      Mutex[IO].flatMap: mutex =>
        val manager = buildManager(
          refs,
          creationResult = creation,
          updateResult = update
        )(using mutex)

        for
          created      <- manager.create(albumId, chapter.destination.name, countries.map(_.id), Period.AlbumYear, chapter.sourceFolder)
          updated      <- manager.update(albumId, chapter.id, chapter.destination.name, countries.map(_.id), Period.AlbumYear, chapter.sourceFolder)
          creations    <- refs.creations.get
          updates      <- refs.updates.get
          preparations <- refs.preparations.get
        yield
          assertEquals((created = created, updated = updated), expected)
          assertEquals(creations, Vector.empty)
          assertEquals(updates, Vector.empty)
          assertEquals(preparations, Vector.empty)
    }

  test("should prevent concurrent creations from assigning the same source"):
    val refs      = Refs()
    val committed = album.copy(chapters = Vector(chapter.copy(id = newChapter.id, sourceFolder = newChapter.sourceFolder)), spreadCount = 2)
    val order     = NonEmptyList.one(newChapter.id)
    val snapshot  = Ref.unsafe[IO, PlanningSnapshot](album)
    val read      = snapshot.get.flatMap(saved => IO.cede.as(AlbumRepository.PlanningResult.Found(saved)))
    val expected  = Vector(CreateResult.Created(newChapter.id, Scheduling.Queued), CreateResult.Rejected(ChapterConflict.FolderAssigned))

    def plan(request: CreationRequest) =
      val result: ChapterPlanner.CreationResult =
        if request.snapshot.chapters.isEmpty then ChapterPlanner.CreationResult.Planned(newChapter, order)
        else ChapterPlanner.CreationResult.Rejected(ChapterConflict.FolderAssigned)
      result.pure[IO]

    TestControl.executeEmbed:
      val save = snapshot.set(committed).as(ChapterRepository.CreateResult.Saved)

      Mutex[IO].flatMap: mutex =>
        val manager = buildManager(
          refs,
          planningRead = read,
          creationResult = plan,
          creationWrite = save
        )(using mutex)
        val create = manager.create(albumId, newChapter.name, countries.map(_.id), Period.Dates(chapter.period), newChapter.sourceFolder)

        for
          results   <- (create, create).parMapN((first, second) => Set(first, second))
          creations <- refs.creations.get
        yield
          assertEquals(results, expected.toSet)
          assertEquals(creations, Vector((albumId, newChapter, order)))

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
    val absentUpdate = (
      read = found,
      writes = (creation = absentWrites.creation, update = ChapterRepository.UpdateResult.ChapterNotFound),
      expected = (created = CreateResult.AlbumNotFound, updated = UpdateResult.ChapterNotFound)
    )
    val scenarios = Vector(
      (read = AlbumRepository.PlanningResult.NotFound, writes = saved, expected = missingAlbum),
      (read = AlbumRepository.PlanningResult.Failed(AlbumRepository.Failure.DatabaseFailure), writes = saved, expected = failed),
      (read = found, writes = absentWrites, expected = missingAlbum),
      (read = found, writes = failedWrites, expected = failed),
      absentUpdate,
      (read = found, writes = unknownCountries, expected = rejected)
    )
    scenarios.traverse_ { case (read, writes, expected) =>
      val refs = Refs()
      Mutex[IO].flatMap: mutex =>
        val manager = buildManager(
          refs,
          planningRead = read,
          creationWrite = writes.creation,
          metadataWrite = writes.update
        )(using mutex)

        for
          created      <- manager.create(albumId, name = "Kyoto", countries = countries.map(_.id), period, sourceFolder = "/photos/new")
          updated      <- manager.update(albumId, chapter.id, name = "Kyoto", countries = countries.map(_.id), period, sourceFolder = "/photos/new")
          preparations <- refs.preparations.get
          launches     <- refs.launches.get
        yield
          assertEquals((created = created, updated = updated), expected)
          assertEquals(preparations, Vector.empty)
          assertEquals(launches, Vector.empty)
    }

  test("should preserve saved creation when launch fails and resolve Refresh from the saved source"):
    val error      = new RuntimeException("scheduling failed")
    val countryIds = countries.map(_.id)
    val name       = chapter.destination.name
    val period     = Period.Dates(chapter.period)
    final case class Failure(preparation: IO[Unit], scheduling: Scheduling | IO[Scheduling], retirement: IO[Unit])
    val failures = Vector(
      Failure(IO.unit, scheduling = Scheduling.Failed, retirement = IO.unit),
      Failure(IO.unit, scheduling = error.raiseError[IO, Scheduling], retirement = IO.unit),
      Failure(error.raiseError[IO, Unit], scheduling = Scheduling.Queued, retirement = IO.unit),
      Failure(IO.unit, scheduling = Scheduling.Queued, retirement = error.raiseError[IO, Unit])
    )

    failures.traverse_ { failure =>
      val refs    = Refs()
      val listing = PhotoRepository.ListResult.Listed(photos = Vector(photo))
      Mutex[IO].flatMap: mutex =>
        val manager = buildManager(
          refs,
          planningRead = savedChapterPlanning,
          preparation = failure.preparation,
          scheduling = failure.scheduling,
          retirement = failure.retirement,
          chapterPhotos = listing
        )(using mutex)

        for
          createResult  <- manager.create(albumId, name = "Kyoto", countries = countryIds, period, sourceFolder = "/photos/new")
          refreshResult <- manager.refresh(chapter.id)
          updateResult  <- manager.update(albumId, chapter.id, name, countries = countryIds, period, sourceFolder = "/photos/changed")
          preparations  <- refs.preparations.get
          retirements   <- refs.retirements.get
        yield
          assertEquals(createResult, CreateResult.Created(ChapterId(buildUuid(index = 10)), Scheduling.Failed))
          assertEquals(refreshResult, RefreshResult.Scheduled(Scheduling.Failed))
          assertEquals(updateResult, UpdateResult.Updated(Scheduling.Failed))
          val intent        = PhotoWriteIntent.Retirement(PhotoWriteIntentId(buildUuid(index = 10)), chapter.id, photo.id, photo.thumbnail.location)
          val noRetirements = (album = albumId, retirements = Vector.empty[PhotoWriteIntent.Retirement])
          assertEquals(retirements, Vector(noRetirements, noRetirements, (album = albumId, retirements = Vector(intent))))
          val expectedPreparations = Vector(
            (album = albumId, chapter = ChapterId(buildUuid(index = 10)), source = "/photos/new": PhotoSource),
            (album = albumId, chapter = chapter.id, source = chapter.sourceFolder),
            (album = albumId, chapter = chapter.id, source = "/photos/changed": PhotoSource)
          )
          assertEquals(preparations, expectedPreparations)
    }

  test("should report missing and unavailable saved sources without preparing an import"):
    Vector[(source: ChapterRepository.SourceResult | IO[ChapterRepository.SourceResult], expected: RefreshResult)](
      (source = ChapterRepository.SourceResult.ChapterNotFound, expected = RefreshResult.ChapterNotFound),
      (source = ChapterRepository.SourceResult.Failed, expected = RefreshResult.Failed),
      (source = new IllegalStateException("Source lookup failed").raiseError[IO, ChapterRepository.SourceResult], expected = RefreshResult.Failed)
    ).traverse_ { case (source, expected) =>
      val refs = Refs()

      for
        manager  <- Mutex[IO].map(mutex => buildManager(refs, sourceRead = source)(using mutex))
        result   <- manager.refresh(chapter.id)
        prepared <- refs.preparations.get
      yield
        assertEquals(result, expected)
        assertEquals(prepared, Vector.empty)
    }

  test("should launch refresh from the saved source after releasing coordination"):
    val refs    = Refs()
    val request = Request(albumId, chapter.id, chapter.sourceFolder, generation = BigInt(0))
    val source  = ChapterRepository.SourceResult.Found(albumId, chapter.sourceFolder)

    TestControl.executeEmbed:
      Mutex[IO].flatMap: mutex =>
        val scheduling = mutex.lock.surround(Scheduling.Queued.pure[IO])
        val manager    = buildManager(refs, sourceRead = source, scheduling = scheduling)(using mutex)

        for
          result   <- manager.refresh(chapter.id)
          launches <- refs.launches.get
        yield
          assertEquals(result, RefreshResult.Scheduled(Scheduling.Queued))
          assertEquals(launches, Vector(request))

  test("should save description alone with exact text and explicit outcomes without metadata or import work"):
    val failure = new IllegalStateException("Description write rejected")
    val cases   = Vector(
      ChapterRepository.SaveDescriptionResult.Saved           -> SaveDescriptionResult.Saved,
      ChapterRepository.SaveDescriptionResult.AlbumNotFound   -> SaveDescriptionResult.AlbumNotFound,
      ChapterRepository.SaveDescriptionResult.ChapterNotFound -> SaveDescriptionResult.ChapterNotFound,
      ChapterRepository.SaveDescriptionResult.Failed(failure) -> SaveDescriptionResult.Failed,
      ChapterRepository.SaveDescriptionResult.Uncertain       -> SaveDescriptionResult.Uncertain
    )

    cases.traverse_ { case (response, expected) =>
      val refs = Refs()

      for
        manager      <- Mutex[IO].map(mutex => buildManager(refs, descriptionWrite = response)(using mutex))
        saved        <- manager.saveDescription(albumId, chapter.id, text = "日本\nVacanță")
        cleared      <- manager.saveDescription(albumId, chapter.id, text = "")
        writes       <- refs.descriptions.get
        updates      <- refs.updates.get
        preparations <- refs.preparations.get
        launches     <- refs.launches.get
      yield
        assertEquals(Vector(saved, cleared), Vector(expected, expected))
        assertEquals(writes, Vector((albumId, chapter.id, "日本\nVacanță"), (albumId, chapter.id, "")))
        assertEquals(updates, Vector.empty)
        assertEquals(preparations, Vector.empty)
        assertEquals(launches, Vector.empty)
    }

  test("should report uncertain description acknowledgement without retrying the mutation"):
    val refs                = Refs()
    val lostAcknowledgement = new IllegalStateException("Lost acknowledgement").raiseError[IO, ChapterRepository.SaveDescriptionResult]

    for
      manager <- Mutex[IO].map(mutex => buildManager(refs, descriptionWrite = lostAcknowledgement)(using mutex))
      result  <- manager.saveDescription(albumId, chapter.id, text = "Saved?")
      writes  <- refs.descriptions.get
    yield
      assertEquals(result, SaveDescriptionResult.Uncertain)
      assertEquals(writes, Vector((albumId, chapter.id, "Saved?")))

  test("should save descriptions within authoritative mutation coordination without reacquiring its mutex"):
    TestControl.executeEmbed:
      val refs = Refs()
      val text = "Protected description"

      Mutex[IO].flatMap: mutex =>
        val manager = buildManager(refs)(using mutex)

        for
          result       <- mutex.lock.surround(manager.saveDescription(albumId, chapter.id, text))
          descriptions <- refs.descriptions.get
        yield
          assertEquals(result, SaveDescriptionResult.Saved)
          assertEquals(descriptions, Vector((album = albumId, chapter = chapter.id, text = text)))

  test("should finish the description transaction handoff before honoring cancellation"):
    TestControl.executeEmbed:
      val refs           = Refs()
      val handoffSignals = (Deferred[IO, Unit], Deferred[IO, Unit], Deferred[IO, Unit], Deferred[IO, Unit]).tupled

      handoffSignals.flatMap { case (entered, release, committed, cancelStarted) =>
        val committing = entered.complete(()).void >> release.get >> committed.complete(()).as(ChapterRepository.SaveDescriptionResult.Saved)

        for
          manager      <- Mutex[IO].map(mutex => buildManager(refs, descriptionWrite = committing)(using mutex))
          worker       <- manager.saveDescription(albumId, chapter.id, text = "Description").start
          _            <- entered.get
          cancellation <- (cancelStarted.complete(()).void >> worker.cancel).start
          _            <- cancelStarted.get >> IO.cede
          _            <- release.complete(())
          _            <- cancellation.join
          maybeCommit  <- committed.tryGet
        yield assertEquals(maybeCommit, ().some)
      }

  private def savedChapterPlanning = AlbumRepository.PlanningResult.Found(album.copy(chapters = Vector(chapter)))

  private def buildUuid(index: Long) = new UUID(0L, index)

  final private case class Refs():
    val descriptions: Ref[IO, Vector[(album: AlbumId, chapter: ChapterId, text: String)]]                                   = Ref.unsafe(Vector.empty)
    val retirements: Ref[IO, Vector[(album: AlbumId, retirements: Vector[PhotoWriteIntent.Retirement])]]                    = Ref.unsafe(Vector.empty)
    val journalEntries: Ref[IO, Vector[PhotoWriteIntent]]                                                                   = Ref.unsafe(Vector.empty)
    val removals: Ref[IO, Vector[PhotoId]]                                                                                  = Ref.unsafe(Vector.empty)
    val suspensions: Ref[IO, Vector[ChapterId]]                                                                             = Ref.unsafe(Vector.empty)
    val preparations: Ref[IO, Vector[(album: AlbumId, chapter: ChapterId, source: PhotoSource)]]                            = Ref.unsafe(Vector.empty)
    val launches: Ref[IO, Vector[Request]]                                                                                  = Ref.unsafe(Vector.empty)
    val creations: Ref[IO, Vector[(album: AlbumId, chapter: ChapterRepository.NewChapter, order: NonEmptyList[ChapterId])]] = Ref.unsafe(Vector.empty)

    val updates: Ref[IO, Vector[ChapterRepository.Update]] = Ref.unsafe(Vector.empty)

  final private case class CreationRequest(
      snapshot: PlanningSnapshot,
      name: DestinationName,
      countries: NonEmptyList[CountryId],
      period: Period,
      source: PhotoSource
  )

  final private case class UpdateRequest(snapshot: PlanningSnapshot, chapter: ChapterId, name: DestinationName, period: Period, source: PhotoSource)

  private def buildManager(
      refs: Refs,
      planningRead: AlbumRepository.PlanningResult | IO[AlbumRepository.PlanningResult] = AlbumRepository.PlanningResult.Found(album),
      sourceRead: ChapterRepository.SourceResult | IO[ChapterRepository.SourceResult] =
        ChapterRepository.SourceResult.Found(albumId, chapter.sourceFolder),
      creationWrite: ChapterRepository.CreateResult | IO[ChapterRepository.CreateResult] = ChapterRepository.CreateResult.Saved,
      metadataWrite: ChapterRepository.UpdateResult | IO[ChapterRepository.UpdateResult] = ChapterRepository.UpdateResult.Saved,
      descriptionWrite: ChapterRepository.SaveDescriptionResult | IO[ChapterRepository.SaveDescriptionResult] =
        ChapterRepository.SaveDescriptionResult.Saved,
      creationResult: ChapterPlanner.CreationResult | (CreationRequest => IO[ChapterPlanner.CreationResult]) =
        ChapterPlanner.CreationResult.Planned(newChapter, NonEmptyList.one(newChapter.id)),
      updateResult: ChapterPlanner.UpdateResult | (UpdateRequest => ChapterPlanner.UpdateResult) = ChapterPlanner.UpdateResult.Planned(updatePlan),
      preparation: IO[Unit] = IO.unit,
      scheduling: Scheduling | IO[Scheduling] = Scheduling.Queued,
      retirement: IO[Unit] = IO.unit,
      chapterPhotos: PhotoRepository.ListResult | IO[PhotoRepository.ListResult] = PhotoRepository.ListResult.Listed(photos = Vector.empty[Photo]),
      journalWrite: PhotoRepository.RecordWriteResult = PhotoRepository.RecordWriteResult.Recorded,
      removal: PhotoRepository.WriteResult | IO[PhotoRepository.WriteResult] = PhotoRepository.WriteResult.Applied
  )(using Mutex[IO]) =
    given Logger[IO] = Slf4jLogger.getLogger[IO]
    given IdGenerator[IO] with
      override def generateId: IO[UUID] = buildUuid(index = 10L).pure[IO]
    val albums = new AlbumRepository[IO]:
      override def saveSynopsis(value: AlbumId, text: String): IO[AlbumRepository.SaveSynopsisResult] =
        new AssertionError("Unexpected synopsis save").raiseError[IO, AlbumRepository.SaveSynopsisResult]
      override def saveAuthors(value: AlbumId, authors: AlbumAuthors): IO[AlbumRepository.SaveAuthorsResult] =
        new AssertionError("Unexpected authors save").raiseError[IO, AlbumRepository.SaveAuthorsResult]
      override def readPlanning(album: AlbumId): IO[AlbumRepository.PlanningResult] =
        if album.value === albumId.value then
          planningRead match
            case value: AlbumRepository.PlanningResult      => value.pure[IO]
            case effect: IO[AlbumRepository.PlanningResult] => effect
        else new AssertionError(s"Unexpected planning read for ${album.value}").raiseError[IO, AlbumRepository.PlanningResult]
      override def list(offset: Int, limit: Int): IO[AlbumRepository.ListResult] =
        new AssertionError("Unexpected list").raiseError[IO, AlbumRepository.ListResult]
      override def create(value: Album, cover: Cover): IO[AlbumRepository.CreateResult] =
        new AssertionError("Unexpected album creation").raiseError[IO, AlbumRepository.CreateResult]
      override def rename(value: AlbumId, title: AlbumTitle): IO[AlbumRepository.RenameResult] =
        new AssertionError("Unexpected album rename").raiseError[IO, AlbumRepository.RenameResult]
    val repository = new ChapterRepository.Metadata[IO]:
      override def saveDescription(
          parent: AlbumId,
          id: ChapterId,
          text: String
      ): IO[ChapterRepository.SaveDescriptionResult] =
        val command = (album = parent, chapter = id, text = text)
        refs.descriptions.update(_ :+ command) >> {
          descriptionWrite match
            case value: ChapterRepository.SaveDescriptionResult      => value.pure[IO]
            case effect: IO[ChapterRepository.SaveDescriptionResult] => effect
        }
      override def findSource(id: ChapterId): IO[ChapterRepository.SourceResult] =
        if id.value === chapter.id.value then
          sourceRead match
            case value: ChapterRepository.SourceResult      => value.pure[IO]
            case effect: IO[ChapterRepository.SourceResult] => effect
        else new AssertionError(s"Unexpected source lookup for ${id.value}").raiseError[IO, ChapterRepository.SourceResult]
      override def create(
          parent: AlbumId,
          chapter: ChapterRepository.NewChapter,
          order: NonEmptyList[ChapterId]
      ): IO[ChapterRepository.CreateResult] =
        val command = (album = parent, chapter = chapter, order = order)
        refs.creations.update(_ :+ command) >> {
          creationWrite match
            case value: ChapterRepository.CreateResult      => value.pure[IO]
            case effect: IO[ChapterRepository.CreateResult] => effect
        }
      override def update(command: ChapterRepository.Update): IO[ChapterRepository.UpdateResult] =
        refs.updates.update(_ :+ command) >> {
          metadataWrite match
            case value: ChapterRepository.UpdateResult      => value.pure[IO]
            case effect: IO[ChapterRepository.UpdateResult] => effect
        }
    given Transaction[IO, IO] with
      override def run[A](program: IO[A]): IO[A]     = program
      override def resolve[A](program: IO[A]): IO[A] = program
    val imports = new ChapterPhotoImporter[IO]:
      override def prepare(parent: AlbumId, id: ChapterId, source: PhotoSource): IO[Request] =
        val command = (album = parent, chapter = id, source = source)
        refs.preparations.update(_ :+ command) >> preparation.as(Request(parent, id, source, generation = BigInt(0)))
      override def launch(request: Request): IO[Scheduling] =
        refs.launches.update(_ :+ request) >> {
          scheduling match
            case value: Scheduling      => value.pure[IO]
            case effect: IO[Scheduling] => effect
        }
      override def retirePhotos(parent: AlbumId, retirements: Vector[PhotoWriteIntent.Retirement]): IO[Unit] =
        val command = (album = parent, retirements = retirements)
        refs.retirements.update(_ :+ command) >> retirement
      override def suspend(id: ChapterId): IO[Unit]                 = refs.suspensions.update(_ :+ id)
      override def readOutcome(id: ChapterId): IO[ExecutionOutcome] =
        new AssertionError("Unexpected import outcome lookup").raiseError[IO, ExecutionOutcome]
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
        if id.value === chapter.id.value then
          chapterPhotos match
            case value: PhotoRepository.ListResult      => value.pure[IO]
            case effect: IO[PhotoRepository.ListResult] => effect
        else new AssertionError(s"Unexpected photo inventory for ${id.value}").raiseError[IO, PhotoRepository.ListResult]
      override def save(photo: Photo): IO[PhotoRepository.WriteResult] =
        new AssertionError("Unexpected photo save").raiseError[IO, PhotoRepository.WriteResult]
      override def remove(id: PhotoId): IO[PhotoRepository.WriteResult] =
        refs.removals.update(_ :+ id) >> {
          removal match
            case value: PhotoRepository.WriteResult      => value.pure[IO]
            case effect: IO[PhotoRepository.WriteResult] => effect
        }
      override def recordWrite(intent: PhotoWriteIntent): IO[PhotoRepository.RecordWriteResult] =
        refs.journalEntries.update(_ :+ intent).as(journalWrite)
      override def completeWrite(id: PhotoWriteIntentId): IO[PhotoRepository.CompleteWriteResult] =
        new AssertionError("Unexpected completion").raiseError[IO, PhotoRepository.CompleteWriteResult]
      override def listUnfinishedWrites: IO[PhotoRepository.ListUnfinishedWritesResult] =
        new AssertionError("Unexpected global listing").raiseError[IO, PhotoRepository.ListUnfinishedWritesResult]
    val planner = new ChapterPlanner[IO]:
      override def planCreation(
          saved: PlanningSnapshot,
          name: DestinationName,
          countries: NonEmptyList[CountryId],
          period: Period,
          folder: PhotoSource
      ): IO[ChapterPlanner.CreationResult] =
        creationResult match
          case result: ChapterPlanner.CreationResult                           => result.pure[IO]
          case respond: (CreationRequest => IO[ChapterPlanner.CreationResult]) => respond(CreationRequest(saved, name, countries, period, folder))
      override def planUpdate(
          saved: PlanningSnapshot,
          id: ChapterId,
          name: DestinationName,
          period: Period,
          folder: PhotoSource
      ): ChapterPlanner.UpdateResult =
        updateResult match
          case result: ChapterPlanner.UpdateResult                     => result
          case respond: (UpdateRequest => ChapterPlanner.UpdateResult) => respond(UpdateRequest(saved, id, name, period, folder))
    ChapterMetadataManager.make(albums, repository, planner, imports, photoRepository)
