package photography.usecases.photo

import photography.ports.photo.PhotoThumbnailGenerator

import cats.data.Kleisli
import cats.Id
import cats.effect.{Deferred, IO, Outcome, Ref}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import io.github.iltotore.iron.*
import io.github.iltotore.iron.autoRefine
import io.github.iltotore.iron.constraint.collection.MinLength
import io.github.iltotore.iron.constraint.all.{Blank, Not}
import munit.CatsEffectSuite
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.capabilities.{IdGenerator, Transaction}
import photography.domain.album.*
import photography.ports.photo.{PhotoRepository, PhotoStorage, ThumbnailStorage}
import photography.usecases.photo.PhotoManager.*
import java.util.UUID

final class PhotoManagerComponentTest extends CatsEffectSuite:
  private type Db[A] = Kleisli[IO, Unit, A]
  private given Logger[IO] = Slf4jLogger.getLogger[IO]
  private val chapter      = ChapterId(new UUID(0L, 1L))
  private val original     = OriginalPhotoLocation(source = "/photos/trip", filename = "one.jpg")
  private val metadata     = PhotoMetadata(hash = "original", maybeCapturedLocal = None, PhotoDimensions(width = 120, height = 80))
  private val content      = PhotoContent(Vector(1.toByte).refineEither[MinLength[1]].fold[PhotoBytes](message => fail(message), identity))
  private val encoded      = Vector(1.toByte).refineEither[ThumbnailBytesConstraint].fold[ThumbnailBytes](message => fail(message), identity)
  private val image        = EncodedThumbnail.from(encoded, ThumbnailDimensions(width = 60, height = 40), ThumbnailQuality.Standard)
    .fold(rejection => fail(rejection.diagnostic), identity)
  private val thumbnail      = Thumbnail(ThumbnailLocation(new UUID(0L, 3L)), version = "version", image.metadata)
  private val stored         = thumbnail.copy(location = ThumbnailLocation(new UUID(0L, 9L)))
  private val existing       = Photo(PhotoId(new UUID(0L, 4L)), chapter, original, metadata, thumbnail, maybeCaption = "Retained".some)
  private val complete       = PhotoStorage.DiscoveryResult.Complete(Vector(original), unsupportedCount = 2)
  private val absent         = PhotoStorage.DiscoveryResult.Complete(Vector.empty[OriginalPhotoLocation], unsupportedCount = 0)
  private val storedOriginal = PhotoStorage.ReadResult.Read(content, metadata)
  private val error          = new RuntimeException("boundary failed")

  test("should read the complete individual photo and distinguish missing, rejected and unavailable repository reads"):
    val cases = Vector(
      PhotoRepository.FindResult.Found(existing).pure[IO] -> ReadResult.Found(existing),
      PhotoRepository.FindResult.NotFound.pure[IO]        -> ReadResult.NotFound,
      PhotoRepository.FindResult.Failed.pure[IO]          -> ReadResult.Failed,
      error.raiseError[IO, PhotoRepository.FindResult]    -> ReadResult.Failed
    )

    cases.traverse_ { case (response, expected) =>
      Ref.of[IO, Vector[String]](Vector.empty).flatMap: events =>
        val manager = buildManager(Refs(events), maybeFound = response.some, resolving = events.update(_ :+ "resolve"))

        for
          result <- manager.read(existing.id)
          calls  <- events.get
        yield
          assertEquals(result, expected)
          assertEquals(calls, Vector("resolve", s"find:${existing.id.value}"))
    }

  test("should save exact captions and clear through the photo owner without import or read work"):
    val cases = Vector(
      PhotoRepository.SaveCaptionResult.Saved         -> SaveCaptionResult.Saved,
      PhotoRepository.SaveCaptionResult.PhotoNotFound -> SaveCaptionResult.PhotoNotFound,
      PhotoRepository.SaveCaptionResult.Failed        -> SaveCaptionResult.Failed,
      PhotoRepository.SaveCaptionResult.Uncertain     -> SaveCaptionResult.Uncertain
    )

    cases.traverse_ { case (response, expected) =>
      Ref.of[IO, Vector[String]](Vector.empty).flatMap: events =>
        val refs           = Refs(events)
        val manager        = buildManager(refs, caption = response.pure[IO])
        val texts          = Vector("日本\nVacanță", "", " ")
        val expectedEvents = texts.flatMap(text => Vector("transaction", s"caption:${existing.id.value}:$text"))

        for
          results <- texts.traverse(text => manager.saveCaption(chapter, existing.id, text = text))
          actual  <- events.get
          writes  <- refs.captions.get
        yield
          assertEquals(results, Vector.fill(texts.size)(expected))
          assertEquals(actual, expectedEvents)
          assertEquals(writes, texts.map(text => (chapter = chapter, photo = existing.id, text = text)))
    }

  test("should expose uncertain caption acknowledgement without reading or retrying"):
    Ref.of[IO, Vector[String]](Vector.empty).flatMap: events =>
      val manager = buildManager(Refs(events), caption = error.raiseError[IO, PhotoRepository.SaveCaptionResult])

      for
        result <- manager.saveCaption(chapter, existing.id, text = "Saved?")
        actual <- events.get
      yield
        assertEquals(result, SaveCaptionResult.Uncertain)
        assertEquals(actual, Vector("transaction", s"caption:${existing.id.value}:Saved?"))

  test("should finish the caption transaction handoff before honoring cancellation"):
    TestControl.executeEmbed:
      val signals = (Ref.of[IO, Vector[String]](Vector.empty), Deferred[IO, Unit], Deferred[IO, Unit], Deferred[IO, Unit], Deferred[IO, Unit]).tupled

      signals.flatMap { case (events, entered, release, committed, cancelStarted) =>
        val caption =
          entered.complete(()).void >> release.get >> committed.complete(()).as(PhotoRepository.SaveCaptionResult.Saved)
        val manager = buildManager(Refs(events), caption = caption)

        for
          worker         <- manager.saveCaption(chapter, existing.id, text = "Caption").start
          _              <- entered.get
          cancellation   <- (cancelStarted.complete(()).void >> worker.cancel).start
          _              <- cancelStarted.get >> IO.cede
          _              <- release.complete(())
          _              <- cancellation.join
          maybeCompleted <- committed.tryGet
        yield assertEquals(maybeCompleted, ().some)
      }

  test("should await publication, preserve identity and caption, and hand both thumbnail locations to recovery"):
    Vector(
      (metadata.copy(hash = "changed"), ThumbnailQuality.Standard),
      (metadata, ThumbnailQuality.Low)
    ).traverse_ { case (changed, previousQuality) =>
      Ref.of[IO, Vector[String]](Vector.empty).flatMap: events =>
        val refs           = Refs(events)
        val expectedPhoto  = existing.copy(metadata = changed, thumbnail = stored)
        val expectedIntent =
          PhotoWriteIntent.Publication(PhotoWriteIntentId(new UUID(0L, 9L)), chapter, existing.id, stored.location, thumbnail.location.some)
        val expectedEvents = Vector(
          "transaction",
          "read",
          "generate",
          "transaction",
          "record",
          "store",
          "transaction",
          "resolve"
        )
        val previousMetadata = ThumbnailMetadata.from(thumbnail.dimensions, previousQuality, bytes = thumbnail.bytes)
          .fold(rejection => fail(rejection.diagnostic), identity)
        val previous = existing.copy(thumbnail = thumbnail.copy(metadata = previousMetadata))
        val manager  = buildManager(
          refs,
          readResult = PhotoStorage.ReadResult.Read(content, changed).pure[IO],
          existingPhotos = Vector(previous)
        )

        for
          result     <- manager.refresh(chapter, original.source)
          actual     <- events.get
          photos     <- refs.publications.get
          recorded   <- refs.recorded.get
          finalized  <- refs.finalized.get
          sources    <- refs.sources.get
          originals  <- refs.originals.get
          generated  <- refs.generated.get
          thumbnails <- refs.thumbnails.get
        yield
          assertEquals(result, RefreshResult(unsupportedCount = 2, issues = Vector.empty[Issue]))
          assertEquals(actual, expectedEvents)
          assertEquals(photos, Vector(expectedPhoto))
          assertEquals(recorded, Vector(expectedIntent))
          assertEquals(finalized, Vector(expectedIntent))
          assertEquals(sources, Vector(original.source))
          assertEquals(originals, Vector(original))
          assertEquals(generated, Vector(content))
          assertEquals(thumbnails, Vector((location = stored.location, image = image)))
    }

  test("should generate new identities and skip unchanged hashes at the selected quality"):
    Ref.of[IO, Vector[String]](Vector.empty).flatMap: events =>
      val refs          = Refs(events)
      val expectedPhoto = Photo(PhotoId(new UUID(0L, 9L)), chapter, original, metadata, stored, maybeCaption = None)
      for
        fresh     <- buildManager(refs, existingPhotos = Vector.empty[Photo]).refresh(chapter, original.source)
        _         <- events.set(Vector.empty)
        unchanged <- buildManager(refs).refresh(chapter, original.source)
        actual    <- events.get
        published <- refs.publications.get
      yield
        assertEquals(fresh.issues, Vector.empty[Issue])
        assertEquals(unchanged.issues, Vector.empty[Issue])
        assertEquals(actual, Vector("transaction", "read"))
        assertEquals(published, Vector(expectedPhoto))

  test("should attempt absence retirement only after completed enumeration and hand its evidence to recovery"):
    Vector(
      (PhotoRepository.RemoveResult.Removed, Vector.empty[Issue]),
      (PhotoRepository.RemoveResult.NotFound, Vector.empty[Issue]),
      (PhotoRepository.RemoveResult.Failed, Vector(Issue.Persistence))
    ).traverse_ { case (result, issues) =>
      Ref.of[IO, Vector[String]](Vector.empty).flatMap: events =>
        val refs           = Refs(events)
        val expectedIntent = PhotoWriteIntent.Retirement(PhotoWriteIntentId(new UUID(0L, 9L)), chapter, existing.id, thumbnail.location)
        val manager        = buildManager(refs, discovery = absent.pure[IO], remove = result.pure[IO])

        for
          actual    <- manager.refresh(chapter, original.source)
          events    <- refs.events.get
          removed   <- refs.removals.get
          recorded  <- refs.recorded.get
          finalized <- refs.finalized.get
        yield
          assertEquals(actual.issues, issues)
          assertEquals(events, Vector("transaction", "transaction", "record", "resolve"))
          assertEquals(removed, Vector(existing.id))
          assertEquals(recorded, Vector(expectedIntent))
          assertEquals(finalized, Vector(expectedIntent))
    }

  test("should retain inventory when discovery or inventory reading fails"):
    val failedDiscovery = PhotoStorage.DiscoveryResult.Failed.pure[IO]
    val listedExisting  = PhotoRepository.ListResult.Listed(Vector(existing)).pure[IO]
    Vector(
      (discovery = failedDiscovery, listed = listedExisting, issue = Issue.Discovery),
      (discovery = error.raiseError[IO, PhotoStorage.DiscoveryResult], listed = PhotoRepository.ListResult.Failed.pure[IO], issue = Issue.Unexpected),
      (discovery = complete.pure[IO], listed = PhotoRepository.ListResult.Failed.pure[IO], issue = Issue.Persistence),
      (discovery = complete.pure[IO], listed = error.raiseError[IO, PhotoRepository.ListResult], issue = Issue.Persistence)
    ).traverse_ { row =>
      Ref.of[IO, Vector[String]](Vector.empty).flatMap: events =>
        val refs    = Refs(events)
        val manager = buildManager(refs, discovery = row.discovery, maybeListed = row.listed.some)

        for
          actual    <- manager.refresh(chapter, original.source)
          removed   <- refs.removals.get
          published <- refs.publications.get
        yield
          assertEquals(actual.issues, Vector(row.issue))
          assertEquals(removed, Vector.empty)
          assertEquals(published, Vector.empty)
    }

  test("should retain previous photos and continue after individual read or generation failures"):
    val unavailablePhoto = (
      reading = PhotoStorage.ReadResult.Failed.pure[IO],
      generation = PhotoThumbnailGenerator.GenerationResult.Generated(image).pure[IO],
      issue = Issue.Read(original.filename)
    )
    val unstablePhoto = (
      reading = PhotoStorage.ReadResult.Unstable.pure[IO],
      generation = PhotoThumbnailGenerator.GenerationResult.Generated(image).pure[IO],
      issue = Issue.Unstable(original.filename)
    )
    val undecodablePhoto = (
      reading = PhotoStorage.ReadResult.Undecodable.pure[IO],
      generation = PhotoThumbnailGenerator.GenerationResult.Generated(image).pure[IO],
      issue = Issue.Undecodable(original.filename)
    )
    val changedOriginal = PhotoStorage.ReadResult.Read(content, metadata.copy(hash = "changed")).pure[IO]
    val generationIssue = Issue.Generation(original.filename)
    val failedRead      = error.raiseError[IO, PhotoStorage.ReadResult]
    val generated       = PhotoThumbnailGenerator.GenerationResult.Generated(image).pure[IO]
    Vector[(reading: IO[PhotoStorage.ReadResult], generation: IO[PhotoThumbnailGenerator.GenerationResult], issue: Issue)](
      unavailablePhoto,
      unstablePhoto,
      undecodablePhoto,
      (reading = failedRead, generation = generated, issue = Issue.Unexpected),
      (reading = changedOriginal, generation = PhotoThumbnailGenerator.GenerationResult.Failed.pure[IO], issue = generationIssue),
      (reading = changedOriginal, generation = PhotoThumbnailGenerator.GenerationResult.ExceedsPreset.pure[IO], issue = generationIssue)
    ).traverse_ { row =>
      Ref.of[IO, Vector[String]](Vector.empty).flatMap: events =>
        val expectedOriginals = Vector(original, original.copy(filename = "two.jpg"))
        val discovery         = PhotoStorage.DiscoveryResult.Complete(expectedOriginals, unsupportedCount = 0)
        val refs              = Refs(events)
        val secondIssue       = row.issue match
          case Issue.Read(_)        => Issue.Read("two.jpg")
          case Issue.Unstable(_)    => Issue.Unstable("two.jpg")
          case Issue.Undecodable(_) => Issue.Undecodable("two.jpg")
          case Issue.Generation(_)  => Issue.Generation("two.jpg")
          case _                    => row.issue
        val manager = buildManager(refs, discovery = discovery.pure[IO], readResult = row.reading, generation = row.generation)

        for
          actual       <- manager.refresh(chapter, original.source)
          originals    <- refs.originals.get
          publications <- refs.publications.get
          removals     <- refs.removals.get
        yield
          assertEquals(actual.issues, Vector(row.issue, secondIssue))
          assertEquals(originals, expectedOriginals)
          assertEquals(publications, Vector.empty)
          assertEquals(removals, Vector.empty)
    }

  test("should preserve publication failures alongside explicit finalization issues"):
    val id          = PhotoWriteIntentId(new UUID(0L, 9L))
    val storedImage = ThumbnailStorage.StoreResult.Stored(stored).pure[IO]
    val rejected    = PhotoRepository.WriteResult.Failed.pure[IO]
    val failures    = Vector(
      (storage = ThumbnailStorage.StoreResult.Failed.pure[IO], writing = rejected, primary = Issue.Storage),
      (storage = error.raiseError[IO, ThumbnailStorage.StoreResult], writing = rejected, primary = Issue.Storage),
      (storage = storedImage, writing = rejected, primary = Issue.Persistence),
      (storage = storedImage, writing = error.raiseError[IO, PhotoRepository.WriteResult], primary = Issue.Persistence)
    )
    val outcomes = Vector(
      Vector.empty[PhotoWriteRecovery.Issue],
      Vector(PhotoWriteRecovery.Issue.References(id)),
      Vector(PhotoWriteRecovery.Issue.Cleanup(id, stored.location)),
      Vector(PhotoWriteRecovery.Issue.Completion(id))
    )

    failures.traverse_ { failure =>
      outcomes.traverse_ { issues =>
        Ref.of[IO, Vector[String]](Vector.empty).flatMap: events =>
          val outcome = if issues.isEmpty then PhotoWriteRecovery.RecoveryResult.Recovered else PhotoWriteRecovery.RecoveryResult.Failed(issues)
          val manager =
            buildManager(
              Refs(events),
              existingPhotos = Vector.empty[Photo],
              storage = failure.storage,
              save = failure.writing,
              finalization = outcome.pure[IO]
            )

          for
            result <- manager.refresh(chapter, original.source)
            calls  <- events.get
          yield
            assertEquals(result.issues, failure.primary +: issues.map(Issue.Finalization(_)))
            assertEquals(calls.lastOption, "resolve".some)
      }
    }

  test("should finish publication and absent-photo retirement handoffs before honoring cancellation"):
    Vector((false, false), (false, true), (true, false), (true, true)).traverse_ { case (retiring, committed) =>
      (Ref.of[IO, Vector[String]](Vector.empty), Deferred[IO, Unit], Deferred[IO, Unit]).tupled.flatMap:
        case (events, saving, release) =>
          val saveResult     = if committed then PhotoRepository.WriteResult.Applied else PhotoRepository.WriteResult.Failed
          val handoff        = saving.complete(()).void >> release.get
          val saveResponse   = handoff.as(saveResult)
          val removeResponse =
            if committed then PhotoRepository.RemoveResult.Removed.pure[IO] else handoff.as(PhotoRepository.RemoveResult.Failed)
          val finalization =
            (if retiring && committed then handoff else IO.unit).as(PhotoWriteRecovery.RecoveryResult.Recovered)
          val reading   = PhotoStorage.ReadResult.Read(content, metadata.copy(hash = "changed")).pure[IO]
          val discovery = if retiring then absent else complete
          val manager   =
            buildManager(
              Refs(events),
              discovery = discovery.pure[IO],
              save = saveResponse,
              remove = removeResponse,
              finalization = finalization,
              readResult = reading
            )
          val program =
            for
              refresh      <- manager.refresh(chapter, original.source).flatTap(_ => IO.cede).start
              _            <- saving.get
              cancellation <- refresh.cancel.start
              _            <- cancellation.join
              result       <- refresh.join
              recorded     <- events.get
            yield
              assert(result.isCanceled)
              assertEquals(recorded.count(_ === "resolve"), 1)
              assertEquals(recorded.lastOption, "resolve".some)

          for
            control      <- TestControl.execute(program)
            _            <- control.tick
            maybeWaiting <- control.results
            _            <- release.complete(())
            _            <- control.tick
            maybeResult  <- control.results
          yield
            assertEquals(maybeWaiting, None)
            assertEquals(maybeResult, Outcome.succeeded[Id, Throwable, Unit](()).some)
    }

  test("should preserve absent photos when a retirement identity cannot be allocated"):
    Ref.of[IO, Vector[String]](Vector.empty).flatMap: events =>
      val manager = buildManager(Refs(events), discovery = absent.pure[IO], nextId = error.raiseError[IO, UUID])

      for
        result <- manager.refresh(chapter, original.source)
        actual <- events.get
      yield
        assertEquals(result.issues, Vector(Issue.Persistence))
        assertEquals(actual, Vector("transaction"))

  test("should reject publication before storing media when its durable evidence cannot be recorded"):
    Vector(PhotoRepository.RecordWriteResult.Failed.pure[IO], error.raiseError[IO, PhotoRepository.RecordWriteResult]).traverse_ { recording =>
      Ref.of[IO, Vector[String]](Vector.empty).flatMap: events =>
        val noEvidence = buildManager(Refs(events), existingPhotos = Vector.empty[Photo], recording = recording)

        for
          rejected <- noEvidence.refresh(chapter, original.source)
          before   <- events.get
        yield
          assertEquals(rejected.issues, Vector(Issue.Persistence))
          assert(!before.contains("store"))
    }

  final private case class Refs(events: Ref[IO, Vector[String]]):
    val sources: Ref[IO, Vector[PhotoSource]]                                               = Ref.unsafe(Vector.empty)
    val originals: Ref[IO, Vector[OriginalPhotoLocation]]                                   = Ref.unsafe(Vector.empty)
    val generated: Ref[IO, Vector[PhotoContent]]                                            = Ref.unsafe(Vector.empty)
    val thumbnails: Ref[IO, Vector[(location: ThumbnailLocation, image: EncodedThumbnail)]] = Ref.unsafe(Vector.empty)
    val inventoryReads: Ref[IO, Vector[ChapterId]]                                          = Ref.unsafe(Vector.empty)
    val publications: Ref[IO, Vector[Photo]]                                                = Ref.unsafe(Vector.empty)
    val removals: Ref[IO, Vector[PhotoId]]                                                  = Ref.unsafe(Vector.empty)
    val recorded: Ref[IO, Vector[PhotoWriteIntent]]                                         = Ref.unsafe(Vector.empty)
    val finalized: Ref[IO, Vector[PhotoWriteIntent]]                                        = Ref.unsafe(Vector.empty)
    val captions: Ref[IO, Vector[(chapter: ChapterId, photo: PhotoId, text: String)]]       = Ref.unsafe(Vector.empty)

  private def buildManager(
      refs: Refs,
      discovery: IO[PhotoStorage.DiscoveryResult] = complete.pure[IO],
      readResult: IO[PhotoStorage.ReadResult] = storedOriginal.pure[IO],
      generation: IO[PhotoThumbnailGenerator.GenerationResult] = PhotoThumbnailGenerator.GenerationResult.Generated(image).pure[IO],
      storage: IO[ThumbnailStorage.StoreResult] = ThumbnailStorage.StoreResult.Stored(stored).pure[IO],
      existingPhotos: Vector[Photo] = Vector(existing),
      maybeListed: Option[IO[PhotoRepository.ListResult]] = None,
      quality: ThumbnailQuality = ThumbnailQuality.Standard,
      save: IO[PhotoRepository.WriteResult] = PhotoRepository.WriteResult.Applied.pure[IO],
      remove: IO[PhotoRepository.RemoveResult] = PhotoRepository.RemoveResult.Removed.pure[IO],
      recording: IO[PhotoRepository.RecordWriteResult] = PhotoRepository.RecordWriteResult.Recorded.pure[IO],
      finalization: IO[PhotoWriteRecovery.RecoveryResult] = PhotoWriteRecovery.RecoveryResult.Recovered.pure[IO],
      resolving: IO[Unit] = IO.unit,
      nextId: IO[UUID] = new UUID(0L, 9L).pure[IO],
      maybeFound: Option[IO[PhotoRepository.FindResult]] = None,
      caption: IO[PhotoRepository.SaveCaptionResult] =
        new AssertionError("Unexpected caption mutation").raiseError[IO, PhotoRepository.SaveCaptionResult]
  ) =
    val events = refs.events
    given IdGenerator[IO] with
      override def generateId: IO[UUID] = nextId
    given Transaction[Db, IO] with
      override def run[A](program: Db[A]): IO[A]     = events.update(_ :+ "transaction") >> program.run(())
      override def resolve[A](program: Db[A]): IO[A] = resolving >> program.run(())
    val photoStorage = new PhotoStorage[IO]:
      override def discoverOriginals(source: PhotoSource): IO[PhotoStorage.DiscoveryResult] = refs.sources.update(_ :+ source) >>
        discovery
      override def readOriginal(location: OriginalPhotoLocation): IO[PhotoStorage.ReadResult] =
        refs.originals.update(_ :+ location) >> events.update(_ :+ "read") >> readResult
    val thumbnailStorage = new ThumbnailStorage[IO]:
      override def readThumbnail(location: ThumbnailLocation, version: String :| Not[Blank]): IO[ThumbnailStorage.ReadResult] =
        new AssertionError("Unexpected thumbnail read").raiseError[IO, ThumbnailStorage.ReadResult]
      override def storeThumbnail(location: ThumbnailLocation, value: EncodedThumbnail): IO[ThumbnailStorage.StoreResult] =
        refs.thumbnails.update(_.appended((location = location, image = value))) >> events.update(_ :+ "store") >> storage
      override def removeThumbnail(location: ThumbnailLocation): IO[ThumbnailStorage.RemoveResult] =
        new AssertionError("Unexpected cleanup outside recovery").raiseError[IO, ThumbnailStorage.RemoveResult]
    val writePhoto  = save
    val removePhoto = remove
    val repository  = new PhotoRepository[Db]:
      override def find(photo: PhotoId): Db[PhotoRepository.FindResult] =
        val found = maybeFound.getOrElse(PhotoRepository.FindResult.Found(existing).pure[IO])
        Kleisli.liftF[IO, Unit, PhotoRepository.FindResult](events.update(_ :+ s"find:${photo.value}") >> found)
      override def saveCaption(chapter: ChapterId, id: PhotoId, text: String): Db[PhotoRepository.SaveCaptionResult] =
        val write = refs.captions.update(_.appended((chapter = chapter, photo = id, text = text))) >>
          events.update(_ :+ s"caption:${id.value}:$text") >> caption
        Kleisli.liftF[IO, Unit, PhotoRepository.SaveCaptionResult](write)
      override def listChapter(id: ChapterId): Db[PhotoRepository.ListResult] =
        val listed = maybeListed.getOrElse(PhotoRepository.ListResult.Listed(existingPhotos).pure[IO])
        Kleisli.liftF[IO, Unit, PhotoRepository.ListResult](refs.inventoryReads.update(_ :+ id) >> listed)
      override def save(photo: Photo): Db[PhotoRepository.WriteResult] =
        Kleisli.liftF[IO, Unit, PhotoRepository.WriteResult](refs.publications.update(_ :+ photo) >> writePhoto)
      override def remove(photo: PhotoId): Db[PhotoRepository.RemoveResult] =
        Kleisli.liftF[IO, Unit, PhotoRepository.RemoveResult](refs.removals.update(_ :+ photo) >> removePhoto)
      override def recordWrite(intent: PhotoWriteIntent): Db[PhotoRepository.RecordWriteResult] =
        Kleisli.liftF[IO, Unit, PhotoRepository.RecordWriteResult](refs.recorded.update(_ :+ intent) >> events.update(_ :+ "record") >> recording)
      override def completeWrite(id: PhotoWriteIntentId): Db[PhotoRepository.CompleteWriteResult] =
        Kleisli.liftF[
          IO,
          Unit,
          PhotoRepository.CompleteWriteResult
        ](new AssertionError("Unexpected completion outside recovery").raiseError[IO, PhotoRepository.CompleteWriteResult])
      override def listUnfinishedWrites: Db[PhotoRepository.ListUnfinishedWritesResult] =
        Kleisli.liftF[IO, Unit, PhotoRepository.ListUnfinishedWritesResult](PhotoRepository.ListUnfinishedWritesResult.Failed.pure[IO])
    val selectedQuality = quality
    val generator       = new PhotoThumbnailGenerator[IO]:
      override def quality: ThumbnailQuality                                                   = selectedQuality
      override def generate(value: PhotoContent): IO[PhotoThumbnailGenerator.GenerationResult] =
        refs.generated.update(_ :+ value) >> events.update(_ :+ "generate") >> generation
    val recovery = new PhotoWriteRecovery[IO]:
      override def recover: IO[PhotoWriteRecovery.RecoveryResult] =
        new AssertionError("Unexpected startup recovery").raiseError[IO, PhotoWriteRecovery.RecoveryResult]
      override def resolve(intent: PhotoWriteIntent): IO[PhotoWriteRecovery.RecoveryResult] =
        refs.finalized.update(_ :+ intent) >> events.update(_ :+ "resolve") >> finalization
    PhotoManager.make(photoStorage, thumbnailStorage, repository, generator, recovery)
