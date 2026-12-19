package photography.usecases.album

import cats.data.{NonEmptyList, NonEmptyVector}
import cats.effect.IO
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.capabilities.Transaction
import photography.domain.album.*
import photography.domain.gear.*
import photography.domain.layout.*
import photography.ports.album.AlbumCompositionRepository.*
import photography.ports.album.{AlbumCompositionRepository, AlbumRepository}
import photography.ports.chapter.ChapterRepository
import photography.usecases.album.SavedAlbumReader.Result

import java.nio.file.Path
import java.time.{Instant, LocalDate}
import java.util.UUID

final class SavedAlbumReaderComponentTest extends CatsEffectSuite:
  private given Logger[IO] = Slf4jLogger.getLogger[IO]
  private given Transaction[IO, IO] with
    override def run[A](program: IO[A]): IO[A]     = program
    override def resolve[A](program: IO[A]): IO[A] = fail("Reading must not resolve writes")
  private val albumId  = AlbumId(new UUID(0L, 1L))
  private val box      = SlotBox(x = 1.0, y = 1.0, width = 40.0, height = 90.0)
  private val template = SpreadTemplateId(new UUID(0L, 8L))
  private val textSlot = SpreadSlot.Text(TextSpreadSlotId(new UUID(0L, 5L)), box)
  private val country  = Country(CountryId(new UUID(0L, 12L)), "RO", "Romania", AbsoluteLocation(Path.of("/flags/ro.png")))

  test("should assemble saved chapters in saved order with their own openings, photo spreads and gear"):
    val details = AlbumDetails(2025, "Saved album", "Synopsis", Author.all, Instant.EPOCH)
    val opening = Spread.AlbumStart(SpreadId(new UUID(0L, 7L)), template, Vector(buildSlot(index = 4L)), textSlot, Vector.empty)
    val coast   = buildChapter(index = 2L, name = "Coast", gear = Vector(CameraSelection(CameraId(new UUID(3L, 2L)), CameraUse.FixedLens)))
    val city    =
      val lens = NonEmptyVector.one(LensId(new UUID(3L, 3L)))
      buildChapter(index = 3L, name = "City", gear = Vector(CameraSelection(CameraId(new UUID(3L, 1L)), CameraUse.Interchangeable(lens))))
    val located = Vector[Located](Located.AlbumOpening(opening)) ++ collectSpreads(city) ++ collectSpreads(coast)
    val reader  = buildReader(
      metadata = AlbumRepository.MetadataResult.Found(AlbumRepository.Metadata(albumId, details)),
      chapters = AlbumRepository.ChaptersResult.Found(Vector(coast.metadata, city.metadata)),
      membership = collectMembership(located).pure[IO],
      spreads = spreadReplies(located),
      chapterGear = Vector(coast, city).map(chapter => chapter.metadata.id -> ChapterRepository.GearReadResult.Found(chapter.gear)).toMap
    )
    val expected = Album(albumId, details, opening, Vector(coast, city))

    reader.read(albumId).map(result => assertEquals(result, Result.Found(expected)))

  private lazy val savedChapter =
    buildChapter(index = 2L, name = "Coast", gear = Vector(CameraSelection(CameraId(new UUID(3L, 2L)), CameraUse.FixedLens)))
  private lazy val savedAlbum = Album(
    albumId,
    AlbumDetails(2025, "Saved album", "Synopsis", Author.all, Instant.EPOCH),
    Spread.AlbumStart(SpreadId(new UUID(0L, 7L)), template, Vector(buildSlot(index = 4L)), textSlot, Vector.empty),
    Vector(savedChapter)
  )

  test("should return explicit outcomes for missing and unavailable album metadata"):
    Vector(
      AlbumRepository.MetadataResult.NotFound                                        -> Result.NotFound,
      AlbumRepository.MetadataResult.Failed(AlbumRepository.Failure.DatabaseFailure) -> Result.Failed
    ).traverse_ { case (metadata, expected) =>
      buildReader(metadata = metadata).read(albumId).map(result => assertEquals(result, expected))
    }

  test("should fail when saved chapter metadata is unavailable"):
    Vector(
      AlbumRepository.ChaptersResult.AlbumNotFound,
      AlbumRepository.ChaptersResult.Failed(AlbumRepository.Failure.DatabaseFailure)
    ).traverse_ { chapters =>
      buildReader(chapters = chapters).read(albumId).map(result => assertEquals(result, Result.Failed))
    }

  test("should fail when saved membership or spread geometry is unavailable"):
    val unknown = SpreadId(new UUID(9L, 9L))

    Vector(
      CompositionResult.AlbumNotFound,
      CompositionResult.Failed(AlbumCompositionRepository.Failure.Unavailable),
      CompositionResult.Found(NonEmptyList.one(Member(unknown, maybeChapter = None)))
    ).map(_.pure[IO]).appended(new RuntimeException("membership unavailable").raiseError[IO, CompositionResult]).traverse_ { membership =>
      val reader = buildReader(membership = membership, spreads = Map(unknown -> SpreadResult.SpreadNotFound))

      reader.read(albumId).map(result => assertEquals(result, Result.Failed))
    }

  test("should fail on incoherent saved openings and unavailable chapter gear"):
    val found        = ChapterRepository.GearReadResult.Found(savedChapter.gear)
    val chapterStart = Located.ChapterOpening(savedChapter.metadata.id, savedChapter.opening)
    val complete     = Vector[Located](Located.AlbumOpening(savedAlbum.opening)) ++ collectSpreads(savedChapter)
    val extraAlbum   = Located.AlbumOpening(savedAlbum.opening.copy(id = SpreadId(new UUID(8L, 2L))))
    val extraChapter = Located.ChapterOpening(savedChapter.metadata.id, savedChapter.opening.copy(id = SpreadId(new UUID(8L, 1L))))
    val cases        = Vector(
      (members = Vector[Located](chapterStart), gear = found),
      (members = complete :+ extraAlbum, gear = found),
      (members = Vector[Located](Located.AlbumOpening(savedAlbum.opening)), gear = found),
      (members = complete :+ extraChapter, gear = found),
      (members = complete, gear = ChapterRepository.GearReadResult.NotFound),
      (members = complete, gear = ChapterRepository.GearReadResult.Failed)
    )

    cases.traverse_ { case (members, gearRead) =>
      val reader = buildReader(
        membership = collectMembership(members).pure[IO],
        spreads = spreadReplies(members),
        chapterGear = Map(savedChapter.metadata.id -> gearRead)
      )

      reader.read(albumId).map(result => assertEquals(result, Result.Failed))
    }

  private def buildSlot(index: Long) = SpreadSlot.Photo(PhotoSpreadSlotId(new UUID(4L, index)), box, Set.empty[SpreadEdge])

  private def buildChapter(index: Long, name: DestinationName, gear: GearSelection) =
    val chapterOpening = Spread.ChapterStart(SpreadId(new UUID(5L, index)), template, Vector(buildSlot(index)), textSlot, Vector.empty)
    val spread         = Spread.PhotosOnly(SpreadId(new UUID(6L, index)), template, NonEmptyList.one(buildSlot(index + 10L)), Vector.empty)
    val period         = VisitPeriod(LocalDate.of(2025, 1, index.toInt), days = 1L)
    val metadata       =
      ChapterMetadata(ChapterId(new UUID(7L, index)), Destination(name, NonEmptyList.one(country)), period, "/photos/saved", s"$name text")
    Chapter(metadata, gear, chapterOpening, Vector(spread))

  private def collectSpreads(chapter: Chapter) =
    Vector[Located](Located.ChapterOpening(chapter.metadata.id, chapter.opening)) ++ chapter.spreads.map(Located.Photo(chapter.metadata.id, _))

  private def collectMembership(located: Vector[Located]) =
    val members = located.map(value => Member(value.spread.id, maybeChapter = None))
    CompositionResult.Found(NonEmptyList.fromList(members.toList).getOrElse(fail("Expected members")))

  private def spreadReplies(located: Vector[Located]): Map[SpreadId, SpreadResult] =
    located.iterator.map(value => value.spread.id -> SpreadResult.Found(value)).toMap

  private def buildReader(
      metadata: AlbumRepository.MetadataResult = AlbumRepository.MetadataResult.Found(AlbumRepository.Metadata(albumId, savedAlbum.details)),
      chapters: AlbumRepository.ChaptersResult = AlbumRepository.ChaptersResult.Found(Vector(savedChapter.metadata)),
      membership: IO[CompositionResult] = collectMembership(Located.AlbumOpening(savedAlbum.opening) +: collectSpreads(savedChapter)).pure[IO],
      spreads: Map[SpreadId, SpreadResult] = spreadReplies(Located.AlbumOpening(savedAlbum.opening) +: collectSpreads(savedChapter)),
      chapterGear: Map[ChapterId, ChapterRepository.GearReadResult] =
        Map(savedChapter.metadata.id -> ChapterRepository.GearReadResult.Found(savedChapter.gear))
  ) =
    def readAlbum[A](id: AlbumId)(response: A) =
      if id.value === albumId.value then response.pure[IO]
      else new AssertionError(s"Unexpected album $id").raiseError[IO, A]

    val albums = new AlbumRepository.MetadataReader[IO] with AlbumRepository.ChapterReader[IO]:
      override def readMetadata(id: AlbumId): IO[AlbumRepository.MetadataResult] = readAlbum(id)(metadata)
      override def readChapters(id: AlbumId): IO[AlbumRepository.ChaptersResult] = readAlbum(id)(chapters)

    val composition = new AlbumCompositionRepository.MembershipReader[IO] with AlbumCompositionRepository.SpreadReader[IO]:
      override def readOpening(id: AlbumId, maybeChapter: Option[ChapterId]): IO[AlbumCompositionRepository.OpeningResult] =
        fail("Reading uses membership")
      override def readComposition(id: AlbumId): IO[CompositionResult]         = readAlbum(id)(()) >> membership
      override def findSpread(id: AlbumId, member: SpreadId): IO[SpreadResult] =
        readAlbum(id)(spreads.getOrElse(member, fail(s"Unexpected spread $member")))

    val selections = new ChapterRepository.GearReader[IO]:
      override def readGear(id: AlbumId, chapter: ChapterId): IO[ChapterRepository.GearReadResult] =
        readAlbum(id)(chapterGear.getOrElse(chapter, fail(s"Unexpected chapter $chapter")))
    SavedAlbumReader.make(albums, composition, selections)
