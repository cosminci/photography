package photography.usecases.chapter
import cats.data.NonEmptyList
import cats.effect.IO
import cats.effect.std.Queue
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import photography.capabilities.IdGenerator
import photography.domain.album.*
import photography.domain.layout.*
import photography.ports.album.AlbumRepository
import photography.ports.album.AlbumRepository.PlanningSnapshot
import photography.ports.chapter.ChapterRepository
import photography.ports.spread.SpreadTemplateRepository
import photography.ports.spread.SpreadTemplateRepository.{ListAlbumStartTemplatesResult, ListChapterStartTemplatesResult}
import photography.usecases.chapter.ChapterMetadataManager.{Details, Period}
import photography.usecases.chapter.ChapterPlanner.{CreationResult, UpdateResult, UpdateState}

import java.nio.file.Path
import java.time.LocalDate
import java.util.UUID

final class ChapterPlannerComponentTest extends CatsEffectSuite:
  test("should plan a complete empty opening from the first template and resolve Home to the album year"):
    val countryIds = NonEmptyList.of(CountryId(new UUID(0L, 2L)), CountryId(new UUID(0L, 6L)))
    val fullPage   = SlotBox(x = 0.0, y = 0.0, width = 100.0, height = 100.0)
    val insetBox   = SlotBox(x = 10.0, y = 20.0, width = 30.0, height = 40.0)
    val first      =
      SpreadTemplate.ChapterStart(SpreadTemplateId(new UUID(0L, 3L)), name = "Opening", photoSlots = Vector(fullPage, insetBox), textSlot = fullPage)
    val second     = first.copy(id = SpreadTemplateId(new UUID(0L, 30L)), textSlot = insetBox)
    val openings   = ListChapterStartTemplatesResult.Listed(NonEmptyList.of(first, second))
    val photoSlots = Vector(
      SpreadSlot.Photo(PhotoSpreadSlotId(new UUID(0L, 3L)), fullPage, bleed = Set.empty),
      SpreadSlot.Photo(PhotoSpreadSlotId(new UUID(0L, 4L)), insetBox, bleed = Set.empty)
    )
    val expectedOpening = Spread.ChapterStart(
      SpreadId(new UUID(0L, 2L)),
      first.id,
      photoSlots,
      textSlot = SpreadSlot.Text(TextSpreadSlotId(new UUID(0L, 5L)), fullPage),
      placements = Vector.empty[SpreadPlacement]
    )

    Vector((2024: AlbumYear, 366: VisitDays), (2026: AlbumYear, 365: VisitDays)).traverse_ { case (year, days) =>
      val ids    = (1L to 5L).map(value => new UUID(0L, value)).toVector
      val period = VisitPeriod(firstDay = LocalDate.of(year, 1, 1), days = days)
      val album  = PlanningSnapshot(year, chapters = Vector.empty[ChapterMetadata], spreadCount = 1)
      val home   = ChapterRepository.NewChapter(
        ChapterId(new UUID(0L, 1L)),
        ChapterRepository.Details(name = "Home", countries = countryIds, period, sourceFolder = "/photos/home"),
        opening = expectedOpening
      )

      Queue.unbounded[IO, UUID].flatMap: openingIds =>
        val generatedId = openingIds.tryTake.flatMap(_.liftTo[IO](new AssertionError("Unarranged opening ID")))
        val planner     = buildPlanner(Map(albumId -> album), chapterStartTemplates = openings.pure[IO], generatedId = generatedId)

        val plan = planner.planCreation(albumId, Details(name = "Home", countries = countryIds, Period.AlbumYear, sourceFolder = "/photos/home"))
        (ids.traverse_(openingIds.offer) >> plan).map: result =>
          assertEquals(result, CreationResult.Planned(home, order = NonEmptyList.one(home.id)))
    }

  private def country   = Country(CountryId(new UUID(0L, 2L)), code = "JP", name = "Japan", AbsoluteLocation(Path.of("/flags/jp.svg")))
  private def countries = NonEmptyList.of(country.id, CountryId(new UUID(0L, 6L)))
  private def box       = SlotBox(x = 0.0, y = 0.0, width = 100.0, height = 100.0)
  private def template  =
    SpreadTemplate.ChapterStart(SpreadTemplateId(new UUID(0L, 3L)), name = "Opening", photoSlots = Vector(box), textSlot = box)
  private def opening = Spread.ChapterStart(
    SpreadId(new UUID(0L, 2L)),
    template.id,
    photoSlots = Vector(SpreadSlot.Photo(PhotoSpreadSlotId(new UUID(0L, 3L)), box, bleed = Set.empty)),
    textSlot = SpreadSlot.Text(TextSpreadSlotId(new UUID(0L, 4L)), box),
    placements = Vector.empty[SpreadPlacement]
  )
  private def chapter =
    val destination = Destination(name = "Kyoto", countries = NonEmptyList.one(country))
    val period      = VisitPeriod(firstDay = LocalDate.of(2026, 5, 1), days = 2)
    ChapterMetadata(
      ChapterId(new UUID(0L, 7L)),
      destination,
      period,
      sourceFolder = "/photos/kyoto",
      description = ""
    )
  private def newChapter = ChapterRepository.NewChapter(
    ChapterId(new UUID(0L, 1L)),
    ChapterRepository.Details(name = "Kyoto", countries, chapter.period, sourceFolder = "/photos/new"),
    opening
  )

  test("should resolve edits to Home against both leap and ordinary album years"):
    Vector((2024: AlbumYear, 366: VisitDays), (2026: AlbumYear, 365: VisitDays)).traverse_ { case (year, days) =>
      val period  = VisitPeriod(firstDay = LocalDate.of(year, 1, 1), days = days)
      val home    = chapter.copy(destination = chapter.destination.copy(name = "Home"), period = period)
      val saved   = PlanningSnapshot(year, chapters = Vector(home), spreadCount = 2)
      val planner = buildPlanner(Map(albumId -> saved))

      planner.planUpdate(albumId, home.id, Details(name = "Home", countries, Period.AlbumYear, home.sourceFolder)).map: result =>
        assertEquals(result, UpdateResult.Planned(ChapterPlanner.UpdatePlan(home.sourceFolder, period, order = NonEmptyList.one(home.id))))
    }

  test("should plan edits from saved identity and source facts without conflicting with the edited chapter"):
    val chapters      = Vector(chapter)
    val kyoto         = Details(name = "Kyoto", countries, Period.Dates(chapter.period), chapter.sourceFolder)
    val expectedOrder = NonEmptyList.one(chapter.id)
    val expected      = ChapterPlanner.UpdatePlan(chapter.sourceFolder, chapter.period, order = expectedOrder)
    val album         = PlanningSnapshot(year = 2026, chapters = chapters, spreadCount = 2)
    val home          = chapter.copy(destination = chapter.destination.copy(name = "Home"))
    val empty         = buildAlbumId(index = 2L)
    val ordinary      = buildAlbumId(index = 3L)
    val homeAlbum     = buildAlbumId(index = 4L)
    val snapshots     = Map(
      albumId   -> album,
      empty     -> album.copy(chapters = Vector.empty[ChapterMetadata]),
      ordinary  -> album.copy(chapters = Vector(chapter)),
      homeAlbum -> album.copy(chapters = Vector(home))
    )
    val planner         = buildPlanner(snapshots)
    val typeChangeEdits = Vector((ordinary, chapter, "Home": DestinationName), (homeAlbum, home, "Kyoto": DestinationName))
    val typeChangePlans = typeChangeEdits.traverse { case (saved, existing, name) =>
      planner.planUpdate(saved, existing.id, Details(name, countries, Period.AlbumYear, sourceFolder = "/photos/new"))
    }

    for
      unchanged   <- planner.planUpdate(albumId, chapter.id, kyoto)
      changed     <- planner.planUpdate(albumId, chapter.id, kyoto.copy(sourceFolder = "/photos/new"))
      missing     <- planner.planUpdate(empty, chapter.id, kyoto)
      typeChanges <- typeChangePlans
    yield
      assertEquals(unchanged, UpdateResult.Planned(expected))
      assertEquals(changed, UpdateResult.Planned(expected))
      assertEquals(missing, UpdateResult.ChapterNotFound)
      assertEquals(typeChanges, Vector.fill(2)(UpdateResult.Rejected(ChapterConflict.TypeChange)))

  test("should order ordinary chapters by start, duration and identity before Home"):
    val shorter  = chapter.copy(id = ChapterId(new UUID(0L, 8L)), period = chapter.period.copy(days = 1))
    val tied     = shorter.copy(id = ChapterId(new UUID(0L, 9L)))
    val later    = chapter.copy(id = ChapterId(new UUID(0L, 10L)), period = chapter.period.copy(firstDay = LocalDate.of(2026, 5, 2)))
    val home     = chapter.copy(id = ChapterId(new UUID(0L, 11L)), destination = chapter.destination.copy(name = "Home"))
    val chapters = Vector(home, later, tied, chapter, shorter)
    val expected = NonEmptyList.of(shorter.id, tied.id, chapter.id, later.id, home.id)
    val album    = PlanningSnapshot(year = 2026, chapters = chapters, spreadCount = 6)

    val ids = (1L to 4L).map(value => new UUID(0L, value)).toVector

    Queue.unbounded[IO, UUID].flatMap: openingIds =>
      val generatedId = openingIds.tryTake.flatMap(_.liftTo[IO](new AssertionError("Unarranged opening ID")))
      val planner     = buildPlanner(Map(albumId -> album), generatedId = generatedId)
      val details     = Details(name = "Kyoto", countries, Period.Dates(chapter.period), sourceFolder = "/photos/new")
      val update      = planner.planUpdate(albumId, chapter.id, details)

      val plan = planner.planCreation(albumId, details)
      (ids.traverse_(openingIds.offer) >> (plan, update).tupled).map:
        case (CreationResult.Planned(created, order), result) =>
          assertEquals(order, NonEmptyList.of(shorter.id, tied.id, created.id, chapter.id, later.id, home.id))
          assertEquals(result, UpdateResult.Planned(ChapterPlanner.UpdatePlan(chapter.sourceFolder, chapter.period, order = expected)))
        case other => fail(s"Expected an ordered creation plan, got $other")

  test("should prioritize Home conflicts over occupied sources for creation and edits"):
    val edited    = chapter.copy(id = ChapterId(new UUID(0L, 20L)), sourceFolder = "/photos/edited")
    val fullYear  = VisitPeriod(LocalDate.of(2026, 1, 1), days = 365)
    val home      = edited.copy(destination = edited.destination.copy(name = "Home"), period = chapter.period.copy(days = 365))
    val leapHome  = home.copy(period = fullYear.copy(days = 366))
    val scenarios = Vector(
      (existing = chapter, proposed = home, conflict = ChapterConflict.HomePeriodMismatch),
      (existing = chapter, proposed = leapHome, conflict = ChapterConflict.HomePeriodMismatch),
      (existing = chapter, proposed = edited, conflict = ChapterConflict.FolderAssigned),
      (existing = chapter.copy(destination = home.destination, period = fullYear), proposed = home, conflict = ChapterConflict.HomeExists)
    )

    scenarios.traverse_ { case (existing, proposed, conflict) =>
      val album   = PlanningSnapshot(year = 2026, chapters = Vector(existing), spreadCount = 2)
      val edited  = buildAlbumId(index = 2L)
      val saved   = album.chapters :+ proposed.copy(period = fullYear)
      val planner = buildPlanner(Map(albumId -> album, edited -> album.copy(chapters = saved)))
      val details = Details(proposed.destination.name, countries, Period.Dates(proposed.period), existing.sourceFolder)

      for
        actual     <- planner.planCreation(albumId, details)
        updatePlan <- planner.planUpdate(edited, proposed.id, details)
      yield
        assertEquals(actual, CreationResult.Rejected(conflict))
        assertEquals(updatePlan, UpdateResult.Rejected(conflict))
    }

  test("should admit the last opening but keep edits available at capacity"):
    val album     = PlanningSnapshot(year = 2026, chapters = Vector(chapter), spreadCount = 64)
    val period    = Period.Dates(chapter.period)
    val fullAlbum = album.copy(spreadCount = 65)
    val expected  = UpdateResult.Planned(ChapterPlanner.UpdatePlan(chapter.sourceFolder, chapter.period, NonEmptyList.one(chapter.id)))

    val ids = Vector(newChapter.id.value, opening.id.value, new UUID(0L, 3L), opening.textSlot.id.value)

    Queue.unbounded[IO, UUID].flatMap: openingIds =>
      val generatedId = openingIds.tryTake.flatMap(_.liftTo[IO](new AssertionError("Unarranged opening ID")))
      val full        = buildAlbumId(index = 2L)
      val planner     = buildPlanner(Map(albumId -> album, full -> fullAlbum), generatedId = generatedId)
      val kyoto       = Details(name = "Kyoto", countries, period, sourceFolder = "/photos/new")

      for
        _        <- ids.traverse_(openingIds.offer)
        admitted <- planner.planCreation(albumId, kyoto)
        rejected <- planner.planCreation(full, Details(name = "Home", countries, period, sourceFolder = chapter.sourceFolder))
        edit     <- planner.planUpdate(full, chapter.id, kyoto)
      yield
        assertEquals(admitted, CreationResult.Planned(newChapter, NonEmptyList.of(newChapter.id, chapter.id)))
        assertEquals(rejected, CreationResult.Rejected(ChapterConflict.AtCapacity))
        assertEquals(edit, expected)

  test("should report unavailable opening templates instead of producing a partial plan"):
    val unavailable = ListChapterStartTemplatesResult.Failed(SpreadTemplateRepository.Failure.DatabaseFailure)
    val album       = PlanningSnapshot(year = 2026, chapters = Vector.empty[ChapterMetadata], spreadCount = 1)
    val planner     = buildPlanner(Map(albumId -> album), unavailable.pure[IO])

    planner.planCreation(albumId, Details(name = "Kyoto", countries, Period.Dates(chapter.period), chapter.sourceFolder))
      .map(actual => assertEquals(actual, CreationResult.Failed))

  test("should report missing and unavailable albums instead of planning"):
    val missing     = buildAlbumId(index = 2L)
    val unavailable = buildAlbumId(index = 3L)
    val failed      = AlbumRepository.PlanningResult.Failed(AlbumRepository.Failure.DatabaseFailure)
    val planner     = buildPlanner(Map.empty, readings = Map(missing -> AlbumRepository.PlanningResult.NotFound, unavailable -> failed))
    val details     = Details(name = "Kyoto", countries, Period.Dates(chapter.period), chapter.sourceFolder)
    val scenarios   = Vector(
      (album = missing, creation = CreationResult.AlbumNotFound, update = UpdateResult.AlbumNotFound),
      (album = unavailable, creation = CreationResult.Failed, update = UpdateResult.Failed)
    )

    scenarios.traverse_ { case (album, creation, update) =>
      for
        created <- planner.planCreation(album, details)
        updated <- planner.planUpdate(album, chapter.id, details)
      yield
        assertEquals(created, creation)
        assertEquals(updated, update)
    }

  test("should confirm an update only when the saved details and order match it"):
    val details   = ChapterRepository.Details(name = "Kyoto", NonEmptyList.one(country.id), chapter.period, chapter.sourceFolder)
    val command   = ChapterRepository.Update(albumId, chapter.id, details, NonEmptyList.one(chapter.id))
    val other     = chapter.copy(id = ChapterId(new UUID(0L, 8L)))
    val relocated = chapter.copy(sourceFolder = "/photos/elsewhere")
    val album     = PlanningSnapshot(year = 2026, chapters = Vector(chapter), spreadCount = 2)
    val failed    = AlbumRepository.PlanningResult.Failed(AlbumRepository.Failure.DatabaseFailure)
    val moved     = AlbumRepository.PlanningResult.Found(album.copy(chapters = Vector(relocated)))
    val reordered = AlbumRepository.PlanningResult.Found(album.copy(chapters = Vector(other, chapter)))
    val absent    = AlbumRepository.PlanningResult.Found(album.copy(chapters = Vector(other)))
    val scenarios = Vector(
      (saved = AlbumRepository.PlanningResult.Found(album), expected = UpdateState.Applied),
      (saved = moved, expected = UpdateState.NotApplied("/photos/elsewhere")),
      (saved = reordered, expected = UpdateState.NotApplied(chapter.sourceFolder)),
      (saved = absent, expected = UpdateState.Unknown),
      (saved = AlbumRepository.PlanningResult.NotFound, expected = UpdateState.Unknown),
      (saved = failed, expected = UpdateState.Unknown)
    )

    scenarios.traverse_ { case (saved, expected) =>
      buildPlanner(Map.empty, readings = Map(albumId -> saved)).confirmUpdate(command).map(actual => assertEquals(actual, expected))
    }

  private def albumId                   = buildAlbumId(index = 1L)
  private def buildAlbumId(index: Long) = AlbumId(new UUID(1L, index))

  private def buildPlanner(
      snapshots: Map[AlbumId, PlanningSnapshot],
      chapterStartTemplates: IO[ListChapterStartTemplatesResult] = ListChapterStartTemplatesResult.Listed(NonEmptyList.one(template)).pure[IO],
      generatedId: IO[UUID] = new AssertionError("Unexpected chapter ID generation").raiseError[IO, UUID],
      readings: Map[AlbumId, AlbumRepository.PlanningResult] = Map.empty
  ) =
    given IdGenerator[IO] with
      override def generateId: IO[UUID] = generatedId
    val templates = new SpreadTemplateRepository[IO]:
      override def listPhotosOnlyTemplates: IO[SpreadTemplateRepository.ListPhotosOnlyTemplatesResult] =
        new AssertionError("Unexpected photo templates").raiseError[IO, SpreadTemplateRepository.ListPhotosOnlyTemplatesResult]
      override def findTemplate(id: SpreadTemplateId): IO[SpreadTemplateRepository.FindTemplateResult] =
        new AssertionError("Unexpected template lookup").raiseError[IO, SpreadTemplateRepository.FindTemplateResult]
      override def listAlbumStartTemplates: IO[ListAlbumStartTemplatesResult] =
        new AssertionError("Unexpected album templates").raiseError[IO, ListAlbumStartTemplatesResult]
      override def listChapterStartTemplates: IO[ListChapterStartTemplatesResult] = chapterStartTemplates
    val saved = snapshots.map { case (id, snapshot) => id.value -> AlbumRepository.PlanningResult.Found(snapshot) } ++
      readings.map { case (id, result) => id.value -> result }
    val albums = new AlbumRepository[IO]:
      override def saveSynopsis(value: AlbumId, text: String): IO[AlbumRepository.SaveSynopsisResult] =
        new AssertionError("Unexpected synopsis save").raiseError[IO, AlbumRepository.SaveSynopsisResult]
      override def saveAuthors(value: AlbumId, authors: AlbumAuthors): IO[AlbumRepository.SaveAuthorsResult] =
        new AssertionError("Unexpected authors save").raiseError[IO, AlbumRepository.SaveAuthorsResult]
      override def readPlanning(album: AlbumId): IO[AlbumRepository.PlanningResult] =
        saved.get(album.value).liftTo[IO](new AssertionError(s"Unexpected planning read for ${album.value}"))
      override def list(offset: Int, limit: Int): IO[AlbumRepository.ListResult] =
        new AssertionError("Unexpected list").raiseError[IO, AlbumRepository.ListResult]
      override def create(value: Album, cover: Cover): IO[AlbumRepository.CreateResult] =
        new AssertionError("Unexpected album creation").raiseError[IO, AlbumRepository.CreateResult]
      override def rename(value: AlbumId, title: AlbumTitle): IO[AlbumRepository.RenameResult] =
        new AssertionError("Unexpected album rename").raiseError[IO, AlbumRepository.RenameResult]
    ChapterPlanner.make(albums, templates)
