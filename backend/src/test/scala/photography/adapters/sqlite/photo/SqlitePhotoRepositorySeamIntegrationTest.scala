package photography.adapters.sqlite.photo

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.typelevel.doobie.implicits.*
import org.typelevel.doobie.{ConnectionIO, Transactor}
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.adapters.sqlite.SqliteCodecs.given
import photography.adapters.sqlite.{FlywayMigrator, SqliteConnection}
import photography.domain.album.*
import photography.ports.photo.PhotoRepository.*
import photography.syntax.SyncSyntax.*

import java.nio.file.{Files, Path}
import java.time.LocalDateTime
import java.util.UUID

final class SqlitePhotoRepositorySeamIntegrationTest extends CatsEffectSuite:
  private given Logger[ConnectionIO] = Slf4jLogger.getLogger[ConnectionIO]
  private val chapter                = ChapterId(new UUID(0L, 1L))
  private val photoId                = PhotoId(new UUID(0L, 2L))
  private val writeId                = PhotoWriteIntentId(new UUID(0L, 3L))
  private val location               = ThumbnailLocation(new UUID(0L, 4L))
  private val metadata               =
    PhotoMetadata(hash = "hash", maybeCapturedLocal = LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123456789).some, PhotoDimensions(width = 10, height = 20))
  private val thumbnailMetadata = ThumbnailMetadata.from(ThumbnailDimensions(width = 5, height = 10), ThumbnailQuality.Standard, bytes = 1)
    .fold(message => fail(message), identity)
  private val thumbnail = Thumbnail(location, version = "version", thumbnailMetadata)
  private val photo     =
    Photo(
      photoId,
      chapter,
      OriginalPhoto(OriginalPhotoLocation(source = "/photos", filename = "one.jpg"), metadata),
      thumbnail,
      maybeCaption = "caption".some
    )
  private val publication: PhotoWriteIntent.Publication =
    PhotoWriteIntent.Publication(writeId, chapter, photoId, location, maybePrevious = none[ThumbnailLocation])
  private val retirement: PhotoWriteIntent.Retirement = PhotoWriteIntent.Retirement(writeId, chapter, photoId, location)

  test("should retain current authored captions when a stale import snapshot updates every source and thumbnail field"):
    buildDatabase.use: path =>
      val repository = SqlitePhotoRepository.make
      val placements = sql"""SELECT id, photo_id, kind, spread_photo_slot_id, cover_slot_id, shift_x, shift_y, mirrored, zoom, caption_corner
        FROM placement ORDER BY id""".query[(String, String, String, Option[String], Option[String], Double, Double, Int, Double, Option[String])]
        .to[Vector]
      val replacementMetadata = ThumbnailMetadata.from(ThumbnailDimensions(width = 15, height = 20), ThumbnailQuality.High, bytes = 12)
        .fold(message => fail(message), identity)
      val replacedThumbnail = thumbnail.copy(
        location = ThumbnailLocation(new UUID(0L, 10L)),
        version = "new version",
        metadata = replacementMetadata
      )
      val replacedMetadata =
        metadata.copy(hash = "new hash", maybeCapturedLocal = none[LocalDateTime], dimensions = PhotoDimensions(width = 30, height = 40))
      val replacedOriginal = OriginalPhoto(photo.original.location.copy(filename = "changed.jpg"), replacedMetadata)
      val replacement      = photo.copy(original = replacedOriginal, thumbnail = replacedThumbnail)

      val persist = buildTransactor(path).use: xa =>
        val seededPhoto = seed >> repository.save(photo) >> insertCoverPlacement

        for
          _                 <- seededPhoto.transact(xa)
          snapshot          <- repository.listChapter(chapter).transact(xa)
          beforePlacements  <- placements.transact(xa)
          edited            <- repository.saveCaption(chapter, photoId, text = "日本\nVacanță").transact(xa)
          captionOnly       <- repository.listChapter(chapter).transact(xa)
          individual        <- repository.find(photoId).transact(xa)
          missingIndividual <- repository.find(PhotoId(new UUID(0L, 999L))).transact(xa)
          regenerated       <- repository.save(replacement).transact(xa)
          listed            <- repository.listChapter(chapter).transact(xa)
          cleared           <- repository.saveCaption(chapter, photoId, text = "").transact(xa)
          replayed          <- repository.save(replacement).transact(xa)
          finalPhotos       <- repository.listChapter(chapter).transact(xa)
          missing           <- repository.saveCaption(chapter, PhotoId(new UUID(0L, 99L)), text = "missing").transact(xa)
          afterPlacements   <- placements.transact(xa)
        yield
          assertEquals(snapshot, ListResult.Listed(photos = Vector(photo)))
          assertEquals(edited, SaveCaptionResult.Saved)
          assertEquals(captionOnly, ListResult.Listed(photos = Vector(photo.copy(maybeCaption = "日本\nVacanță".some))))
          assertEquals(individual, FindResult.Found(photo.copy(maybeCaption = "日本\nVacanță".some)))
          assertEquals(missingIndividual, FindResult.NotFound)
          assertEquals(regenerated, WriteResult.Applied)
          assertEquals(listed, ListResult.Listed(photos = Vector(replacement.copy(maybeCaption = "日本\nVacanță".some))))
          assertEquals(cleared, SaveCaptionResult.Saved)
          assertEquals(replayed, WriteResult.Applied)
          assertEquals(finalPhotos, ListResult.Listed(photos = Vector(replacement.copy(maybeCaption = None))))
          assertEquals(missing, SaveCaptionResult.PhotoNotFound)
          assertEquals(afterPlacements, beforePlacements)

      persist >> buildTransactor(path).use: xa =>
        repository.listChapter(chapter).transact(xa).map(assertEquals(_, ListResult.Listed(photos = Vector(replacement.copy(maybeCaption = None)))))

  test("should roll back a rejected caption statement without touching complete photo state"):
    buildDatabase.flatMap(buildTransactor).use: xa =>
      val repository = SqlitePhotoRepository.make
      val reject     = sql"""CREATE TRIGGER reject_caption BEFORE UPDATE OF caption ON photo BEGIN
        UPDATE photo SET source_hash = 'partial' WHERE id = OLD.id;
        SELECT RAISE(FAIL, 'Rejected caption');
      END""".update.run

      for
        _        <- (seed >> repository.save(photo) >> reject).transact(xa)
        failed   <- repository.saveCaption(chapter, photoId, text = "Rejected").transact(xa)
        retained <- repository.listChapter(chapter).transact(xa)
      yield
        failed match
          case SaveCaptionResult.Failed(cause) => assert(cause.getMessage.contains("Rejected caption"))
          case result                          => fail(s"Expected rejected caption cause, obtained $result")
        assertEquals(retained, ListResult.Listed(photos = Vector(photo)))

  test("should report an ignored caption statement as failed without touching complete photo state"):
    buildDatabase.flatMap(buildTransactor).use: xa =>
      val repository = SqlitePhotoRepository.make
      val ignore     = sql"""CREATE TRIGGER reject_caption BEFORE UPDATE OF caption ON photo BEGIN
        UPDATE photo SET source_hash = 'partial' WHERE id = OLD.id;
        SELECT RAISE(IGNORE);
      END""".update.run

      for
        _             <- (seed >> repository.save(photo) >> ignore).transact(xa)
        ignored       <- repository.saveCaption(chapter, photoId, text = "").transact(xa)
        ignoredPhotos <- repository.listChapter(chapter).transact(xa)
      yield
        ignored match
          case SaveCaptionResult.Failed(cause) => assertEquals(cause.getMessage, "Caption update did not change the existing photo")
          case result                          => fail(s"Expected ignored caption cause, obtained $result")
        assertEquals(ignoredPhotos, ListResult.Listed(photos = Vector(photo)))

  test("should roll back a caption with its failed composed transaction"):
    buildDatabase.flatMap(buildTransactor).use: xa =>
      val repository     = SqlitePhotoRepository.make
      val abortedCaption = repository.saveCaption(chapter, photoId, text = "") >>
        new IllegalStateException("Abort transaction").raiseError[ConnectionIO, Unit]

      for
        _                       <- (seed >> repository.save(photo)).transact(xa)
        rolledBackCaptionResult <- abortedCaption.transact(xa).attempt
        finalPhotos             <- repository.listChapter(chapter).transact(xa)
      yield
        assert(rolledBackCaptionResult.isLeft)
        assertEquals(finalPhotos, ListResult.Listed(photos = Vector(photo)))

  test("should raise both causes when a caption statement aborts its transaction"):
    buildDatabase.flatMap(buildTransactor).use: xa =>
      val repository       = SqlitePhotoRepository.make
      val abortTransaction = sql"""CREATE TRIGGER reject_caption BEFORE UPDATE OF caption ON photo BEGIN
        SELECT RAISE(ROLLBACK, 'Caption transaction aborted');
      END""".update.run
      val aborted = Transactor.oops.set(xa, sql"BEGIN".update.run.void >> xa.strategy.oops)

      for
        _                      <- (seed >> repository.save(photo) >> abortTransaction).transact(xa)
        uncertainCaptionResult <- repository.saveCaption(chapter, photoId, text = "").transact(aborted).attempt
      yield uncertainCaptionResult match
        case Left(cause) =>
          assert(cause.getMessage.contains("Caption transaction aborted"))
          assert(cause.getSuppressed.toVector.exists(_.getMessage.contains("savepoint")))
        case unexpectedCaptionResult => fail(s"Expected uncertain rollback acknowledgement with both causes, obtained $unexpectedCaptionResult")

  test("should retain complete photos and write evidence across database reopening"):
    buildDatabase.use: path =>
      val repository          = SqlitePhotoRepository.make
      val replacementMetadata = ThumbnailMetadata.from(thumbnail.dimensions, ThumbnailQuality.Low, bytes = thumbnail.bytes)
        .fold(message => fail(message), identity)
      val replacement = photo.copy(
        original = photo.original.copy(metadata = metadata.copy(hash = "edited", maybeCapturedLocal = none[LocalDateTime])),
        thumbnail = thumbnail.copy(location = ThumbnailLocation(new UUID(0L, 10L)), metadata = replacementMetadata)
      )
      val republication: PhotoWriteIntent.Publication =
        PhotoWriteIntent.Publication(PhotoWriteIntentId(new UUID(0L, 12L)), chapter, photoId, replacement.thumbnail.location, location.some)

      val writes = seed >> repository.recordWrite(publication) >> repository.save(photo) >> insertCoverPlacement >>
        repository.recordWrite(republication)
      val persist = buildTransactor(path).use(xa => writes.transact(xa))

      persist >> buildTransactor(path).use: xa =>
        for
          pending <- repository.listUnfinishedWrites.transact(xa)
          listed  <- repository.listChapter(chapter).transact(xa)
          _       <- repository.save(replacement).transact(xa)
          changed <- repository.listChapter(chapter).transact(xa)
          placed  <- sql"SELECT photo_id FROM placement".query[UUID].to[Vector].transact(xa)
          _       <- repository.completeWrite(writeId).transact(xa)
          _       <- repository.completeWrite(writeId).transact(xa)
          _       <- repository.completeWrite(republication.id).transact(xa)
          cleared <- repository.listUnfinishedWrites.transact(xa)
        yield
          assertEquals(pending, ListUnfinishedWritesResult.Listed(intents = Vector(publication, republication)))
          assertEquals(listed, ListResult.Listed(photos = Vector(photo)))
          assertEquals(changed, ListResult.Listed(photos = Vector(replacement)))
          assertEquals(placed, Vector(photoId.value))
          assertEquals(cleared, ListUnfinishedWritesResult.Listed(intents = Vector.empty[PhotoWriteIntent]))

  test("should roll back retirement evidence with removal and retain committed evidence after chapter deletion"):
    buildDatabase.use: path =>
      buildTransactor(path).use: xa =>
        val repository                            = SqlitePhotoRepository.make
        val repeated: PhotoWriteIntent.Retirement = PhotoWriteIntent.Retirement(PhotoWriteIntentId(new UUID(0L, 8L)), chapter, photoId, location)
        val removal                               = repository.retire(retirement)
        val rejected                              = removal >> new IllegalStateException("Reject transaction").raiseError[ConnectionIO, Unit]

        for
          _                   <- (seed >> repository.save(photo) >> insertCoverPlacement).transact(xa)
          rejectedWriteResult <- rejected.transact(xa).attempt
          retained            <- repository.listChapter(chapter).transact(xa)
          rolledBack          <- repository.listUnfinishedWrites.transact(xa)
          _                   <- removal.transact(xa)
          empty               <- repository.listChapter(chapter).transact(xa)
          absent              <- repository.retire(repeated).transact(xa)
          placements          <- sql"SELECT count(*) FROM placement".query[Int].unique.transact(xa)
          slots               <- sql"SELECT count(*) FROM cover_slot".query[Int].unique.transact(xa)
          _                   <- sql"DELETE FROM chapter WHERE id = ${chapter.value}".update.run.transact(xa)
          pending             <- repository.listUnfinishedWrites.transact(xa)
        yield
          assert(rejectedWriteResult.isLeft)
          assertEquals(retained, ListResult.Listed(photos = Vector(photo)))
          assertEquals(rolledBack, ListUnfinishedWritesResult.Listed(intents = Vector.empty[PhotoWriteIntent]))
          assertEquals(empty, ListResult.Listed(photos = Vector.empty[Photo]))
          assertEquals((placements, slots), (0, 1))
          assertEquals(pending, ListUnfinishedWritesResult.Listed(intents = Vector(retirement, repeated)))
          assertEquals(absent, WriteResult.Applied)

  test("should round-trip every thumbnail quality and reject moving a photo to another chapter"):
    buildDatabase.use: path =>
      buildTransactor(path).use: xa =>
        val repository     = SqlitePhotoRepository.make
        val otherChapter   = ChapterId(new UUID(0L, 9L))
        val insertChapter  = sql"INSERT INTO chapter VALUES (${otherChapter.value}, 'a', 'Trip', '', 0, 1, 1, '/other')"
        val checkQualities = ThumbnailQuality.values.toVector.traverse_ { quality =>
          val checked  = ThumbnailMetadata.from(thumbnail.dimensions, quality, bytes = thumbnail.bytes).fold(message => fail(message), identity)
          val complete = photo.copy(thumbnail = thumbnail.copy(metadata = checked))
          (repository.save(complete) >> repository.listChapter(chapter)).transact(xa)
            .map(actual => assertEquals(actual, ListResult.Listed(photos = Vector(complete))))
        }

        for
          _        <- seed.transact(xa)
          _        <- checkQualities
          _        <- insertChapter.update.run.transact(xa)
          rejected <- repository.save(photo.copy(chapter = otherChapter)).transact(xa)
          empty    <- repository.listChapter(otherChapter).transact(xa)
        yield
          assertEquals(rejected, WriteResult.Failed)
          assertEquals(empty, ListResult.Listed(photos = Vector.empty[Photo]))

  test("should reject malformed persisted photo representations rather than return invalid values"):
    Vector(
      sql"UPDATE photo SET source = '../escape.jpg'",
      sql"UPDATE photo SET captured_local = '2026-02-30T00:00:00.000000000'",
      sql"UPDATE photo SET captured_local = 'not-a-date'",
      sql"UPDATE photo SET thumbnail_quality = 'low', thumbnail_width = 1025",
      sql"UPDATE photo SET thumbnail_quality = 'standard', thumbnail_height = 1537",
      sql"UPDATE photo SET thumbnail_width = 4294967297",
      sql"UPDATE photo SET thumbnail_quality = 'low', thumbnail_bytes = 75001"
    )
      .traverse_ { corrupt =>
        buildDatabase.flatMap(buildTransactor).use: xa =>
          val repository = SqlitePhotoRepository.make

          for
            _ <- (seed >> repository.save(photo) >> sql"PRAGMA ignore_check_constraints = ON".update.run >> corrupt.update.run).transact(xa)
            listChapterResult <- repository.listChapter(chapter).transact(xa).attempt
          yield assert(listChapterResult.isLeft)
      }

  test("should report unavailable photo and journal tables as typed failures"):
    buildDatabase.flatMap(buildTransactor).use: xa =>
      val repository = SqlitePhotoRepository.make
      for
        _       <- sql"DROP TABLE photo".update.run.transact(xa)
        result  <- repository.find(photoId).transact(xa)
        listed  <- repository.listChapter(chapter).transact(xa)
        _       <- sql"DROP TABLE photo_write_intent".update.run.transact(xa)
        pending <- repository.listUnfinishedWrites.transact(xa)
      yield
        assertEquals(listed, ListResult.Failed)
        assertEquals(pending, ListUnfinishedWritesResult.Failed)
        result match
          case FindResult.Failed(_) => ()
          case other                => fail(s"Expected failed acquisition, obtained $other")

  test("should reject malformed persisted write evidence"):
    Vector(
      sql"UPDATE photo_write_intent SET kind = 'unknown'",
      sql"UPDATE photo_write_intent SET kind = 'retirement', previous = ${location.value}"
    ).traverse_ { corruption =>
      buildDatabase.flatMap(buildTransactor).use: xa =>
        val repository = SqlitePhotoRepository.make
        val corrupt    = sql"PRAGMA ignore_check_constraints = ON".update.run >> corruption.update.run >>
          sql"PRAGMA ignore_check_constraints = OFF".update.run
        val rejectionResult = (classOf[IllegalArgumentException].getName, "Invalid photo write evidence").asLeft[ListUnfinishedWritesResult]

        for
          _                          <- (seed >> repository.recordWrite(publication) >> corrupt).transact(xa)
          listUnfinishedWritesResult <- repository.listUnfinishedWrites.transact(xa).attempt
        yield assertEquals(listUnfinishedWritesResult.leftMap(error => (error.getClass.getName, error.getMessage)), rejectionResult)
    }

  private def insertCoverPlacement =
    sql"INSERT INTO cover VALUES ('a', 'front')".update.run >>
      sql"INSERT INTO cover_slot VALUES ('slot', 'a', 'front')".update.run >>
      sql"INSERT INTO placement VALUES ('placed', ${photoId.value}, 'cover', NULL, 'slot', 0, 0, 0, 1, NULL)".update.run.void

  private def seed =
    sql"INSERT INTO album (id, year, title, synopsis, created_at_ms) VALUES ('a', 2026, 'Album', '', 0)".update.run >>
      sql"INSERT INTO chapter VALUES (${chapter.value}, 'a', 'Trip', '', 0, 1, 0, '/photos')".update.run.void

  private def buildDatabase =
    Resource.make(Files.createTempFile(Path.of("target"), "photo-journal-", ".sqlite").blocking[IO]) { path =>
      Files.deleteIfExists(path).blocking[IO].void
    }.evalTap(path => FlywayMigrator.make[IO](path).use(_.migrate).void)

  private def buildTransactor(path: Path) =
    SqliteConnection.make[IO](SqliteConnection.Settings(path, connectionAcquisitionThreads = 1, maxSessions = 1)).buildTransactor
