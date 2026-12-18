package photography.usecases.photo

import cats.data.NonEmptyList
import cats.effect.{Deferred, IO}
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.capabilities.Transaction
import photography.domain.album.*
import photography.ports.chapter.ChapterRepository
import photography.ports.photo.{PhotoPlacementRepository, PhotoRepository}

import java.time.LocalDateTime
import java.util.UUID

final class PhotoInventoryReaderComponentTest extends CatsEffectSuite:
  private given Logger[IO] = Slf4jLogger.getLogger[IO]
  private val chapter      = ChapterId(new UUID(0L, 1L))
  private val metadata     = PhotoMetadata(hash = "hash", maybeCapturedLocal = None, PhotoDimensions(width = 10, height = 10))
  private val thumbnail    =
    val thumbnailMetadataResult = ThumbnailMetadata.from(ThumbnailDimensions(width = 5, height = 5), ThumbnailQuality.Low, bytes = 1)
    Thumbnail(ThumbnailLocation(new UUID(0L, 2L)), version = "v", thumbnailMetadataResult.fold(message => fail(message), identity))
  private val photo =
    Photo(
      PhotoId(new UUID(0L, 3L)),
      chapter,
      OriginalPhoto(OriginalPhotoLocation(source = "/photos", filename = "z.jpg"), metadata),
      thumbnail,
      maybeCaption = None
    )

  test("should return photos in inventory order with their placements from one snapshot"):
    val dated = photo.copy(
      id = PhotoId(new UUID(0L, 4L)),
      original = photo.original.copy(metadata = metadata.copy(maybeCapturedLocal = LocalDateTime.of(2025, 1, 1, 0, 0).some))
    )
    val alpha =
      photo.copy(id = PhotoId(new UUID(0L, 5L)), original = photo.original.copy(location = photo.original.location.copy(filename = "a.jpg")))
    val upper =
      photo.copy(id = PhotoId(new UUID(0L, 6L)), original = photo.original.copy(location = photo.original.location.copy(filename = "A.jpg")))
    val inventory                     = PhotoInventoryReader.Inventory(photos = Vector(dated, upper, alpha, photo), placed = Set(photo.id))
    val listed                        = PhotoRepository.ListResult.Listed(photos = Vector(photo, alpha, dated, upper))
    val placed                        = PhotoPlacementRepository.FindResult.Found(photos = Set(photo.id))
    val snapshotOpened                = Deferred.unsafe[IO, Unit]
    def readSnapshot[A](query: IO[A]) =
      snapshotOpened.complete(()).flatMap: firstSnapshot =>
        if firstSnapshot then query
        else new AssertionError("Inventory opened another snapshot").raiseError[IO, A]
    val reader = buildReader(listed, placed, transact = [A] => (query: IO[A]) => readSnapshot(query))

    reader.read(chapter).map(result => assertEquals(result, PhotoInventoryReader.ListResult.Listed(inventory)))

  test("should report either inventory boundary failure"):
    Vector(
      (photos = PhotoRepository.ListResult.Failed, placements = emptyPlacements),
      (photos = emptyPhotos, placements = PhotoPlacementRepository.FindResult.Failed)
    ).traverse_ { case (photos, placements) =>
      buildReader(photos, placements).read(chapter).map(result => assertEquals(result, PhotoInventoryReader.ListResult.Failed))
    }

  test("should report a failed transaction as inventory failure"):
    val failure = new RuntimeException("transaction failed")
    val reader  = buildReader(emptyPhotos, emptyPlacements, transact = [A] => (_: IO[A]) => failure.raiseError[IO, A])

    reader.read(chapter).map(result => assertEquals(result, PhotoInventoryReader.ListResult.Failed))

  test("should distinguish a missing chapter from an existing empty inventory and failed source lookup"):
    val inventory = PhotoInventoryReader.Inventory(photos = Vector.empty[Photo], placed = Set.empty[PhotoId])
    Vector(
      ChapterRepository.SourceResult.ChapterNotFound -> PhotoInventoryReader.ListResult.ChapterNotFound,
      ChapterRepository.SourceResult.Failed          -> PhotoInventoryReader.ListResult.Failed,
      savedSource                                    -> PhotoInventoryReader.ListResult.Listed(inventory)
    ).traverse_ { case (source, expected) =>
      buildReader(emptyPhotos, emptyPlacements, source = source).read(chapter).map(result => assertEquals(result, expected))
    }

  private def emptyPhotos       = PhotoRepository.ListResult.Listed(photos = Vector.empty[Photo])
  private def emptyPlacements   = PhotoPlacementRepository.FindResult.Found(photos = Set.empty[PhotoId])
  private def savedSource       = ChapterRepository.SourceResult.Found(AlbumId(new UUID(0L, 99L)), source = "/photos")
  private def failUnexpected[A] = new AssertionError("Unexpected inventory dependency operation").raiseError[IO, A]

  private def buildReader(
      listed: PhotoRepository.ListResult,
      placed: PhotoPlacementRepository.FindResult,
      transact: [A] => IO[A] => IO[A] = [A] => (query: IO[A]) => query,
      source: ChapterRepository.SourceResult = savedSource
  ) =
    given Transaction[IO, IO] with
      override def run[A](program: IO[A]): IO[A]     = transact[A](program)
      override def resolve[A](program: IO[A]): IO[A] = failUnexpected
    val photos = new PhotoRepository[IO]:
      override def find(photo: PhotoId): IO[PhotoRepository.FindResult]                                              = failUnexpected
      override def saveCaption(chapter: ChapterId, id: PhotoId, text: String): IO[PhotoRepository.SaveCaptionResult] = failUnexpected
      override def listChapter(id: ChapterId): IO[PhotoRepository.ListResult]                                        =
        if id.value === chapter.value then listed.pure[IO] else failUnexpected
      override def save(photo: Photo): IO[PhotoRepository.WriteResult]                                      = failUnexpected
      override def retire(intent: PhotoWriteIntent.Retirement): IO[PhotoRepository.WriteResult]             = failUnexpected
      override def recordWrite(intent: PhotoWriteIntent.Publication): IO[PhotoRepository.RecordWriteResult] = failUnexpected
      override def completeWrite(id: PhotoWriteIntentId): IO[PhotoRepository.CompleteWriteResult]           = failUnexpected
      override def listUnfinishedWrites: IO[PhotoRepository.ListUnfinishedWritesResult]                     = failUnexpected
    val placements = new PhotoPlacementRepository[IO]:
      override def findPlacedPhotos(id: ChapterId): IO[PhotoPlacementRepository.FindResult] =
        if id.value === chapter.value then placed.pure[IO] else failUnexpected
      override def inspect(album: AlbumId, maybeChapter: Option[ChapterId], photo: PhotoId): IO[PhotoPlacementRepository.InspectResult] =
        failUnexpected
    val chapters = new ChapterRepository.Metadata[IO]:
      override def saveDescription(album: AlbumId, chapter: ChapterId, text: String): IO[ChapterRepository.SaveDescriptionResult] = failUnexpected
      override def findSource(id: ChapterId): IO[ChapterRepository.SourceResult]                                                  =
        if id.value === chapter.value then source.pure[IO] else failUnexpected
      override def create(album: AlbumId, chapter: ChapterRepository.NewChapter, order: NonEmptyList[ChapterId]): IO[ChapterRepository.CreateResult] =
        failUnexpected
      override def update(command: ChapterRepository.Update): IO[ChapterRepository.UpdateResult] = failUnexpected
    PhotoInventoryReader.make[IO, IO](photos, placements, chapters)
