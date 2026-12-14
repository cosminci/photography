package photography.usecases.album

import photography.ports.spread.SpreadTemplateRepository

import cats.data.NonEmptyList
import cats.effect.{IO, Ref}
import cats.effect.std.Queue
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
import photography.usecases.album.AlbumManager.*
import photography.ports.spread.SpreadTemplateRepository.ListAlbumStartTemplatesResult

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
    val lastPage          = AlbumPage(Vector(buildMetadata(index = 0)), page = 3, pageSize = 6, totalAlbums = 13, totalPages = 3)
    val emptyPage         = AlbumPage(albums = Vector.empty[AlbumRepository.Metadata], page = 1, pageSize = 6, totalAlbums = 0, totalPages = 0)
    val expectedFirstPage = ListAlbumsResult.Listed(AlbumPage(thirteenAlbums.take(6), page = 1, pageSize = 6, totalAlbums = 13, totalPages = 3))
    val firstSlice        = AlbumRepository.ListResult.Listed(AlbumPageSlice(totalAlbums = 13, albums = thirteenAlbums.take(6)))
    val lastSlice         = AlbumRepository.ListResult.Listed(AlbumPageSlice(totalAlbums = 13, albums = Vector(buildMetadata(index = 0))))
    val listing           = Map(0 -> firstSlice, 12 -> lastSlice)
    val manager           = buildAlbumManager(Refs(), pages = listing)
    val emptyCatalog      = buildAlbumManager(Refs())

    for
      selected  <- manager.list(page = 99)
      firstPage <- manager.list(page = 1)
      empty     <- emptyCatalog.list(page = 1)
    yield
      assertEquals(selected, ListAlbumsResult.Listed(lastPage))
      assertEquals(firstPage, expectedFirstPage)
      assertEquals(empty, ListAlbumsResult.Listed(emptyPage))

  test("should report failure when either album page query fails"):
    val failure       = AlbumRepository.ListResult.Failed(Failure.DatabaseFailure)
    val firstSlice    = AlbumRepository.ListResult.Listed(AlbumPageSlice(totalAlbums = 13, albums = thirteenAlbums.take(6)))
    val unavailable   = buildAlbumManager(Refs(), pages = Map(0 -> failure))
    val firstPageOnly = buildAlbumManager(Refs(), pages = Map(0 -> firstSlice, 12 -> failure))

    for
      first    <- unavailable.list(page = 1)
      selected <- firstPageOnly.list(page = 99)
    yield
      assertEquals(first, ListAlbumsResult.Failed)
      assertEquals(selected, ListAlbumsResult.Failed)

  test("should create an Album from the first AlbumStart template the repository lists"):
    Vector[AlbumYear](2020, 2025, selectedYear).traverse_ { year =>
      val refs         = Refs()
      val suppliedTime = Instant.parse("2026-10-07T12:00:00.123456789Z")
      val listed   = ListAlbumStartTemplatesResult.Listed(NonEmptyList.of(buildAlbumStartTemplate(index = 20), buildAlbumStartTemplate(index = 21)))
      val albumId  = buildUuid(index = 10)
      val spreadId = buildUuid(index = 11)
      val photoId  = buildUuid(index = 12)
      val textId   = buildUuid(index = 13)
      val frontId  = buildUuid(index = 14)
      val backId   = buildUuid(index = 15)
      val ids      = Vector(albumId, spreadId, photoId, textId, frontId, backId)
      val expectedAlbumId           = AlbumId(albumId)
      val templateId                = SpreadTemplateId(buildUuid(index = 20))
      val photoSlot                 = SpreadSlot.Photo(PhotoSpreadSlotId(photoId), photoBox, bleed = Set.empty[SpreadEdge])
      val textSlot                  = SpreadSlot.Text(TextSpreadSlotId(textId), fullBox)
      val emptyPlacements           = Vector.empty[SpreadPlacement]
      val expectedStart             = Spread.AlbumStart(SpreadId(spreadId), templateId, Vector(photoSlot), textSlot, emptyPlacements)
      val expectedCreatedAt         = Instant.parse("2026-10-07T12:00:00.123Z")
      val emptyChapters             = Vector.empty[Chapter]
      val expectedTitle: AlbumTitle = s"Journey of the Shepherds $year".refineUnsafe
      val expectedAlbum = Album(expectedAlbumId, year, expectedTitle, synopsis = "", Author.all, expectedCreatedAt, expectedStart, emptyChapters)
      val front         = CoverSlot(CoverSlotId(frontId))
      val back          = CoverSlot(CoverSlotId(backId))
      val expectedCover = Cover(expectedAlbumId, SpineOwner.Front, front, back)

      Queue.unbounded[IO, UUID].flatMap: issuedIds =>
        val generatedId = issuedIds.tryTake.flatMap(_.liftTo[IO](new AssertionError("No ID arranged for album creation")))
        val manager     = buildAlbumManager(refs, startTemplates = listed, currentTime = suppliedTime, generatedId = generatedId)

        for
          _       <- ids.traverse_(issuedIds.offer)
          result  <- manager.create(year)
          created <- refs.creations.get
        yield
          assertEquals(result, CreateAlbumResult.Created(expectedAlbum))
          assertEquals(created, Vector((album = expectedAlbum, cover = expectedCover)))
    }

  test("should report failure when the atomic creation write fails"):
    buildAlbumManager(Refs(), createResult = AlbumRepository.CreateResult.Failed(Failure.DatabaseFailure))
      .create(year = selectedYear)
      .map(assertEquals(_, CreateAlbumResult.Failed))

  test("should reject creation without writing when the AlbumStart template listing fails"):
    val refs            = Refs()
    val failedTemplates = ListAlbumStartTemplatesResult.Failed(SpreadTemplateRepository.Failure.DatabaseFailure)
    val manager         = buildAlbumManager(refs, startTemplates = failedTemplates)

    for
      result  <- manager.create(year = selectedYear)
      created <- refs.creations.get
    yield
      assertEquals(result, CreateAlbumResult.Failed)
      assertEquals(created, Vector.empty)

  test("should report an occupied year as a creation conflict rather than a service failure"):
    val manager = buildAlbumManager(Refs(), createResult = AlbumRepository.CreateResult.Failed(Failure.YearAlreadyUsed))

    manager.create(year = selectedYear).map(assertEquals(_, CreateAlbumResult.YearAlreadyUsed))

  test("should rename an album and preserve missing and failed write outcomes"):
    val album = buildMetadata(index = 1).copy(title = "Asian capitals")

    val cases: Vector[(response: AlbumRepository.RenameResult, expected: RenameResult)] = Vector(
      AlbumRepository.RenameResult.Renamed(album)                                                -> RenameResult.Renamed(album),
      AlbumRepository.RenameResult.NotFound                                                      -> RenameResult.NotFound,
      AlbumRepository.RenameResult.Failed(new IllegalStateException("Album persistence failed")) -> RenameResult.Failed
    )

    cases.traverse_ { case (response, expected) =>
      val refs    = Refs()
      val manager = buildAlbumManager(refs, renameResult = response)

      for
        result  <- manager.rename(album.id, title = album.title)
        renamed <- refs.renames.get
      yield
        assertEquals(result, expected)
        assertEquals(renamed, Vector((album = album.id, title = album.title)))
    }

  test("should save synopsis and authors once and preserve every repository outcome"):
    val album         = buildMetadata(index = 1)
    val text          = "Șir 日本語\n🙂"
    val updated       = album.copy(synopsis = text)
    val error         = new IllegalStateException("Album persistence failed")
    val synopsisCases = Vector(
      AlbumRepository.SaveSynopsisResult.Saved(updated)   -> SaveSynopsisResult.Saved(updated),
      AlbumRepository.SaveSynopsisResult.NotFound         -> SaveSynopsisResult.NotFound,
      AlbumRepository.SaveSynopsisResult.Failed(error)    -> SaveSynopsisResult.Failed,
      AlbumRepository.SaveSynopsisResult.Uncertain(error) -> SaveSynopsisResult.Uncertain
    )
    val authorsCases = Vector(
      AlbumRepository.SaveAuthorsResult.Saved(album)     -> SaveAuthorsResult.Saved(album),
      AlbumRepository.SaveAuthorsResult.NotFound         -> SaveAuthorsResult.NotFound,
      AlbumRepository.SaveAuthorsResult.Failed(error)    -> SaveAuthorsResult.Failed,
      AlbumRepository.SaveAuthorsResult.Uncertain(error) -> SaveAuthorsResult.Uncertain
    )

    val saveSynopses = synopsisCases.traverse_ { case (response, expected) =>
      val refs    = Refs()
      val manager = buildAlbumManager(refs, synopsisResult = response)

      for
        result <- manager.saveSynopsis(album.id, text = text)
        saved  <- refs.synopses.get
      yield
        assertEquals(saved, Vector((album = album.id, text = text)))
        assertEquals(result, expected)
    }
    val saveAuthors = authorsCases.traverse_ { case (response, expected) =>
      val refs    = Refs()
      val manager = buildAlbumManager(refs, authorsResult = response)

      for
        result <- manager.saveAuthors(album.id, Author.all)
        saved  <- refs.authors.get
      yield
        assertEquals(saved, Vector((album = album.id, authors = Author.all)))
        assertEquals(result, expected)
    }

    saveSynopses >> saveAuthors

  private def buildAlbumStartTemplate(index: Int) =
    val name = s"Template $index".refineUnsafe[Not[Empty]]
    SpreadTemplate.AlbumStart(SpreadTemplateId(buildUuid(index = index)), name, photoSlots = Vector(photoBox), textSlot = fullBox)

  private def buildMetadata(index: Int) =
    val albumId           = AlbumId(buildUuid(index = index))
    val year              = (1900 + index).refineUnsafe[AlbumYearConstraint]
    val title: AlbumTitle = s"Album $index".refineUnsafe
    val albumCreatedAt    = createdAt.plusSeconds(index.toLong)
    AlbumRepository.Metadata(albumId, year, title, synopsis = s"Synopsis $index", Author.all, albumCreatedAt)

  private def buildUuid(index: Int) =
    val suffix = index.toString.reverse.padTo(12, '0').reverse
    UUID.fromString(s"00000000-0000-4000-8000-$suffix")

  final private case class Refs():
    val synopses: Ref[IO, Vector[(album: AlbumId, text: String)]]         = Ref.unsafe(Vector.empty)
    val authors: Ref[IO, Vector[(album: AlbumId, authors: AlbumAuthors)]] = Ref.unsafe(Vector.empty)
    val creations: Ref[IO, Vector[(album: Album, cover: Cover)]]          = Ref.unsafe(Vector.empty)
    val renames: Ref[IO, Vector[(album: AlbumId, title: AlbumTitle)]]     = Ref.unsafe(Vector.empty)

  private def buildAlbumManager(
      refs: Refs,
      pages: Map[Int, AlbumRepository.ListResult] =
        Map(0 -> AlbumRepository.ListResult.Listed(AlbumPageSlice(totalAlbums = 0, albums = Vector.empty[AlbumRepository.Metadata]))),
      createResult: AlbumRepository.CreateResult = AlbumRepository.CreateResult.Created,
      renameResult: AlbumRepository.RenameResult = AlbumRepository.RenameResult.NotFound,
      synopsisResult: AlbumRepository.SaveSynopsisResult = AlbumRepository.SaveSynopsisResult.NotFound,
      authorsResult: AlbumRepository.SaveAuthorsResult = AlbumRepository.SaveAuthorsResult.NotFound,
      startTemplates: ListAlbumStartTemplatesResult =
        ListAlbumStartTemplatesResult.Listed(NonEmptyList.of(buildAlbumStartTemplate(index = 20), buildAlbumStartTemplate(index = 21))),
      currentTime: Instant = createdAt,
      generatedId: IO[UUID] = IdGenerator.make[IO].generateId
  ) =
    given IdGenerator[IO] with
      override def generateId: IO[UUID] = generatedId
    given Clock[IO] with
      override def readInstant: IO[Instant] = currentTime.pure[IO]
    val templates = new SpreadTemplateRepository[IO]:
      override def listPhotosOnlyTemplates: IO[SpreadTemplateRepository.ListPhotosOnlyTemplatesResult] =
        new AssertionError("Unexpected photo templates").raiseError[IO, SpreadTemplateRepository.ListPhotosOnlyTemplatesResult]
      override def findTemplate(id: SpreadTemplateId): IO[SpreadTemplateRepository.FindTemplateResult] =
        new AssertionError("Unexpected template lookup").raiseError[IO, SpreadTemplateRepository.FindTemplateResult]
      override def listAlbumStartTemplates: IO[ListAlbumStartTemplatesResult]                              = startTemplates.pure[IO]
      override def listChapterStartTemplates: IO[SpreadTemplateRepository.ListChapterStartTemplatesResult] =
        SpreadTemplateRepository.ListChapterStartTemplatesResult.Failed(SpreadTemplateRepository.Failure.DatabaseFailure).pure[IO]

    val albums = new AlbumRepository[IO]:
      override def saveSynopsis(album: AlbumId, text: String): IO[AlbumRepository.SaveSynopsisResult] =
        refs.synopses.update(_.appended((album = album, text = text))).as(synopsisResult)
      override def saveAuthors(album: AlbumId, authors: AlbumAuthors): IO[AlbumRepository.SaveAuthorsResult] =
        refs.authors.update(_.appended((album = album, authors = authors))).as(authorsResult)
      override def list(offset: Int, limit: Int): IO[AlbumRepository.ListResult] =
        val maybeResponse = if limit === (pageSize: Int) then pages.get(offset) else None
        maybeResponse.liftTo[IO](new AssertionError("Unarranged album page"))

      override def create(album: Album, cover: Cover): IO[AlbumRepository.CreateResult] =
        refs.creations.update(_.appended((album = album, cover = cover))).as(createResult)

      override def readPlanning(id: AlbumId): IO[AlbumRepository.PlanningResult] =
        new AssertionError("Unexpected planning read").raiseError[IO, AlbumRepository.PlanningResult]

      override def rename(id: AlbumId, title: AlbumTitle): IO[AlbumRepository.RenameResult] =
        refs.renames.update(_.appended((album = id, title = title))).as(renameResult)
    AlbumManager.make(albums, templates, pageSize)
