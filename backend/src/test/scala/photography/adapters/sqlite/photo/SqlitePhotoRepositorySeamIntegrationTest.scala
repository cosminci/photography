package photography.adapters.sqlite.photo

import cats.Eq
import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import io.github.iltotore.iron.constraint.all.{Blank, Not}
import io.github.iltotore.iron.constraint.collection.MinLength
import io.github.iltotore.iron.{:|, autoRefine, refineEither}
import munit.CatsEffectSuite
import org.typelevel.doobie.ConnectionIO
import org.typelevel.doobie.implicits.*
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.adapters.filesystem.{FilePhotoStorage, FileThumbnailStorage}
import photography.adapters.sqlite.SqliteCodecs.given
import photography.adapters.sqlite.{FlywayMigrator, SqliteConnection}
import photography.capabilities.{IdGenerator, Transaction}
import photography.domain.album.*
import photography.ports.photo.PhotoRepository.*
import photography.ports.photo.{PhotoStorage, PhotoThumbnailGenerator, ThumbnailStorage}
import photography.syntax.SyncSyntax.*
import photography.usecases.photo.{PhotoManager, PhotoWriteReconciler}

import java.nio.file.{Files, Path}
import java.time.LocalDateTime
import java.util.UUID

final class SqlitePhotoRepositorySeamIntegrationTest extends CatsEffectSuite:
  private given Logger[IO]           = Slf4jLogger.getLogger[IO]
  private given Logger[ConnectionIO] = Slf4jLogger.getLogger[ConnectionIO]
  private given IdGenerator[IO] with
    override def generateId: IO[UUID] = new UUID(0L, 8L).pure[IO]
  private val chapter  = ChapterId(new UUID(0L, 1L))
  private val photoId  = PhotoId(new UUID(0L, 2L))
  private val writeId  = PhotoWriteIntentId(new UUID(0L, 3L))
  private val location = ThumbnailLocation(new UUID(0L, 4L))
  private val metadata =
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
  private val content = PhotoContent(Vector(1.toByte).refineEither[MinLength[1]].fold(message => fail(message), identity))
  private val image   = EncodedThumbnail.from(Vector(1.toByte), thumbnail.dimensions, thumbnail.quality).fold(message => fail(message), identity)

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

  test("should roll back failed caption statements and composed transactions without touching complete photo state"):
    buildDatabase.use: path =>
      buildTransactor(path).use: xa =>
        val repository = SqlitePhotoRepository.make
        val reject     = sql"""CREATE TRIGGER reject_caption BEFORE UPDATE OF caption ON photo BEGIN
          UPDATE photo SET source_hash = 'partial' WHERE id = OLD.id;
          SELECT RAISE(FAIL, 'Rejected caption');
        END""".update.run
        val ignore = sql"""CREATE TRIGGER reject_caption BEFORE UPDATE OF caption ON photo BEGIN
          UPDATE photo SET source_hash = 'partial' WHERE id = OLD.id;
          SELECT RAISE(IGNORE);
        END""".update.run
        val abortTransaction = sql"""CREATE TRIGGER reject_caption BEFORE UPDATE OF caption ON photo BEGIN
          SELECT RAISE(ROLLBACK, 'Caption transaction aborted');
        END""".update.run
        val abortedCaption = repository.saveCaption(chapter, photoId, text = "") >>
          new IllegalStateException("Abort transaction").raiseError[ConnectionIO, Unit]

        for
          _                       <- (seed >> repository.save(photo)).transact(xa)
          _                       <- reject.transact(xa)
          failed                  <- repository.saveCaption(chapter, photoId, text = "Rejected").transact(xa)
          retained                <- repository.listChapter(chapter).transact(xa)
          _                       <- sql"DROP TRIGGER reject_caption".update.run.transact(xa)
          _                       <- ignore.transact(xa)
          ignored                 <- repository.saveCaption(chapter, photoId, text = "").transact(xa)
          ignoredPhotos           <- repository.listChapter(chapter).transact(xa)
          _                       <- sql"DROP TRIGGER reject_caption".update.run.transact(xa)
          rolledBackCaptionResult <- abortedCaption.transact(xa).attempt
          finalPhotos             <- repository.listChapter(chapter).transact(xa)
          _                       <- abortTransaction.transact(xa)
          uncertainCaptionResult  <- repository.saveCaption(chapter, photoId, text = "").transact(xa).attempt
        yield
          failed match
            case SaveCaptionResult.Failed(cause) => assert(cause.getMessage.contains("Rejected caption"))
            case result                          => fail(s"Expected rejected caption cause, obtained $result")
          assertEquals(retained, ListResult.Listed(photos = Vector(photo)))
          ignored match
            case SaveCaptionResult.Failed(cause) => assertEquals(cause.getMessage, "Caption update did not change the existing photo")
            case result                          => fail(s"Expected ignored caption cause, obtained $result")
          assertEquals(ignoredPhotos, ListResult.Listed(photos = Vector(photo)))
          assert(rolledBackCaptionResult.isLeft)
          assertEquals(finalPhotos, ListResult.Listed(photos = Vector(photo)))
          uncertainCaptionResult match
            case Left(cause) =>
              assert(cause.getMessage.contains("Caption transaction aborted"))
              assert(cause.getSuppressed.toVector.exists(_.getMessage.contains("savepoint")))
            case unexpectedCaptionResult => fail(s"Expected uncertain rollback acknowledgement with both causes, obtained $unexpectedCaptionResult")

  test("should expose uncertain caption acknowledgements while authoritative SQLite state retains the actual commit"):
    Vector(false, true).traverse_ { committed =>
      buildDatabase.use: path =>
        buildTransactor(path).use: xa =>
          val repository = SqlitePhotoRepository.make
          given Transaction[ConnectionIO, IO] with
            override def run[A](program: ConnectionIO[A]): IO[A] =
              val lost = new IllegalStateException("Lost acknowledgement").raiseError[IO, A]
              if committed then program.transact(xa) >> lost else lost
            override def resolve[A](program: ConnectionIO[A]): IO[A] =
              new AssertionError("Unexpected automatic reconciliation").raiseError[IO, A]

          val thumbnails = FileThumbnailStorage.make[IO](path.getParent)
          val originals  = FilePhotoStorage.make[IO]
          val manager    = PhotoManager.make(originals, thumbnails, repository, buildGenerator, PhotoWriteReconciler.make(repository, thumbnails))
          val expected   = if committed then photo.copy(maybeCaption = "日本\nVacanță".some) else photo

          for
            _      <- (seed >> repository.save(photo)).transact(xa)
            result <- manager.saveCaption(chapter, photoId, text = "日本\nVacanță")
            actual <- repository.listChapter(chapter).transact(xa)
          yield
            assertEquals(result, PhotoManager.SaveCaptionResult.Uncertain)
            assertEquals(actual, ListResult.Listed(photos = Vector(expected)))
    }

  test("should retain complete photos and write evidence across database reopening"):
    buildDatabase.use: path =>
      val repository          = SqlitePhotoRepository.make
      val replacementMetadata = ThumbnailMetadata.from(thumbnail.dimensions, ThumbnailQuality.Low, bytes = thumbnail.bytes)
        .fold(message => fail(message), identity)
      val replacement = photo.copy(
        original = photo.original.copy(metadata = metadata.copy(hash = "edited", maybeCapturedLocal = none[LocalDateTime])),
        thumbnail = thumbnail.copy(location = ThumbnailLocation(new UUID(0L, 10L)), metadata = replacementMetadata)
      )

      val persist = buildTransactor(path).use: xa =>
        (seed >> repository.recordWrite(publication) >> repository.save(photo) >> insertCoverPlacement).transact(xa)

      persist >> buildTransactor(path).use: xa =>
        for
          pending <- repository.listUnfinishedWrites.transact(xa)
          listed  <- repository.listChapter(chapter).transact(xa)
          _       <- repository.save(replacement).transact(xa)
          changed <- repository.listChapter(chapter).transact(xa)
          placed  <- sql"SELECT photo_id FROM placement".query[UUID].to[Vector].transact(xa)
          _       <- repository.completeWrite(writeId).transact(xa)
          _       <- repository.completeWrite(writeId).transact(xa)
          cleared <- repository.listUnfinishedWrites.transact(xa)
        yield
          assertEquals(pending, ListUnfinishedWritesResult.Listed(intents = Vector(publication)))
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
        buildDatabase.use: path =>
          buildTransactor(path).use: xa =>
            val repository = SqlitePhotoRepository.make

            for
              _ <- (seed >> repository.save(photo) >> sql"PRAGMA ignore_check_constraints = ON".update.run >> corrupt.update.run).transact(xa)
              listChapterResult <- repository.listChapter(chapter).transact(xa).attempt
            yield assert(listChapterResult.isLeft)
      }

  test("should report unavailable photo and journal tables as typed failures"):
    buildDatabase.use: path =>
      buildTransactor(path).use: xa =>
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
      buildDatabase.use: path =>
        buildTransactor(path).use: xa =>
          val repository = SqlitePhotoRepository.make
          val corrupt    = sql"PRAGMA ignore_check_constraints = ON".update.run >> corruption.update.run >>
            sql"PRAGMA ignore_check_constraints = OFF".update.run

          for
            _                          <- (seed >> repository.recordWrite(publication) >> corrupt).transact(xa)
            listUnfinishedWritesResult <- repository.listUnfinishedWrites.transact(xa).attempt
          yield listUnfinishedWritesResult match
            case Left(error: IllegalArgumentException) => assertEquals(error.getMessage, "Invalid photo write evidence")
            case unexpectedWriteResult                 => fail(s"Expected invalid write evidence rejection, obtained $unexpectedWriteResult")
    }

  test("should resolve live uncertain commits or recover retained evidence from reopened SQLite and managed files"):
    Vector(false, true).traverse_ { retiring =>
      Vector(false, true).traverse_ { committed =>
        Finalization.values.toVector.traverse_ { finalization =>
          (buildDatabase, buildDirectory).tupled.use { case (path, root) =>
            val repository       = SqlitePhotoRepository.make
            val storage          = FileThumbnailStorage.make[IO](root)
            val fresh            = ThumbnailLocation(new UUID(0L, 8L))
            val intentId         = PhotoWriteIntentId(new UUID(0L, 8L))
            val expectedLocation = if retiring || !committed then location else fresh
            val expectedPhotos   = if retiring && committed then Vector.empty[PhotoId] else Vector(photo.id)
            val expectedPending  = if (retiring && !committed) || finalization === Finalization.Complete then 0 else 1
            val expectedIntent   = PhotoWriteIntent.Publication(intentId, chapter, photoId, fresh, maybePrevious = location.some)
            val expectedEvidence = ListUnfinishedWritesResult.Listed(intents = Vector(expectedIntent))
            val error            = new IllegalStateException("Interrupted commit acknowledgement")
            val generator        = buildGenerator

            val interrupt = buildTransactor(path).use: xa =>
              val storageBoundary = new PhotoStorage[IO]:
                override def discoverOriginals(source: PhotoSource): IO[PhotoStorage.DiscoveryResult] =
                  val originals = if retiring then Vector.empty[OriginalPhotoLocation] else Vector(photo.original.location)
                  PhotoStorage.DiscoveryResult.Complete(originals = originals, unsupportedCount = 0).pure[IO]
                override def readOriginal(original: OriginalPhotoLocation): IO[PhotoStorage.ReadResult] =
                  PhotoStorage.ReadResult.Read(content, metadata.copy(hash = "changed")).pure[IO]
              val thumbnailBoundary = new ThumbnailStorage[IO]:
                override def read(location: ThumbnailLocation, version: String :| Not[Blank]): IO[ThumbnailStorage.ReadResult] =
                  new AssertionError("Unexpected thumbnail read").raiseError[IO, ThumbnailStorage.ReadResult]
                override def store(target: ThumbnailLocation, value: EncodedThumbnail): IO[ThumbnailStorage.StoreResult] =
                  val verifyPublication = repository.listUnfinishedWrites.transact(xa).flatMap: pending =>
                    IO:
                      assert(!retiring)
                      assertEquals(pending, expectedEvidence)
                      assertEquals(target, fresh)
                      assertEquals(value, image)
                  verifyPublication >> storage.store(target, value)
                override def remove(target: ThumbnailLocation): IO[ThumbnailStorage.RemoveResult] =
                  if finalization === Finalization.CleanupFailed then ThumbnailStorage.RemoveResult.Failed(error).pure[IO]
                  else storage.remove(target)
              val calls       = Ref.unsafe[IO, Int](0)
              val resolutions = Ref.unsafe[IO, Int](0)
              given Transaction[ConnectionIO, IO] with
                override def run[A](program: ConnectionIO[A]): IO[A] =
                  calls.updateAndGet(_ + 1).flatMap: count =>
                    val publicationOrRemoval = count === (if retiring then 2 else 3)
                    if !publicationOrRemoval then program.transact(xa)
                    else if committed then program.transact(xa) >> error.raiseError[IO, A]
                    else (program >> error.raiseError[ConnectionIO, A]).transact(xa)
                override def resolve[A](program: ConnectionIO[A]): IO[A] =
                  resolutions.updateAndGet(_ + 1).flatMap: count =>
                    val fails = finalization === Finalization.Unreadable || (finalization === Finalization.CompletionFailed && count === 2)
                    if fails then error.raiseError[IO, A] else program.transact(xa)

              def manager = PhotoManager.make(
                storageBoundary,
                thumbnailBoundary,
                repository,
                generator,
                PhotoWriteReconciler.make(repository, thumbnailBoundary)
              )
              for
                _       <- (seed >> repository.save(photo)).transact(xa)
                _       <- storage.store(location, image)
                _       <- Files.write(root.resolve("unrelated.jpg"), Array(7.toByte)).blocking[IO]
                result  <- manager.refresh(chapter, photo.original.location.source)
                pending <- repository.listUnfinishedWrites.transact(xa)
                before  <- Files.exists(root.resolve(s"${location.value}.jpg")).blocking[IO]
              yield
                assert(result.issues.contains(PhotoManager.Issue.Persistence))
                assert(!result.issues.contains(PhotoManager.Issue.Storage))
                assertEquals(before, !committed || finalization === Finalization.Unreadable || finalization === Finalization.CleanupFailed)
                pending match
                  case listed: ListUnfinishedWritesResult.Listed => assertEquals(listed.intents.size, expectedPending)
                  case ListUnfinishedWritesResult.Failed         => fail("Expected persisted evidence")

            interrupt >> buildTransactor(path).use: xa =>
              given Transaction[ConnectionIO, IO] with
                override def run[A](program: ConnectionIO[A]): IO[A]     = program.transact(xa)
                override def resolve[A](program: ConnectionIO[A]): IO[A] = program.transact(xa)
              val reconciler = PhotoWriteReconciler.make(repository, storage)

              for
                recovered <- reconciler.reconcileUnfinished
                repeated  <- reconciler.reconcileUnfinished
                listed    <- repository.listChapter(chapter).transact(xa)
                pending   <- repository.listUnfinishedWrites.transact(xa)
                oldExists <- Files.exists(root.resolve(s"${location.value}.jpg")).blocking[IO]
                newExists <- Files.exists(root.resolve(s"${fresh.value}.jpg")).blocking[IO]
                unrelated <- Files.readAllBytes(root.resolve("unrelated.jpg")).blocking[IO]
              yield
                assertEquals(recovered, PhotoWriteReconciler.ReconcileResult.Reconciled)
                assertEquals(repeated, PhotoWriteReconciler.ReconcileResult.Reconciled)
                listed match
                  case current: ListResult.Listed =>
                    assertEquals(current.photos.map(_.id), expectedPhotos)
                    assertEquals(current.photos.map(_.thumbnail.location), expectedPhotos.map(_ => expectedLocation))
                  case ListResult.Failed => fail("Expected complete photos")
                assertEquals(pending, ListUnfinishedWritesResult.Listed(intents = Vector.empty[PhotoWriteIntent]))
                assertEquals(oldExists, !committed)
                assertEquals(newExists, !retiring && committed)
                assertEquals(unrelated.toVector, Vector(7.toByte))
          }
        }
      }
    }

  test("should recover a cancelled live storage attempt without losing the previous photo or unrelated files"):
    (buildDatabase, buildDirectory).tupled.use { case (path, root) =>
      val repository      = SqlitePhotoRepository.make
      val storage         = FileThumbnailStorage.make[IO](root)
      val fresh           = ThumbnailLocation(new UUID(0L, 8L))
      val intent          = PhotoWriteIntent.Publication(PhotoWriteIntentId(new UUID(0L, 8L)), chapter, photoId, fresh, maybePrevious = location.some)
      val expectedPending = ListUnfinishedWritesResult.Listed(intents = Vector(intent))
      val generator       = buildGenerator
      val error           = new IllegalStateException("Cancelled storage attempt")
      val cancel          = buildTransactor(path).use: xa =>
        given Transaction[ConnectionIO, IO] with
          override def run[A](program: ConnectionIO[A]): IO[A]     = program.transact(xa)
          override def resolve[A](program: ConnectionIO[A]): IO[A] = program.transact(xa)
        val source = new PhotoStorage[IO]:
          override def discoverOriginals(value: PhotoSource): IO[PhotoStorage.DiscoveryResult] =
            PhotoStorage.DiscoveryResult.Complete(originals = Vector(photo.original.location), unsupportedCount = 0).pure[IO]
          override def readOriginal(original: OriginalPhotoLocation): IO[PhotoStorage.ReadResult] =
            PhotoStorage.ReadResult.Read(content, metadata.copy(hash = "changed")).pure[IO]
        val interruptedStorage = new ThumbnailStorage[IO]:
          override def read(location: ThumbnailLocation, version: String :| Not[Blank]): IO[ThumbnailStorage.ReadResult] =
            new AssertionError("Unexpected thumbnail read").raiseError[IO, ThumbnailStorage.ReadResult]
          override def store(target: ThumbnailLocation, value: EncodedThumbnail): IO[ThumbnailStorage.StoreResult] =
            val partial = root.resolve(s"${target.value}.tmp")
            storage.store(target, value) >> Files.write(partial, Array(2.toByte)).blocking[IO] >>
              IO.canceled.as(ThumbnailStorage.StoreResult.Failed(error))
          override def remove(target: ThumbnailLocation): IO[ThumbnailStorage.RemoveResult] =
            ThumbnailStorage.RemoveResult.Failed(error).pure[IO]

        def manager =
          val reconciler = PhotoWriteReconciler.make(repository, interruptedStorage)
          PhotoManager.make(source, interruptedStorage, repository, generator, reconciler)

        for
          _       <- (seed >> repository.save(photo)).transact(xa)
          _       <- storage.store(location, image)
          _       <- Files.write(root.resolve("unrelated.jpg"), Array(7.toByte)).blocking[IO]
          worker  <- manager.refresh(chapter, photo.original.location.source).start
          outcome <- worker.join
          pending <- repository.listUnfinishedWrites.transact(xa)
          listed  <- repository.listChapter(chapter).transact(xa)
        yield
          assert(outcome.isCanceled)
          assertEquals(pending, expectedPending)
          assertEquals(listed, ListResult.Listed(photos = Vector(photo)))

      cancel >> buildTransactor(path).use: xa =>
        given Transaction[ConnectionIO, IO] with
          override def run[A](program: ConnectionIO[A]): IO[A]     = program.transact(xa)
          override def resolve[A](program: ConnectionIO[A]): IO[A] = program.transact(xa)
        val reconciler = PhotoWriteReconciler.make(repository, storage)

        for
          result        <- reconciler.reconcileUnfinished
          pending       <- repository.listUnfinishedWrites.transact(xa)
          listed        <- repository.listChapter(chapter).transact(xa)
          finalExists   <- Files.exists(root.resolve(s"${fresh.value}.jpg")).blocking[IO]
          partialExists <- Files.exists(root.resolve(s"${fresh.value}.tmp")).blocking[IO]
          oldBytes      <- Files.readAllBytes(root.resolve(s"${location.value}.jpg")).blocking[IO]
          unrelated     <- Files.readAllBytes(root.resolve("unrelated.jpg")).blocking[IO]
        yield
          assertEquals(result, PhotoWriteReconciler.ReconcileResult.Reconciled)
          assertEquals(pending, ListUnfinishedWritesResult.Listed(intents = Vector.empty[PhotoWriteIntent]))
          assertEquals(listed, ListResult.Listed(photos = Vector(photo)))
          assertEquals((finalExists, partialExists), (false, false))
          assertEquals(oldBytes.toVector, image.bytes: Vector[Byte])
          assertEquals(unrelated.toVector, Vector(7.toByte))
    }

  private enum Finalization:
    case Unreadable, CleanupFailed, CompletionFailed, Complete
  private given Eq[Finalization] = Eq.fromUniversalEquals
  private def buildGenerator     =
    new PhotoThumbnailGenerator[IO]:
      override def quality: ThumbnailQuality                                                   = image.metadata.quality
      override def generate(bytes: PhotoContent): IO[PhotoThumbnailGenerator.GenerationResult] =
        PhotoThumbnailGenerator.GenerationResult.Generated(image).pure[IO]

  private def buildDirectory =
    Resource.make(Files.createTempDirectory(Path.of("target"), "live-write-").toAbsolutePath.blocking[IO]): root =>
      Vector(s"${location.value}.jpg", s"${new UUID(0L, 8L)}.jpg", s"${new UUID(0L, 8L)}.tmp", "unrelated.jpg").traverse_ { name =>
        Files.deleteIfExists(root.resolve(name)).blocking[IO].void
      } >> Files.deleteIfExists(root).blocking[IO].void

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
