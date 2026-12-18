package photography.usecases.album

import cats.data.NonEmptyList
import cats.effect.std.Queue
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.github.iltotore.iron.*
import io.github.iltotore.iron.constraint.all.*
import munit.CatsEffectSuite
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.capabilities.{Clock, IdGenerator}
import photography.domain.album.*
import photography.domain.layout.*
import photography.ports.album.AlbumRepository
import photography.ports.album.AlbumRepository.{AlbumPageSlice, Failure}
import photography.ports.spread.SpreadTemplateRepository
import photography.ports.spread.SpreadTemplateRepository.ListAlbumStartTemplatesResult
import photography.usecases.album.AlbumManager.*

import java.time.Instant
import java.util.UUID

final class AlbumManagerComponentTest extends CatsEffectSuite:
  private given Logger[IO] = Slf4jLogger.getLogger[IO]

  private val pageSize                = 6.refineUnsafe[Positive]
  private val createdAt               = Instant.parse("2026-10-07T12:00:00Z")
  private val fullBox                 = SlotBox(x = 0.0.refineUnsafe, y = 0.0.refineUnsafe, width = 1.0.refineUnsafe, height = 1.0.refineUnsafe)
  private val photoBox                = SlotBox(x = 0.0.refineUnsafe, y = 0.0.refineUnsafe, width = 0.5.refineUnsafe, height = 1.0.refineUnsafe)
  private val selectedYear: AlbumYear = 2026
  private val thirteenAlbums          = Vector.tabulate(13)(buildMetadata).reverse

  test(s"should page albums newest-first with $pageSize per page and clamp requests to the last page"):
    val expectedLastPage  = ListAlbumsResult.Listed(AlbumPage(thirteenAlbums.drop(12), page = 3, pageSize = 6, totalAlbums = 13, totalPages = 3))
    val expectedFirstPage = ListAlbumsResult.Listed(AlbumPage(thirteenAlbums.take(6), page = 1, pageSize = 6, totalAlbums = 13, totalPages = 3))
    val firstSlice        = AlbumRepository.ListResult.Listed(AlbumPageSlice(totalAlbums = 13, albums = thirteenAlbums.take(6)))
    val lastSlice         = AlbumRepository.ListResult.Listed(AlbumPageSlice(totalAlbums = 13, albums = thirteenAlbums.drop(12)))
    val manager           = buildManager(Refs(), AlbumReplies(pagesByOffset = Map(0 -> firstSlice, 12 -> lastSlice)))

    for
      clampedResult   <- manager.list(page = 99)
      firstPageResult <- manager.list(page = 1)
    yield
      assertEquals(clampedResult, expectedLastPage)
      assertEquals(firstPageResult, expectedFirstPage)

  test("should list an empty catalog on the first page"):
    val expectedPage = AlbumPage(albums = Vector.empty[AlbumRepository.Metadata], page = 1, pageSize = 6, totalAlbums = 0, totalPages = 0)

    buildManager(Refs()).list(page = 1).map(result => assertEquals(result, ListAlbumsResult.Listed(expectedPage)))

  test("should report failure when either album page query fails"):
    val failure    = AlbumRepository.ListResult.Failed(Failure.DatabaseFailure)
    val firstSlice = AlbumRepository.ListResult.Listed(AlbumPageSlice(totalAlbums = 13, albums = thirteenAlbums.take(6)))

    for
      firstPageResult <- buildManager(Refs(), AlbumReplies(pagesByOffset = Map(0 -> failure))).list(page = 1)
      lastPageResult  <- buildManager(Refs(), AlbumReplies(pagesByOffset = Map(0 -> firstSlice, 12 -> failure))).list(page = 99)
    yield
      assertEquals(firstPageResult, ListAlbumsResult.Failed)
      assertEquals(lastPageResult, ListAlbumsResult.Failed)

  test("should create an Album from the first AlbumStart template the repository lists"):
    Vector[AlbumYear](2020, 2025, selectedYear).traverse_ { year =>
      val refs           = Refs()
      val suppliedTime   = Instant.parse("2026-10-07T12:00:00.123456789Z")
      val startTemplates =
        ListAlbumStartTemplatesResult.Listed(NonEmptyList.of(buildAlbumStartTemplate(index = 20), buildAlbumStartTemplate(index = 21)))
      val albumId                   = buildUuid(index = 10)
      val spreadId                  = buildUuid(index = 11)
      val photoId                   = buildUuid(index = 12)
      val textId                    = buildUuid(index = 13)
      val frontId                   = buildUuid(index = 14)
      val backId                    = buildUuid(index = 15)
      val ids                       = Vector(albumId, spreadId, photoId, textId, frontId, backId)
      val expectedAlbumId           = AlbumId(albumId)
      val templateId                = SpreadTemplateId(buildUuid(index = 20))
      val photoSlot                 = SpreadSlot.Photo(PhotoSpreadSlotId(photoId), photoBox, bleed = Set.empty[SpreadEdge])
      val textSlot                  = SpreadSlot.Text(TextSpreadSlotId(textId), fullBox)
      val emptyPlacements           = Vector.empty[SpreadPlacement]
      val expectedStart             = Spread.AlbumStart(SpreadId(spreadId), templateId, Vector(photoSlot), textSlot, emptyPlacements)
      val expectedCreatedAt         = Instant.parse("2026-10-07T12:00:00.123Z")
      val emptyChapters             = Vector.empty[Chapter]
      val expectedTitle: AlbumTitle = s"Journey of the Shepherds $year".refineUnsafe
      val expectedDetails           = AlbumDetails(year, expectedTitle, synopsis = "", Author.all, expectedCreatedAt)
      val expectedAlbum             = Album(expectedAlbumId, expectedDetails, expectedStart, emptyChapters)
      val front                     = CoverSlot(CoverSlotId(frontId))
      val back                      = CoverSlot(CoverSlotId(backId))
      val expectedCover             = Cover(expectedAlbumId, SpineOwner.Front, front, back)

      Queue.unbounded[IO, UUID].flatMap: pendingIds =>
        val generatedId = pendingIds.tryTake.flatMap(_.liftTo[IO](new AssertionError("No ID arranged for album creation")))
        val manager     = buildManager(refs, startTemplates = startTemplates)(using clockAt(suppliedTime), idsFrom(generatedId))

        for
          _         <- ids.traverse_(pendingIds.offer)
          result    <- manager.create(year)
          creations <- refs.creations.get
        yield
          assertEquals(result, CreateAlbumResult.Created(expectedAlbum))
          assertEquals(creations, Vector((album = expectedAlbum, cover = expectedCover)))
    }

  test("should report failure when the atomic creation write fails"):
    buildManager(Refs(), AlbumReplies(create = AlbumRepository.CreateResult.Failed(Failure.DatabaseFailure)))
      .create(year = selectedYear)
      .map(assertEquals(_, CreateAlbumResult.Failed))

  test("should reject creation without writing when the AlbumStart template listing fails"):
    val refs            = Refs()
    val failedTemplates = ListAlbumStartTemplatesResult.Failed(SpreadTemplateRepository.Failure.DatabaseFailure)

    for
      result    <- buildManager(refs, startTemplates = failedTemplates).create(year = selectedYear)
      creations <- refs.creations.get
    yield
      assertEquals(result, CreateAlbumResult.Failed)
      assertEquals(creations, Vector.empty)

  test("should report an occupied year as a creation conflict rather than a service failure"):
    buildManager(Refs(), AlbumReplies(create = AlbumRepository.CreateResult.Failed(Failure.YearAlreadyUsed)))
      .create(year = selectedYear)
      .map(assertEquals(_, CreateAlbumResult.YearAlreadyUsed))

  test("should rename an album and preserve missing and failed write outcomes"):
    val initial = buildMetadata(index = 1)
    val album   = initial.copy(details = initial.details.copy(title = "Asian capitals"))

    val cases: Vector[(response: AlbumRepository.RenameResult, expected: RenameResult)] = Vector(
      AlbumRepository.RenameResult.Renamed(album)                                                -> RenameResult.Renamed(album),
      AlbumRepository.RenameResult.NotFound                                                      -> RenameResult.NotFound,
      AlbumRepository.RenameResult.Failed(new IllegalStateException("Album persistence failed")) -> RenameResult.Failed
    )

    cases.traverse_ { case (response, expected) =>
      val refs = Refs()

      for
        result  <- buildManager(refs, AlbumReplies(rename = response)).rename(album.id, title = album.details.title)
        renames <- refs.renames.get
      yield
        assertEquals(result, expected)
        assertEquals(renames, Vector((album = album.id, title = album.details.title)))
    }

  test("should save synopsis and authors once and preserve every repository outcome"):
    val album             = buildMetadata(index = 1)
    val text              = "Șir 日本語\n🙂"
    val albumWithSynopsis = album.copy(details = album.details.copy(synopsis = text))
    val error             = new IllegalStateException("Album persistence failed")
    val synopsisCases     = Vector(
      AlbumRepository.SaveSynopsisResult.Saved(albumWithSynopsis) -> SaveSynopsisResult.Saved(albumWithSynopsis),
      AlbumRepository.SaveSynopsisResult.NotFound                 -> SaveSynopsisResult.NotFound,
      AlbumRepository.SaveSynopsisResult.Failed(error)            -> SaveSynopsisResult.Failed,
      AlbumRepository.SaveSynopsisResult.Uncertain(error)         -> SaveSynopsisResult.Uncertain
    )
    val authorsCases = Vector(
      AlbumRepository.SaveAuthorsResult.Saved(album)     -> SaveAuthorsResult.Saved(album),
      AlbumRepository.SaveAuthorsResult.NotFound         -> SaveAuthorsResult.NotFound,
      AlbumRepository.SaveAuthorsResult.Failed(error)    -> SaveAuthorsResult.Failed,
      AlbumRepository.SaveAuthorsResult.Uncertain(error) -> SaveAuthorsResult.Uncertain
    )

    val checkSynopsisSaves = synopsisCases.traverse_ { case (response, expected) =>
      val refs = Refs()

      for
        result   <- buildManager(refs, AlbumReplies(synopsis = response)).saveSynopsis(album.id, text = text)
        synopses <- refs.synopses.get
      yield
        assertEquals(synopses, Vector((album = album.id, text = text)))
        assertEquals(result, expected)
    }
    val checkAuthorSaves = authorsCases.traverse_ { case (response, expected) =>
      val refs = Refs()

      for
        result  <- buildManager(refs, AlbumReplies(authors = response)).saveAuthors(album.id, Author.all)
        authors <- refs.authors.get
      yield
        assertEquals(authors, Vector((album = album.id, authors = Author.all)))
        assertEquals(result, expected)
    }

    checkSynopsisSaves >> checkAuthorSaves

  private def buildAlbumStartTemplate(index: Int) =
    val name = s"Template $index".refineUnsafe[Not[Empty]]
    SpreadTemplate.AlbumStart(SpreadTemplateId(buildUuid(index = index)), name, photoSlots = Vector(photoBox), textSlot = fullBox)

  private def buildMetadata(index: Int) =
    val albumId           = AlbumId(buildUuid(index = index))
    val year              = (1900 + index).refineUnsafe[AlbumYearConstraint]
    val title: AlbumTitle = s"Album $index".refineUnsafe
    val albumCreatedAt    = createdAt.plusSeconds(index.toLong)
    AlbumRepository.Metadata(albumId, AlbumDetails(year, title, synopsis = s"Synopsis $index", Author.all, albumCreatedAt))

  private def buildUuid(index: Int) =
    val suffix = index.toString.reverse.padTo(12, '0').reverse
    UUID.fromString(s"00000000-0000-4000-8000-$suffix")

  final private case class Refs():
    val synopses: Ref[IO, Vector[(album: AlbumId, text: String)]]         = Ref.unsafe(Vector.empty)
    val authors: Ref[IO, Vector[(album: AlbumId, authors: AlbumAuthors)]] = Ref.unsafe(Vector.empty)
    val creations: Ref[IO, Vector[(album: Album, cover: Cover)]]          = Ref.unsafe(Vector.empty)
    val renames: Ref[IO, Vector[(album: AlbumId, title: AlbumTitle)]]     = Ref.unsafe(Vector.empty)

  private def buildManager(
      refs: Refs,
      albums: AlbumReplies = AlbumReplies(),
      startTemplates: ListAlbumStartTemplatesResult =
        ListAlbumStartTemplatesResult.Listed(NonEmptyList.of(buildAlbumStartTemplate(index = 20), buildAlbumStartTemplate(index = 21)))
  )(using Clock[IO], IdGenerator[IO]) =
    val templates = new SpreadTemplateRepository[IO]:
      override def listPhotosOnlyTemplates: IO[SpreadTemplateRepository.ListPhotosOnlyTemplatesResult] =
        new AssertionError("Unexpected photo templates").raiseError[IO, SpreadTemplateRepository.ListPhotosOnlyTemplatesResult]
      override def findTemplate(id: SpreadTemplateId): IO[SpreadTemplateRepository.FindTemplateResult] =
        new AssertionError("Unexpected template lookup").raiseError[IO, SpreadTemplateRepository.FindTemplateResult]
      override def listAlbumStartTemplates: IO[ListAlbumStartTemplatesResult]                              = startTemplates.pure[IO]
      override def listChapterStartTemplates: IO[SpreadTemplateRepository.ListChapterStartTemplatesResult] =
        SpreadTemplateRepository.ListChapterStartTemplatesResult.Failed(SpreadTemplateRepository.Failure.DatabaseFailure).pure[IO]

    val repository = new AlbumRepository[IO]:
      override def saveSynopsis(album: AlbumId, text: String): IO[AlbumRepository.SaveSynopsisResult] =
        refs.synopses.update(_.appended((album = album, text = text))).as(albums.synopsis)
      override def saveAuthors(album: AlbumId, authors: AlbumAuthors): IO[AlbumRepository.SaveAuthorsResult] =
        refs.authors.update(_.appended((album = album, authors = authors))).as(albums.authors)
      override def list(offset: Int, limit: Int): IO[AlbumRepository.ListResult] =
        val maybeResponse = if limit === (pageSize: Int) then albums.pagesByOffset.get(offset) else None
        maybeResponse.liftTo[IO](new AssertionError("Unarranged album page"))

      override def create(album: Album, cover: Cover): IO[AlbumRepository.CreateResult] =
        refs.creations.update(_.appended((album = album, cover = cover))).as(albums.create)

      override def readPlanning(id: AlbumId): IO[AlbumRepository.PlanningResult] =
        new AssertionError("Unexpected planning read").raiseError[IO, AlbumRepository.PlanningResult]

      override def rename(id: AlbumId, title: AlbumTitle): IO[AlbumRepository.RenameResult] =
        refs.renames.update(_.appended((album = id, title = title))).as(albums.rename)
    AlbumManager.make(repository, templates, pageSize)

  final private case class AlbumReplies(
      pagesByOffset: Map[Int, AlbumRepository.ListResult] =
        Map(0 -> AlbumRepository.ListResult.Listed(AlbumPageSlice(totalAlbums = 0, albums = Vector.empty[AlbumRepository.Metadata]))),
      create: AlbumRepository.CreateResult = AlbumRepository.CreateResult.Created,
      rename: AlbumRepository.RenameResult = AlbumRepository.RenameResult.NotFound,
      synopsis: AlbumRepository.SaveSynopsisResult = AlbumRepository.SaveSynopsisResult.NotFound,
      authors: AlbumRepository.SaveAuthorsResult = AlbumRepository.SaveAuthorsResult.NotFound
  )

  private given Clock[IO]       = clockAt(createdAt)
  private given IdGenerator[IO] = IdGenerator.make[IO]

  private def clockAt(instant: Instant): Clock[IO] = new Clock[IO]:
    override def readInstant: IO[Instant] = instant.pure[IO]

  private def idsFrom(next: IO[UUID]): IdGenerator[IO] = new IdGenerator[IO]:
    override def generateId: IO[UUID] = next
