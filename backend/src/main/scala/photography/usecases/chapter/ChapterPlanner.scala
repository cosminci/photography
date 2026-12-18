package photography.usecases.chapter

import cats.Monad
import cats.data.NonEmptyList
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import photography.capabilities.IdGenerator
import photography.domain.album.*
import photography.domain.layout.*
import photography.ports.album.AlbumRepository
import photography.ports.album.AlbumRepository.PlanningSnapshot
import photography.ports.chapter.ChapterRepository
import photography.ports.spread.SpreadTemplateRepository
import photography.ports.spread.SpreadTemplateRepository.ListChapterStartTemplatesResult
import photography.usecases.chapter.ChapterMetadataManager.Period
import photography.usecases.chapter.ChapterPlanner.*

import java.time.{LocalDate, Year}

trait ChapterPlanner[F[_]]:
  def planCreation(album: AlbumId, details: ChapterMetadataManager.Details): F[CreationResult]
  def planUpdate(album: AlbumId, id: ChapterId, details: ChapterMetadataManager.Details): F[UpdateResult]
  def confirmUpdate(command: ChapterRepository.Update): F[UpdateState]

object ChapterPlanner:
  def make[F[_]: Monad: IdGenerator](albums: AlbumRepository[F], templates: SpreadTemplateRepository[F]): ChapterPlanner[F] =
    new LiveChapterPlanner(albums, templates)

  final private class LiveChapterPlanner[F[_]: Monad: IdGenerator](albums: AlbumRepository[F], templates: SpreadTemplateRepository[F])
      extends ChapterPlanner[F]:
    override def planCreation(album: AlbumId, details: ChapterMetadataManager.Details): F[CreationResult] =
      albums.readPlanning(album).flatMap:
        case AlbumRepository.PlanningResult.Found(saved) => planNewChapter(saved, details)
        case AlbumRepository.PlanningResult.NotFound     => (CreationResult.AlbumNotFound: CreationResult).pure[F]
        case _: AlbumRepository.PlanningResult.Failed    => (CreationResult.Failed: CreationResult).pure[F]

    override def planUpdate(album: AlbumId, id: ChapterId, details: ChapterMetadataManager.Details): F[UpdateResult] =
      albums.readPlanning(album).map:
        case AlbumRepository.PlanningResult.Found(saved) => planEdit(saved, id, details)
        case AlbumRepository.PlanningResult.NotFound     => UpdateResult.AlbumNotFound
        case _: AlbumRepository.PlanningResult.Failed    => UpdateResult.Failed

    override def confirmUpdate(command: ChapterRepository.Update): F[UpdateState] =
      albums.readPlanning(command.album).map:
        case AlbumRepository.PlanningResult.Found(current) =>
          val sameOrder = current.chapters.map(_.id.value).toList === command.order.toList.map(_.value)
          current.chapters.find(_.id.value === command.chapter.value) match
            case Some(saved) if matchesUpdate(saved, command.details) && sameOrder => UpdateState.Applied
            case Some(saved)                                                       => UpdateState.NotApplied(saved.sourceFolder)
            case None                                                              => UpdateState.Unknown
        case _ => UpdateState.Unknown

    private def planNewChapter(album: PlanningSnapshot, details: ChapterMetadataManager.Details) =
      val resolved        = resolvePeriod(album.year, details.period)
      val resolvedDetails = ChapterRepository.Details(details.name, details.countries, resolved, details.sourceFolder)
      val maybeConflict   =
        if InteriorSpreadCapacity.isReached(album.spreadCount) then ChapterConflict.AtCapacity.some
        else findMetadataConflict(album.year, chapters = album.chapters, details.name, resolved, details.sourceFolder)
      maybeConflict.fold(allocateChapter(resolvedDetails, chapters = album.chapters)) { reason =>
        CreationResult.Rejected(reason).pure[F]
      }

    private def planEdit(album: PlanningSnapshot, id: ChapterId, details: ChapterMetadataManager.Details) =
      album.chapters.find(_.id.value === id.value).fold[UpdateResult](UpdateResult.ChapterNotFound): existing =>
        val resolved      = resolvePeriod(album.year, details.period)
        val others        = album.chapters.filterNot(_.id.value === id.value)
        val maybeConflict =
          if existing.destination.isHome =!= ((details.name: String) === "Home") then ChapterConflict.TypeChange.some
          else findMetadataConflict(album.year, chapters = others, details.name, resolved, details.sourceFolder)
        val order = orderChapters(chapters = album.chapters, id, isHome = (details.name: String) === "Home", resolved)
        val plan  = UpdatePlan(existing.sourceFolder, resolved, order = order)
        maybeConflict.fold[UpdateResult](UpdateResult.Planned(plan))(UpdateResult.Rejected(_))

    private def matchesUpdate(saved: ChapterMetadata, details: ChapterRepository.Details) =
      (saved.destination.name: String) === details.name &&
        saved.destination.countries.map(_.id.value) === details.countries.map(_.value) &&
        saved.period.firstDay.isEqual(details.period.firstDay) && (saved.period.days: Long) === details.period.days &&
        (saved.sourceFolder: String) === details.sourceFolder

    private def orderChapters(chapters: Vector[ChapterMetadata], id: ChapterId, isHome: Boolean, period: VisitPeriod) =
      val others = chapters.filterNot(_.id.value === id.value).map(value => ChapterOrder(value.id, isHome = value.destination.isHome, value.period))
      NonEmptyList(ChapterOrder(id, isHome = isHome, period), tail = others.toList)
        .sortBy(value => (value.isHome, value.period.firstDay.toEpochDay, value.period.days: Long, value.id.value.toString)).map(_.id)

    private def allocateChapter(details: ChapterRepository.Details, chapters: Vector[ChapterMetadata]) =
      templates.listChapterStartTemplates.flatMap:
        case _: ListChapterStartTemplatesResult.Failed         => (CreationResult.Failed: CreationResult).pure[F]
        case ListChapterStartTemplatesResult.Listed(available) =>
          val template = available.head
          for
            id      <- IdGenerator[F].generateId.map(ChapterId(_))
            opening <- buildOpening(template)
          yield CreationResult.Planned(
            ChapterRepository.NewChapter(id, details, opening),
            orderChapters(chapters, id, isHome = (details.name: String) === "Home", details.period)
          )

    private def findMetadataConflict(
        year: AlbumYear,
        chapters: Vector[ChapterMetadata],
        name: DestinationName,
        period: VisitPeriod,
        folder: PhotoSource
    ) =
      val maybeHomeConflict =
        if (name: String) === "Home" then findHomeConflict(year, period, homeExists = chapters.exists(_.destination.isHome)) else None
      maybeHomeConflict.orElse(Option.when(chapters.exists(value => (value.sourceFolder: String) === folder))(ChapterConflict.FolderAssigned))

    private def resolvePeriod(year: AlbumYear, period: Period) = period match
      case Period.AlbumYear    => buildYearPeriod(year)
      case Period.Dates(value) => value

    private def findHomeConflict(year: AlbumYear, period: VisitPeriod, homeExists: Boolean) =
      val expected    = buildYearPeriod(year)
      val matchesYear = period.firstDay.compareTo(expected.firstDay) === 0 && period.days.compare(expected.days) === 0
      if homeExists then ChapterConflict.HomeExists.some
      else if !matchesYear then ChapterConflict.HomePeriodMismatch.some
      else None

    private def buildYearPeriod(year: AlbumYear) =
      val days: VisitDays = if Year.isLeap(year.toLong) then 366L else 365L
      VisitPeriod(firstDay = LocalDate.of(year, 1, 1), days = days)

    private def buildOpening(template: SpreadTemplate.ChapterStart) =
      val newPhotos =
        template.photoSlots.traverse(box => IdGenerator[F].generateId.map(id => SpreadSlot.Photo(PhotoSpreadSlotId(id), box, bleed = Set.empty)))
      for
        id     <- IdGenerator[F].generateId.map(SpreadId(_))
        photos <- newPhotos
        text   <- IdGenerator[F].generateId.map(slot => SpreadSlot.Text(TextSpreadSlotId(slot), template.textSlot))
      yield Spread.ChapterStart(id, template.id, photoSlots = photos, textSlot = text, placements = Vector.empty[SpreadPlacement])

  enum CreationResult:
    case Planned(chapter: ChapterRepository.NewChapter, order: NonEmptyList[ChapterId])
    case Rejected(reason: ChapterConflict)
    case AlbumNotFound, Failed

  enum UpdateResult:
    case Planned(plan: UpdatePlan)
    case Rejected(reason: ChapterConflict)
    case ChapterNotFound, AlbumNotFound, Failed

  enum UpdateState:
    case Applied, Unknown
    case NotApplied(savedSource: PhotoSource)

  final case class UpdatePlan(previousSource: PhotoSource, period: VisitPeriod, order: NonEmptyList[ChapterId])
  final private case class ChapterOrder(id: ChapterId, isHome: Boolean, period: VisitPeriod)
