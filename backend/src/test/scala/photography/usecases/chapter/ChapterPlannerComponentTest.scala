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
import photography.ports.album.AlbumRepository.ChapterMetadata
import photography.ports.album.AlbumRepository.PlanningSnapshot
import photography.ports.chapter.ChapterRepository
import photography.ports.spread.SpreadTemplateRepository
import photography.ports.spread.SpreadTemplateRepository.ListAlbumStartTemplatesResult
import photography.ports.spread.SpreadTemplateRepository.ListChapterStartTemplatesResult
import photography.usecases.chapter.ChapterMetadataManager.Period
import photography.usecases.chapter.ChapterPlanner.CreationResult
import photography.usecases.chapter.ChapterPlanner.UpdateResult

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
        name = "Home",
        countries = countryIds,
        period,
        description = "",
        sourceFolder = "/photos/home",
        opening = expectedOpening
      )

      Queue.unbounded[IO, UUID].flatMap: openingIds =>
        val generatedId = openingIds.tryTake.flatMap(_.liftTo[IO](new AssertionError("Unarranged opening ID")))
        val planner     = buildPlanner(chapterStartTemplates = openings.pure[IO], generatedId = generatedId)

        val plan = planner.planCreation(album, name = "Home", countries = countryIds, Period.AlbumYear, folder = "/photos/home")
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
    name = "Kyoto",
    countries,
    chapter.period,
    description = "",
    sourceFolder = "/photos/new",
    opening
  )

  test("should resolve edits to Home against both leap and ordinary album years"):
    Vector((2024: AlbumYear, 366: VisitDays), (2026: AlbumYear, 365: VisitDays)).foreach { case (year, days) =>
      val planner = buildPlanner()
      val period  = VisitPeriod(firstDay = LocalDate.of(year, 1, 1), days = days)
      val home    = chapter.copy(destination = chapter.destination.copy(name = "Home"), period = period)
      val saved   = PlanningSnapshot(year, chapters = Vector(home), spreadCount = 2)

      val result = planner.planUpdate(saved, home.id, name = "Home", Period.AlbumYear, home.sourceFolder)

      assertEquals(result, UpdateResult.Planned(ChapterPlanner.UpdatePlan(home.sourceFolder, period, order = NonEmptyList.one(home.id))))
    }

  test("should plan edits from saved identity and source facts without conflicting with the edited chapter"):
    val planner       = buildPlanner()
    val chapters      = Vector(chapter)
    val period        = Period.Dates(chapter.period)
    val expectedOrder = NonEmptyList.one(chapter.id)
    val expected      = ChapterPlanner.UpdatePlan(chapter.sourceFolder, chapter.period, order = expectedOrder)
    val album         = PlanningSnapshot(year = 2026, chapters = chapters, spreadCount = 2)

    val unchanged = planner.planUpdate(album, chapter.id, name = "Kyoto", period, chapter.sourceFolder)
    val changed   = planner.planUpdate(album, chapter.id, name = "Kyoto", period, folder = "/photos/new")
    val missing   = planner.planUpdate(album.copy(chapters = Vector.empty[ChapterMetadata]), chapter.id, name = "Kyoto", period, chapter.sourceFolder)
    val home      = chapter.copy(destination = chapter.destination.copy(name = "Home"))
    val typeChanges = Vector((chapter, "Home": DestinationName), (home, "Kyoto": DestinationName)).map { case (existing, name) =>
      planner.planUpdate(album.copy(chapters = Vector(existing)), existing.id, name, Period.AlbumYear, folder = "/photos/new")
    }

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
      val planner     = buildPlanner(generatedId = generatedId)
      val result      = planner.planUpdate(album, chapter.id, name = "Kyoto", Period.Dates(chapter.period), folder = "/photos/new")

      val plan = planner.planCreation(album, name = "Kyoto", countries, Period.Dates(chapter.period), folder = "/photos/new")
      (ids.traverse_(openingIds.offer) >> plan).map:
        case CreationResult.Planned(created, order) =>
          assertEquals(order, NonEmptyList.of(shorter.id, tied.id, created.id, chapter.id, later.id, home.id))
          assertEquals(result, UpdateResult.Planned(ChapterPlanner.UpdatePlan(chapter.sourceFolder, chapter.period, order = expected)))
        case other => fail(s"Expected an ordered creation plan, got $other")

  test("should prioritize Home conflicts over occupied sources for creation and edits"):
    val planner   = buildPlanner()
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
      val album      = PlanningSnapshot(year = 2026, chapters = Vector(existing), spreadCount = 2)
      val period     = Period.Dates(proposed.period)
      val saved      = album.chapters :+ proposed.copy(period = fullYear)
      val updatePlan = planner.planUpdate(album.copy(chapters = saved), proposed.id, proposed.destination.name, period, existing.sourceFolder)

      planner.planCreation(album, proposed.destination.name, countries, period, existing.sourceFolder).map: actual =>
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
      val planner     = buildPlanner(generatedId = generatedId)

      for
        _        <- ids.traverse_(openingIds.offer)
        admitted <- planner.planCreation(album, name = "Kyoto", countries, period, folder = "/photos/new")
        full     <- planner.planCreation(fullAlbum, name = "Home", countries, period, folder = chapter.sourceFolder)
      yield
        assertEquals(admitted, CreationResult.Planned(newChapter, NonEmptyList.of(newChapter.id, chapter.id)))
        assertEquals(full, CreationResult.Rejected(ChapterConflict.AtCapacity))
        assertEquals(planner.planUpdate(fullAlbum, chapter.id, name = "Kyoto", period, folder = "/photos/new"), expected)

  test("should report unavailable opening templates instead of producing a partial plan"):
    val unavailable = ListChapterStartTemplatesResult.Failed(SpreadTemplateRepository.Failure.DatabaseFailure)
    val planner     = buildPlanner(unavailable.pure[IO])
    val album       = PlanningSnapshot(year = 2026, chapters = Vector.empty[ChapterMetadata], spreadCount = 1)

    planner.planCreation(album, name = "Kyoto", countries, Period.Dates(chapter.period), chapter.sourceFolder)
      .map(actual => assertEquals(actual, CreationResult.Failed))

  private def buildPlanner(
      chapterStartTemplates: IO[ListChapterStartTemplatesResult] = ListChapterStartTemplatesResult.Listed(NonEmptyList.one(template)).pure[IO],
      generatedId: IO[UUID] = new AssertionError("Unexpected chapter ID generation").raiseError[IO, UUID]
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
    ChapterPlanner.make(templates)
