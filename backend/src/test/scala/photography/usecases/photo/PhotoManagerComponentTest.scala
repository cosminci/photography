package photography.usecases.photo

import cats.effect.*
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import cats.{Eq, Id}
import io.github.iltotore.iron.constraint.all.{Blank, Not}
import io.github.iltotore.iron.constraint.collection.MinLength
import io.github.iltotore.iron.{:|, autoRefine, refineEither}
import munit.CatsEffectSuite
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.capabilities.{IdGenerator, Transaction}
import photography.domain.album.*
import photography.ports.photo.*
import photography.usecases.photo.PhotoManager.*

import java.util.UUID

final class PhotoManagerComponentTest extends CatsEffectSuite:
  private given Logger[IO]       = Slf4jLogger.getLogger[IO]
  private given Eq[PhotoContent] = Eq.fromUniversalEquals
  private val chapter            = ChapterId(new UUID(0L, 1L))
  private val original           = OriginalPhotoLocation(source = "/photos/trip", filename = "one.jpg")
  private val metadata           = PhotoMetadata(hash = "original", maybeCapturedLocal = None, PhotoDimensions(width = 120, height = 80))
  private val content            = PhotoContent(Vector(1.toByte).refineEither[MinLength[1]].fold[PhotoBytes](message => fail(message), identity))
  private val encoded            = Vector(1.toByte).refineEither[ThumbnailBytesConstraint].fold[ThumbnailBytes](message => fail(message), identity)
  private val image              = EncodedThumbnail.from(encoded, ThumbnailDimensions(width = 60, height = 40), ThumbnailQuality.Standard)
    .fold(message => fail(message), identity)
  private val thumbnail      = Thumbnail(ThumbnailLocation(new UUID(0L, 3L)), version = "version", image.metadata)
  private val stored         = thumbnail.copy(location = ThumbnailLocation(new UUID(0L, 9L)))
  private val existing       = Photo(PhotoId(new UUID(0L, 4L)), chapter, OriginalPhoto(original, metadata), thumbnail, maybeCaption = "Retained".some)
  private val complete       = PhotoStorage.DiscoveryResult.Complete(Vector(original), unsupportedCount = 2)
  private val absent         = PhotoStorage.DiscoveryResult.Complete(Vector.empty[OriginalPhotoLocation], unsupportedCount = 0)
  private val storedOriginal = PhotoStorage.ReadResult.Read(content, metadata)
  private val error          = new RuntimeException("boundary failed")

  test("should read the complete individual photo and distinguish missing, rejected and unavailable repository reads"):
    val cases = Vector(
      PhotoRepository.FindResult.Found(existing) -> ReadResult.Found(existing),
      PhotoRepository.FindResult.NotFound        -> ReadResult.NotFound,
      PhotoRepository.FindResult.Failed(error)   -> ReadResult.Failed
    )

    cases.traverse_ { case (response, expected) =>
      val manager = buildManager(Refs(), inventory = PhotoReplies(read = response))

      manager.read(existing.id).map(result => assertEquals(result, expected))
    }

  test("should save exact and cleared captions through the photo owner and expose uncertain acknowledgements"):
    val cases = Vector(
      (text = "日本\nVacanță", reply = PhotoRepository.SaveCaptionResult.Saved.pure[IO], expected = SaveCaptionResult.Saved),
      (text = "", reply = PhotoRepository.SaveCaptionResult.PhotoNotFound.pure[IO], expected = SaveCaptionResult.PhotoNotFound),
      (text = " ", reply = PhotoRepository.SaveCaptionResult.Failed(error).pure[IO], expected = SaveCaptionResult.Failed),
      (text = "Saved?", reply = PhotoRepository.SaveCaptionResult.Uncertain.pure[IO], expected = SaveCaptionResult.Uncertain),
      (text = "Lost?", reply = error.raiseError[IO, PhotoRepository.SaveCaptionResult], expected = SaveCaptionResult.Uncertain)
    )

    cases.traverse_ { case (text, reply, expected) =>
      val refs    = Refs()
      val manager = buildManager(refs, inventory = PhotoReplies(caption = reply))

      for
        result <- manager.saveCaption(chapter, existing.id, text = text)
        writes <- refs.captions.get
      yield
        assertEquals(result, expected)
        assertEquals(writes, Vector((chapter = chapter, photo = existing.id, text = text)))
    }

  test("should finish the caption transaction handoff before honoring cancellation"):
    def saveUntilCanceled(
        entered: Deferred[IO, Unit],
        release: Deferred[IO, Unit],
        committed: Deferred[IO, Unit],
        cancelStarted: Deferred[IO, Unit]
    ) =
      val caption = entered.complete(()).void >> release.get >> committed.complete(()).as(PhotoRepository.SaveCaptionResult.Saved)
      val manager = buildManager(Refs(), inventory = PhotoReplies(caption = caption))

      for
        worker       <- manager.saveCaption(chapter, existing.id, text = "Caption").start
        _            <- entered.get
        cancellation <- (cancelStarted.complete(()).void >> worker.cancel).start
        _            <- cancelStarted.get >> IO.cede
        _            <- release.complete(())
        _            <- cancellation.join
        maybeCommit  <- committed.tryGet
      yield maybeCommit

    TestControl.executeEmbed:
      for
        entered       <- Deferred[IO, Unit]
        release       <- Deferred[IO, Unit]
        committed     <- Deferred[IO, Unit]
        cancelStarted <- Deferred[IO, Unit]
        maybeCommit   <- saveUntilCanceled(entered, release, committed, cancelStarted)
      yield assertEquals(maybeCommit, ().some)

  test("should await publication, preserve identity and caption, and hand both thumbnail locations to recovery"):
    Vector(
      (metadata.copy(hash = "changed"), ThumbnailQuality.Standard),
      (metadata, ThumbnailQuality.Low)
    ).traverse_ { case (changed, previousQuality) =>
      val refs           = Refs()
      val expectedPhoto  = existing.copy(original = OriginalPhoto(original, changed), thumbnail = stored)
      val expectedIntent =
        PhotoWriteIntent.Publication(PhotoWriteIntentId(new UUID(0L, 9L)), chapter, existing.id, stored.location, thumbnail.location.some)
      val previousMetadata = ThumbnailMetadata.from(thumbnail.dimensions, previousQuality, bytes = thumbnail.bytes)
        .fold(message => fail(message), identity)
      val previous = existing.copy(thumbnail = thumbnail.copy(metadata = previousMetadata))
      val manager  = buildManager(
        refs,
        sources = OriginalReplies(reads = Map(original -> PhotoStorage.ReadResult.Read(content, changed).pure[IO])),
        inventory = PhotoReplies(listed = PhotoRepository.ListResult.Listed(Vector(previous)))
      )

      for
        result          <- manager.refresh(chapter, original.source)
        journalEntries  <- refs.journalEntries.get
        publications    <- refs.publications.get
        reconciliations <- refs.reconciliations.get
        thumbnails      <- refs.thumbnails.get
      yield
        assertEquals(result, RefreshResult(unsupportedCount = 2, issues = Vector.empty[Issue]))
        assertEquals(journalEntries, Vector(expectedIntent))
        assertEquals(publications, Vector(expectedPhoto))
        assertEquals(reconciliations, Vector(expectedIntent))
        assertEquals(thumbnails, Vector((location = stored.location, image = image)))
    }

  test("should generate new identities and skip unchanged hashes at the selected quality"):
    val fresh        = Photo(PhotoId(new UUID(0L, 9L)), chapter, OriginalPhoto(original, metadata), stored, maybeCaption = None)
    val generated    = Vector((location = stored.location, image = image))
    val noThumbnails = Vector.empty[(location: ThumbnailLocation, image: EncodedThumbnail)]
    val cases        = Vector(
      (listed = PhotoRepository.ListResult.Listed(Vector.empty[Photo]), published = Vector(fresh), thumbnails = generated),
      (listed = PhotoRepository.ListResult.Listed(Vector(existing)), published = Vector.empty[Photo], thumbnails = noThumbnails)
    )

    cases.traverse_ { case (listed, expectedPublications, expectedThumbnails) =>
      val refs    = Refs()
      val manager = buildManager(refs, inventory = PhotoReplies(listed = listed))

      for
        result       <- manager.refresh(chapter, original.source)
        publications <- refs.publications.get
        thumbnails   <- refs.thumbnails.get
      yield
        assertEquals(result.issues, Vector.empty[Issue])
        assertEquals(publications, expectedPublications)
        assertEquals(thumbnails, expectedThumbnails)
    }

  test("should attempt absence retirement only after completed enumeration and hand its evidence to recovery"):
    val intent  = PhotoWriteIntent.Retirement(PhotoWriteIntentId(new UUID(0L, 9L)), chapter, existing.id, thumbnail.location)
    val applied = PhotoRepository.WriteResult.Applied.pure[IO]
    val failed  = PhotoRepository.WriteResult.Failed.pure[IO]
    val cases   = Vector(applied -> Vector.empty[Issue], failed -> Vector(Issue.Persistence))

    cases.traverse_ { case (retirement, issues) =>
      val refs    = Refs()
      val manager = buildManager(
        refs,
        sources = OriginalReplies(discovery = absent.pure[IO]),
        inventory = PhotoReplies(writes = WriteReplies(retirement = retirement))
      )

      for
        result          <- manager.refresh(chapter, original.source)
        retirements     <- refs.retirements.get
        reconciliations <- refs.reconciliations.get
      yield
        assertEquals(result.issues, issues)
        assertEquals(retirements, Vector(intent))
        assertEquals(reconciliations, Vector(intent))
    }

  test("should retain inventory when discovery or inventory reading fails"):
    Vector(
      (PhotoStorage.DiscoveryResult.Failed(error).pure[IO], PhotoRepository.ListResult.Listed(Vector(existing)), Issue.Discovery),
      (error.raiseError[IO, PhotoStorage.DiscoveryResult], PhotoRepository.ListResult.Failed, Issue.Unexpected),
      (complete.pure[IO], PhotoRepository.ListResult.Failed, Issue.Persistence)
    ).traverse_ { case (discovery, listed, issue) =>
      val refs    = Refs()
      val manager = buildManager(refs, OriginalReplies(discovery = discovery), inventory = PhotoReplies(listed = listed))

      for
        result       <- manager.refresh(chapter, original.source)
        retirements  <- refs.retirements.get
        publications <- refs.publications.get
      yield
        assertEquals(result.issues, Vector(issue))
        assertEquals(retirements, Vector.empty)
        assertEquals(publications, Vector.empty)
    }

  test("should retain previous photos and continue after individual read or generation failures"):
    val generated = PhotoThumbnailGenerator.GenerationResult.Generated(image)
    val changed   = PhotoStorage.ReadResult.Read(content, metadata.copy(hash = "changed")).pure[IO]
    val cases     = Vector(
      (reading = PhotoStorage.ReadResult.Failed(error).pure[IO], generation = generated, issue = Issue.Read(original.filename)),
      (reading = PhotoStorage.ReadResult.Unstable.pure[IO], generation = generated, issue = Issue.Unstable(original.filename)),
      (reading = PhotoStorage.ReadResult.Undecodable.pure[IO], generation = generated, issue = Issue.Undecodable(original.filename)),
      (reading = error.raiseError[IO, PhotoStorage.ReadResult], generation = generated, issue = Issue.Unexpected),
      (reading = changed, generation = PhotoThumbnailGenerator.GenerationResult.Failed(error), issue = Issue.Generation(original.filename))
    )

    cases.traverse_ { case (reading, generation, issue) =>
      val refs      = Refs()
      val second    = original.copy(filename = "two.jpg")
      val discovery = PhotoStorage.DiscoveryResult.Complete(Vector(original, second), unsupportedCount = 0)
      val reads     = Map(original -> reading, second -> PhotoStorage.ReadResult.Undecodable.pure[IO])
      val manager   = buildManager(refs, OriginalReplies(discovery.pure[IO], reads), ThumbnailReplies(generation = generation))

      for
        actual       <- manager.refresh(chapter, original.source)
        publications <- refs.publications.get
        retirements  <- refs.retirements.get
      yield
        assertEquals(actual.issues, Vector(issue, Issue.Undecodable(second.filename)))
        assertEquals(publications, Vector.empty)
        assertEquals(retirements, Vector.empty)
    }

  test("should preserve publication failures alongside explicit finalization issues"):
    val id          = PhotoWriteIntentId(new UUID(0L, 9L))
    val storedImage = ThumbnailStorage.StoreResult.Stored(stored).pure[IO]
    val storeFailed = ThumbnailStorage.StoreResult.Failed(error).pure[IO]
    val storeRaised = error.raiseError[IO, ThumbnailStorage.StoreResult]
    val rejected    = PhotoRepository.WriteResult.Failed.pure[IO]
    val writeRaised = error.raiseError[IO, PhotoRepository.WriteResult]
    val cleanup     = Vector(PhotoWriteReconciler.Issue.Cleanup(id, stored.location))
    val failures    = Vector(
      (storage = storeFailed, writing = rejected, primary = Issue.Storage, issues = Vector.empty[PhotoWriteReconciler.Issue]),
      (storage = storeRaised, writing = rejected, primary = Issue.Storage, issues = Vector(PhotoWriteReconciler.Issue.References(id))),
      (storage = storedImage, writing = rejected, primary = Issue.Persistence, issues = cleanup),
      (storage = storedImage, writing = writeRaised, primary = Issue.Persistence, issues = Vector(PhotoWriteReconciler.Issue.Completion(id)))
    )

    failures.traverse_ { case (storage, writing, primary, issues) =>
      val refs    = Refs()
      val outcome = if issues.isEmpty then PhotoWriteReconciler.ReconcileResult.Reconciled else PhotoWriteReconciler.ReconcileResult.Failed(issues)
      val manager = buildManager(
        refs,
        thumbnailing = ThumbnailReplies(storage = storage),
        inventory = PhotoReplies(listed = PhotoRepository.ListResult.Listed(Vector.empty[Photo]), writes = WriteReplies(publication = writing)),
        finalization = outcome.pure[IO]
      )

      for
        result          <- manager.refresh(chapter, original.source)
        reconciliations <- refs.reconciliations.get
      yield
        assertEquals(result.issues, primary +: issues.map(Issue.Finalization(_)))
        val intent = PhotoWriteIntent.Publication(id, chapter, PhotoId(id.value), stored.location, maybePrevious = None)
        assertEquals(reconciliations, Vector(intent))
    }

  test("should finish publication and absent-photo retirement handoffs before honoring cancellation"):
    val scenarios = Vector(
      (retiring = false, committed = false),
      (retiring = false, committed = true),
      (retiring = true, committed = false),
      (retiring = true, committed = true)
    )

    scenarios.traverse_ { (retiring, committed) =>
      val refs                     = Refs()
      val writeResult              = if committed then PhotoRepository.WriteResult.Applied else PhotoRepository.WriteResult.Failed
      val reading                  = PhotoStorage.ReadResult.Read(content, metadata.copy(hash = "changed")).pure[IO]
      val discovery                = if retiring then absent else complete
      val id                       = PhotoWriteIntentId(new UUID(0L, 9L))
      val intent: PhotoWriteIntent =
        if retiring then PhotoWriteIntent.Retirement(id, chapter, existing.id, thumbnail.location)
        else PhotoWriteIntent.Publication(id, chapter, existing.id, stored.location, thumbnail.location.some)
      val reconciledWhileBlocked = if retiring && committed then Vector(intent) else Vector.empty[PhotoWriteIntent]
      def refreshUntilCanceled(saving: Deferred[IO, Unit], release: Deferred[IO, Unit]) =
        val handoff      = saving.complete(()).void >> release.get
        val remove       = if committed then writeResult.pure[IO] else handoff.as(writeResult)
        val finalization = (if retiring && committed then handoff else IO.unit).as(PhotoWriteReconciler.ReconcileResult.Reconciled)
        val manager      =
          buildManager(
            refs,
            sources = OriginalReplies(discovery = discovery.pure[IO], reads = Map(original -> reading)),
            inventory = PhotoReplies(writes = WriteReplies(publication = handoff.as(writeResult), retirement = remove)),
            finalization = finalization
          )

        for
          refresh         <- manager.refresh(chapter, original.source).flatTap(_ => IO.cede).start
          _               <- saving.get
          cancellation    <- refresh.cancel.start
          _               <- cancellation.join
          result          <- refresh.join
          reconciliations <- refs.reconciliations.get
        yield
          assert(result.isCanceled)
          assertEquals(reconciliations, Vector(intent))

      for
        saving                 <- Deferred[IO, Unit]
        release                <- Deferred[IO, Unit]
        control                <- TestControl.execute(refreshUntilCanceled(saving, release))
        _                      <- control.tick
        maybeWaitingOutcome    <- control.results
        waitingReconciliations <- refs.reconciliations.get
        _                      <- release.complete(())
        _                      <- control.tick
        maybeProcessingOutcome <- control.results
      yield
        assertEquals(maybeWaitingOutcome, None)
        assertEquals(waitingReconciliations, reconciledWhileBlocked)
        assertEquals(maybeProcessingOutcome, Outcome.succeeded[Id, Throwable, Unit](()).some)
    }

  test("should preserve absent photos when a retirement identity cannot be allocated"):
    val refs    = Refs()
    val manager = buildManager(refs, sources = OriginalReplies(discovery = absent.pure[IO]))(using idsFrom(error.raiseError[IO, UUID]))

    for
      result          <- manager.refresh(chapter, original.source)
      retirements     <- refs.retirements.get
      reconciliations <- refs.reconciliations.get
    yield
      assertEquals(result.issues, Vector(Issue.Persistence))
      assertEquals(retirements, Vector.empty)
      assertEquals(reconciliations, Vector.empty)

  test("should reject publication before storing media when its durable evidence cannot be recorded"):
    Vector(PhotoRepository.RecordWriteResult.Failed.pure[IO], error.raiseError[IO, PhotoRepository.RecordWriteResult]).traverse_ { recording =>
      val refs           = Refs()
      val emptyInventory = PhotoRepository.ListResult.Listed(Vector.empty[Photo])
      val manager        = buildManager(refs, inventory = PhotoReplies(listed = emptyInventory, writes = WriteReplies(recording = recording)))

      for
        result     <- manager.refresh(chapter, original.source)
        thumbnails <- refs.thumbnails.get
      yield
        assertEquals(result.issues, Vector(Issue.Persistence))
        assertEquals(thumbnails, Vector.empty)
    }

  final private case class Refs():
    val thumbnails: Ref[IO, Vector[(location: ThumbnailLocation, image: EncodedThumbnail)]] = Ref.unsafe(Vector.empty)
    val publications: Ref[IO, Vector[Photo]]                                                = Ref.unsafe(Vector.empty)
    val retirements: Ref[IO, Vector[PhotoWriteIntent]]                                      = Ref.unsafe(Vector.empty)
    val journalEntries: Ref[IO, Vector[PhotoWriteIntent]]                                   = Ref.unsafe(Vector.empty)
    val reconciliations: Ref[IO, Vector[PhotoWriteIntent]]                                  = Ref.unsafe(Vector.empty)
    val captions: Ref[IO, Vector[(chapter: ChapterId, photo: PhotoId, text: String)]]       = Ref.unsafe(Vector.empty)

  private def rejectOriginal(location: OriginalPhotoLocation) =
    new AssertionError(s"Unexpected original lookup for $location").raiseError[IO, PhotoStorage.ReadResult]

  private def buildManager(
      refs: Refs,
      sources: OriginalReplies = OriginalReplies(),
      thumbnailing: ThumbnailReplies = ThumbnailReplies(),
      inventory: PhotoReplies = PhotoReplies(),
      finalization: IO[PhotoWriteReconciler.ReconcileResult] = PhotoWriteReconciler.ReconcileResult.Reconciled.pure[IO]
  )(using IdGenerator[IO]) =
    given Transaction[IO, IO] with
      override def run[A](program: IO[A]): IO[A]     = program
      override def resolve[A](program: IO[A]): IO[A] = program
    val originals = new PhotoStorage[IO]:
      override def discoverOriginals(source: PhotoSource): IO[PhotoStorage.DiscoveryResult] =
        if (source: String) === (original.source: String) then sources.discovery
        else new AssertionError(s"Unexpected discovery source: $source").raiseError[IO, PhotoStorage.DiscoveryResult]
      override def readOriginal(location: OriginalPhotoLocation): IO[PhotoStorage.ReadResult] =
        sources.reads.getOrElse(location, rejectOriginal(location))
    val thumbnails = new ThumbnailStorage[IO]:
      override def read(location: ThumbnailLocation, version: String :| Not[Blank]): IO[ThumbnailStorage.ReadResult] =
        new AssertionError("Unexpected thumbnail read").raiseError[IO, ThumbnailStorage.ReadResult]
      override def store(location: ThumbnailLocation, value: EncodedThumbnail): IO[ThumbnailStorage.StoreResult] =
        refs.thumbnails.update(_.appended((location = location, image = value))) >> thumbnailing.storage
      override def remove(location: ThumbnailLocation): IO[ThumbnailStorage.RemoveResult] =
        new AssertionError("Unexpected cleanup outside recovery").raiseError[IO, ThumbnailStorage.RemoveResult]
    val photos = new PhotoRepository[IO]:
      override def find(photo: PhotoId): IO[PhotoRepository.FindResult] =
        if photo.value === existing.id.value then inventory.read.pure[IO]
        else new AssertionError(s"Unexpected photo lookup for ${photo.value}").raiseError[IO, PhotoRepository.FindResult]
      override def saveCaption(chapter: ChapterId, id: PhotoId, text: String): IO[PhotoRepository.SaveCaptionResult] =
        refs.captions.update(_.appended((chapter = chapter, photo = id, text = text))) >> inventory.caption
      override def listChapter(id: ChapterId): IO[PhotoRepository.ListResult] =
        if id.value === chapter.value then inventory.listed.pure[IO]
        else new AssertionError(s"Unexpected inventory lookup for ${id.value}").raiseError[IO, PhotoRepository.ListResult]
      override def save(photo: Photo): IO[PhotoRepository.WriteResult] =
        refs.publications.update(_ :+ photo) >> inventory.writes.publication
      override def retire(intent: PhotoWriteIntent.Retirement): IO[PhotoRepository.WriteResult] =
        refs.retirements.update(_ :+ intent) >> inventory.writes.retirement
      override def recordWrite(intent: PhotoWriteIntent.Publication): IO[PhotoRepository.RecordWriteResult] =
        refs.journalEntries.update(_ :+ intent) >> inventory.writes.recording
      override def completeWrite(id: PhotoWriteIntentId): IO[PhotoRepository.CompleteWriteResult] =
        new AssertionError("Unexpected completion outside recovery").raiseError[IO, PhotoRepository.CompleteWriteResult]
      override def listUnfinishedWrites: IO[PhotoRepository.ListUnfinishedWritesResult] =
        new AssertionError("Unexpected listing outside recovery").raiseError[IO, PhotoRepository.ListUnfinishedWritesResult]
    val generator = new PhotoThumbnailGenerator[IO]:
      override def quality: ThumbnailQuality                                                   = ThumbnailQuality.Standard
      override def generate(value: PhotoContent): IO[PhotoThumbnailGenerator.GenerationResult] =
        if value === content then thumbnailing.generation.pure[IO]
        else new AssertionError("Generated from content that was not read").raiseError[IO, PhotoThumbnailGenerator.GenerationResult]
    val reconciler = new PhotoWriteReconciler[IO]:
      override def reconcileUnfinished: IO[PhotoWriteReconciler.ReconcileResult] =
        new AssertionError("Unexpected startup recovery").raiseError[IO, PhotoWriteReconciler.ReconcileResult]
      override def reconcile(intent: PhotoWriteIntent): IO[PhotoWriteReconciler.ReconcileResult] =
        refs.reconciliations.update(_ :+ intent) >> finalization
    PhotoManager.make[IO, IO](originals, thumbnails, photos, generator, reconciler)

  final private case class OriginalReplies(
      discovery: IO[PhotoStorage.DiscoveryResult] = complete.pure[IO],
      reads: Map[OriginalPhotoLocation, IO[PhotoStorage.ReadResult]] = Map(original -> storedOriginal.pure[IO])
  )
  final private case class ThumbnailReplies(
      generation: PhotoThumbnailGenerator.GenerationResult = PhotoThumbnailGenerator.GenerationResult.Generated(image),
      storage: IO[ThumbnailStorage.StoreResult] = ThumbnailStorage.StoreResult.Stored(stored).pure[IO]
  )
  final private case class PhotoReplies(
      listed: PhotoRepository.ListResult = PhotoRepository.ListResult.Listed(Vector(existing)),
      read: PhotoRepository.FindResult = PhotoRepository.FindResult.Found(existing),
      caption: IO[PhotoRepository.SaveCaptionResult] =
        new AssertionError("Unexpected caption mutation").raiseError[IO, PhotoRepository.SaveCaptionResult],
      writes: WriteReplies = WriteReplies()
  )
  final private case class WriteReplies(
      publication: IO[PhotoRepository.WriteResult] = PhotoRepository.WriteResult.Applied.pure[IO],
      retirement: IO[PhotoRepository.WriteResult] = PhotoRepository.WriteResult.Applied.pure[IO],
      recording: IO[PhotoRepository.RecordWriteResult] = PhotoRepository.RecordWriteResult.Recorded.pure[IO]
  )

  private given IdGenerator[IO] = idsFrom(new UUID(0L, 9L).pure[IO])

  private def idsFrom(next: IO[UUID]): IdGenerator[IO] = new IdGenerator[IO]:
    override def generateId: IO[UUID] = next
