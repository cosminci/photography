package photography.usecases.chapter

import cats.data.NonEmptyList
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import photography.capabilities.IdGenerator
import photography.domain.album.*
import photography.domain.layout.*
import photography.ports.album.AlbumRepository.{ChapterMetadata, PlanningSnapshot}
import photography.ports.chapter.ChapterRepository
import photography.usecases.chapter.ChapterMetadataManager.Period
import photography.usecases.chapter.ChapterPlanning.{CreationResult, UpdateResult}
import photography.ports.spread.SpreadTemplateRepository.{DefaultRead, DefaultResult}
import java.nio.file.Path
import java.time.LocalDate
import java.util.UUID

final class ChapterPlanningComponentTest extends CatsEffectSuite:
  private val country   = Country(CountryId(new UUID(0L, 2L)), code = "JP", name = "Japan", AbsoluteLocation(Path.of("/flags/jp.svg")))
  private val countries = NonEmptyList.of(country.id, CountryId(new UUID(0L, 6L)))
  private val box       = SlotBox(x = 0.0, y = 0.0, width = 100.0, height = 100.0)
  private val inset     = SlotBox(x = 10.0, y = 20.0, width = 30.0, height = 40.0)
  private val template  =
    SpreadTemplate.ChapterStart(SpreadTemplateId(new UUID(0L, 3L)), name = "Opening", photoSlots = Vector(box, inset), textSlot = box)
  private val openingPhotoSlots = Vector(
    SpreadSlot.Photo(PhotoSpreadSlotId(new UUID(0L, 3L)), box, bleed = Set.empty),
    SpreadSlot.Photo(PhotoSpreadSlotId(new UUID(0L, 4L)), inset, bleed = Set.empty)
  )
  private val opening = Spread.ChapterStart(
    SpreadId(new UUID(0L, 2L)),
    template.id,
    photoSlots = openingPhotoSlots,
    textSlot = SpreadSlot.Text(TextSpreadSlotId(new UUID(0L, 5L)), box),
    placements = Vector.empty[SpreadPlacement]
  )
  private val chapter =
    val destination = Destination(ChapterLabel.Vacation("Kyoto"), countries = NonEmptyList.one(country))
    val period      = VisitPeriod(firstDay = LocalDate.of(2026, 5, 1), days = 2)
    ChapterMetadata(
      ChapterId(new UUID(0L, 7L)),
      destination,
      period,
      sourceFolder = "/photos/kyoto",
      description = ""
    )
  private val newChapter = ChapterRepository.NewChapter(
    ChapterId(new UUID(0L, 1L)),
    chapter.destination.label,
    countries,
    chapter.period,
    description = "",
    sourceFolder = "/photos/new",
    opening
  )

  test("should plan a complete empty opening from the default template and resolve Home to the album year"):
    Vector((2024: AlbumYear, 366: VisitDays), (2026: AlbumYear, 365: VisitDays)).traverse_ { case (year, days) =>
      val planning         = buildPlanning()
      val expected         = VisitPeriod(firstDay = LocalDate.of(year, 1, 1), days = days)
      val home             = chapter.copy(destination = chapter.destination.copy(label = ChapterLabel.Home), period = expected)
      val saved            = PlanningSnapshot(year, chapters = Vector(home), spreadCount = 2)
      val updatePlan       = planning.planUpdate(saved, home.id, ChapterLabel.Home, Period.AlbumYear, home.sourceFolder)
      val expectedUpdate   = ChapterPlanning.UpdatePlan(home.sourceFolder, expected, order = NonEmptyList.one(home.id))
      val created          = newChapter.copy(label = ChapterLabel.Home, period = expected, sourceFolder = "/photos/home")
      val expectedCreation = CreationResult.Planned(created, order = NonEmptyList.one(created.id))

      val result =
        planning.planCreation(
          PlanningSnapshot(year, chapters = Vector.empty[ChapterMetadata], spreadCount = 1),
          ChapterLabel.Home,
          countries,
          Period.AlbumYear,
          folder = "/photos/home"
        )

      result.map: actual =>
        assertEquals(actual, expectedCreation)
        assertEquals(updatePlan, UpdateResult.Planned(expectedUpdate))
    }

  test("should plan edits from saved identity and source facts without conflicting with the edited chapter"):
    val planning      = buildPlanning()
    val chapters      = Vector(chapter)
    val period        = Period.Dates(chapter.period)
    val expectedOrder = NonEmptyList.one(chapter.id)
    val expected      = ChapterPlanning.UpdatePlan(chapter.sourceFolder, chapter.period, order = expectedOrder)
    val album         = PlanningSnapshot(year = 2026, chapters = chapters, spreadCount = 2)

    val label       = chapter.destination.label
    val unchanged   = planning.planUpdate(album, chapter.id, label, period, chapter.sourceFolder)
    val changed     = planning.planUpdate(album, chapter.id, label, period, folder = "/photos/new")
    val missing     = planning.planUpdate(album.copy(chapters = Vector.empty[ChapterMetadata]), chapter.id, label, period, chapter.sourceFolder)
    val home        = chapter.copy(destination = chapter.destination.copy(label = ChapterLabel.Home))
    val typeChanges = Vector((chapter, ChapterLabel.Home), (home, label)).map { case (existing, proposed) =>
      planning.planUpdate(album.copy(chapters = Vector(existing)), existing.id, proposed, Period.AlbumYear, folder = "/photos/new")
    }

    assertEquals(unchanged, UpdateResult.Planned(expected))
    assertEquals(changed, UpdateResult.Planned(expected))
    assertEquals(missing, UpdateResult.ChapterNotFound)
    assertEquals(typeChanges, Vector.fill(2)(UpdateResult.Rejected(ChapterConflict.TypeChange)))

  test("should order ordinary chapters by start, duration and identity before Home"):
    val planning = buildPlanning()
    val shorter  = chapter.copy(id = ChapterId(new UUID(0L, 8L)), period = chapter.period.copy(days = 1))
    val tied     = shorter.copy(id = ChapterId(new UUID(0L, 9L)))
    val later    = chapter.copy(id = ChapterId(new UUID(0L, 10L)), period = chapter.period.copy(firstDay = LocalDate.of(2026, 5, 2)))
    val home     = chapter.copy(id = ChapterId(new UUID(0L, 11L)), destination = chapter.destination.copy(label = ChapterLabel.Home))
    val chapters = Vector(home, later, tied, chapter, shorter)
    val expected = NonEmptyList.of(shorter.id, tied.id, chapter.id, later.id, home.id)
    val album    = PlanningSnapshot(year = 2026, chapters = chapters, spreadCount = 6)

    val result =
      planning.planUpdate(album, chapter.id, chapter.destination.label, Period.Dates(chapter.period), folder = "/photos/new")

    planning.planCreation(album, chapter.destination.label, countries, Period.Dates(chapter.period), folder = "/photos/new").map:
      case CreationResult.Planned(created, order) =>
        assertEquals(order, NonEmptyList.of(shorter.id, tied.id, created.id, chapter.id, later.id, home.id))
        assertEquals(result, UpdateResult.Planned(ChapterPlanning.UpdatePlan(chapter.sourceFolder, chapter.period, order = expected)))
      case other => fail(s"Expected an ordered creation plan, got $other")

  test("should prioritize Home conflicts over occupied sources for creation and edits"):
    val planning  = buildPlanning()
    val edited    = chapter.copy(id = ChapterId(new UUID(0L, 20L)), sourceFolder = "/photos/edited")
    val fullYear  = VisitPeriod(LocalDate.of(2026, 1, 1), days = 365)
    val home      = edited.copy(destination = edited.destination.copy(label = ChapterLabel.Home), period = chapter.period.copy(days = 365))
    val leapHome  = home.copy(period = fullYear.copy(days = 366))
    val scenarios = Vector(
      (existing = chapter, proposed = home, conflict = ChapterConflict.HomePeriodMismatch),
      (existing = chapter, proposed = leapHome, conflict = ChapterConflict.HomePeriodMismatch),
      (existing = chapter, proposed = edited, conflict = ChapterConflict.FolderAssigned),
      (existing = chapter.copy(destination = home.destination, period = fullYear), proposed = home, conflict = ChapterConflict.HomeExists)
    )

    scenarios.traverse_ { scenario =>
      val existing   = scenario.existing
      val proposed   = scenario.proposed
      val album      = PlanningSnapshot(year = 2026, chapters = Vector(existing), spreadCount = 2)
      val period     = Period.Dates(proposed.period)
      val saved      = album.chapters :+ proposed.copy(period = fullYear)
      val updatePlan = planning.planUpdate(album.copy(chapters = saved), proposed.id, proposed.destination.label, period, existing.sourceFolder)

      planning.planCreation(album, proposed.destination.label, countries, period, existing.sourceFolder).map: actual =>
        assertEquals(actual, CreationResult.Rejected(scenario.conflict))
        assertEquals(updatePlan, UpdateResult.Rejected(scenario.conflict))
    }

  test("should admit the last opening but keep edits available at capacity"):
    val planning  = buildPlanning()
    val album     = PlanningSnapshot(year = 2026, chapters = Vector(chapter), spreadCount = 64)
    val period    = Period.Dates(chapter.period)
    val fullAlbum = album.copy(spreadCount = 65)
    val expected  = UpdateResult.Planned(ChapterPlanning.UpdatePlan(chapter.sourceFolder, chapter.period, NonEmptyList.one(chapter.id)))

    for
      admitted <- planning.planCreation(album, chapter.destination.label, countries, period, folder = "/photos/new")
      full     <- planning.planCreation(fullAlbum, ChapterLabel.Home, countries, period, folder = chapter.sourceFolder)
    yield
      assertEquals(admitted, CreationResult.Planned(newChapter, NonEmptyList.of(newChapter.id, chapter.id)))
      assertEquals(full, CreationResult.Rejected(ChapterConflict.AtCapacity))
      assertEquals(planning.planUpdate(fullAlbum, chapter.id, chapter.destination.label, period, folder = "/photos/new"), expected)

  test("should report unavailable opening templates instead of producing a partial plan"):
    val planning = buildPlanning(defaultOpening = DefaultResult.Failed)
    val album    = PlanningSnapshot(year = 2026, chapters = Vector.empty[ChapterMetadata], spreadCount = 1)

    planning.planCreation(album, chapter.destination.label, countries, Period.Dates(chapter.period), chapter.sourceFolder)
      .map(actual => assertEquals(actual, CreationResult.Failed))

  private def buildPlanning(
      defaultOpening: DefaultResult[SpreadTemplate.ChapterStart] = DefaultResult.Found(template)
  ) =
    given IdGenerator[IO] with
      private val next                  = Ref.unsafe[IO, Long](1L)
      override def generateId: IO[UUID] = next.getAndUpdate(_ + 1L).map(value => new UUID(0L, value))
    val templates = new DefaultRead[IO]:
      override def readDefaultAlbumStart: IO[DefaultResult[SpreadTemplate.AlbumStart]]     = fail("Unexpected album default read")
      override def readDefaultChapterStart: IO[DefaultResult[SpreadTemplate.ChapterStart]] = defaultOpening.pure[IO]
      override def readDefaultPhotosOnly: IO[DefaultResult[SpreadTemplate.PhotosOnly]]     = fail("Unexpected photo default read")
    ChapterPlanning.make(templates)
