package photography.usecases.photo

import photography.ports.photo.PhotoThumbnailGenerator

import cats.Id
import cats.effect.{Deferred, IO, Outcome, Ref}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import cats.Eq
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
  private given Eq[OriginalPhotoLocation] = Eq.fromUniversalEquals
  private given Logger[IO]                = Slf4jLogger.getLogger[IO]
  private val chapter                     = ChapterId(new UUID(0L, 1L))
  private val original                    = OriginalPhotoLocation(source = "/photos/trip", filename = "one.jpg")
  private val metadata                    = PhotoMetadata(hash = "original", maybeCapturedLocal = None, PhotoDimensions(width = 120, height = 80))
  private val content = PhotoContent(Vector(1.toByte).refineEither[MinLength[1]].fold[PhotoBytes](message => fail(message), identity))
  private val encoded = Vector(1.toByte).refineEither[ThumbnailBytesConstraint].fold[ThumbnailBytes](message => fail(message), identity)
  private val image   = EncodedThumbnail.from(encoded, ThumbnailDimensions(width = 60, height = 40), ThumbnailQuality.Standard)
    .fold(message => fail(message), identity)
  private val thumbnail      = Thumbnail(ThumbnailLocation(new UUID(0L, 3L)), version = "version", image.metadata)
  private val stored         = thumbnail.copy(location = ThumbnailLocation(new UUID(0L, 9L)))
  private val existing       = Photo(PhotoId(new UUID(0L, 4L)), chapter, original, metadata, thumbnail, maybeCaption = "Retained".some)
  private val complete       = PhotoStorage.DiscoveryResult.Complete(Vector(original), unsupportedCount = 2)
  private val absent         = PhotoStorage.DiscoveryResult.Complete(Vector.empty[OriginalPhotoLocation], unsupportedCount = 0)
  private val storedOriginal = PhotoStorage.ReadResult.Read(content, metadata)
  private val error          = new RuntimeException("boundary failed")

  test("should read the complete individual photo and distinguish missing, rejected and unavailable repository reads"):
    val cases: Vector[(PhotoRepository.FindResult | IO[PhotoRepository.FindResult], ReadResult)] = Vector(
      PhotoRepository.FindResult.Found(existing)       -> ReadResult.Found(existing),
      PhotoRepository.FindResult.NotFound              -> ReadResult.NotFound,
      PhotoRepository.FindResult.Failed(error)         -> ReadResult.Failed,
      error.raiseError[IO, PhotoRepository.FindResult] -> ReadResult.Failed
    )

    cases.traverse_ { case (response, expected) =>
      val manager = buildManager(Refs(), photoRead = response)

      manager.read(existing.id).map(result => assertEquals(result, expected))
    }

  test("should save exact captions and clear through the photo owner without import or read work"):
    val cases = Vector(
      PhotoRepository.SaveCaptionResult.Saved         -> SaveCaptionResult.Saved,
      PhotoRepository.SaveCaptionResult.PhotoNotFound -> SaveCaptionResult.PhotoNotFound,
      PhotoRepository.SaveCaptionResult.Failed(error) -> SaveCaptionResult.Failed,
      PhotoRepository.SaveCaptionResult.Uncertain     -> SaveCaptionResult.Uncertain
    )

    cases.traverse_ { case (response, expected) =>
      val refs    = Refs()
      val manager = buildManager(refs, caption = response)
      val texts   = Vector("日本\nVacanță", "", " ")

      for
        results <- texts.traverse(text => manager.saveCaption(chapter, existing.id, text = text))
        writes  <- refs.captions.get
      yield
        assertEquals(results, Vector.fill(texts.size)(expected))
        assertEquals(writes, texts.map(text => (chapter = chapter, photo = existing.id, text = text)))
    }

  test("should expose uncertain caption acknowledgement without reading or retrying"):
    val refs    = Refs()
    val manager = buildManager(refs, caption = error.raiseError[IO, PhotoRepository.SaveCaptionResult])

    for
      result   <- manager.saveCaption(chapter, existing.id, text = "Saved?")
      captions <- refs.captions.get
    yield
      assertEquals(result, SaveCaptionResult.Uncertain)
      assertEquals(captions, Vector((chapter = chapter, photo = existing.id, text = "Saved?")))

  test("should finish the caption transaction handoff before honoring cancellation"):
    TestControl.executeEmbed:
      val refs    = Refs()
      val signals = (Deferred[IO, Unit], Deferred[IO, Unit], Deferred[IO, Unit], Deferred[IO, Unit]).tupled

      signals.flatMap { case (entered, release, committed, cancelStarted) =>
        val caption =
          entered.complete(()).void >> release.get >> committed.complete(()).as(PhotoRepository.SaveCaptionResult.Saved)
        val manager = buildManager(refs, caption = caption)

        for
          worker       <- manager.saveCaption(chapter, existing.id, text = "Caption").start
          _            <- entered.get
          cancellation <- (cancelStarted.complete(()).void >> worker.cancel).start
          _            <- cancelStarted.get >> IO.cede
          _            <- release.complete(())
          _            <- cancellation.join
          maybeCommit  <- committed.tryGet
        yield assertEquals(maybeCommit, ().some)
      }

  test("should await publication, preserve identity and caption, and hand both thumbnail locations to recovery"):
    Vector(
      (metadata.copy(hash = "changed"), ThumbnailQuality.Standard),
      (metadata, ThumbnailQuality.Low)
    ).traverse_ { case (changed, previousQuality) =>
      val refs           = Refs()
      val expectedPhoto  = existing.copy(metadata = changed, thumbnail = stored)
      val expectedIntent =
        PhotoWriteIntent.Publication(PhotoWriteIntentId(new UUID(0L, 9L)), chapter, existing.id, stored.location, thumbnail.location.some)
      val storing = refs.journalEntries.get.map { intents =>
        assertEquals(intents, Vector(expectedIntent))
        ThumbnailStorage.StoreResult.Stored(stored): ThumbnailStorage.StoreResult
      }
      val finalizing = refs.publications.get.map { photos =>
        assertEquals(photos, Vector(expectedPhoto))
        PhotoWriteReconciler.ReconcileResult.Reconciled: PhotoWriteReconciler.ReconcileResult
      }
      val previousMetadata = ThumbnailMetadata.from(thumbnail.dimensions, previousQuality, bytes = thumbnail.bytes)
        .fold(message => fail(message), identity)
      val previous = existing.copy(thumbnail = thumbnail.copy(metadata = previousMetadata))
      val manager  = buildManager(
        refs,
        originalRead = PhotoStorage.ReadResult.Read(content, changed),
        listed = PhotoRepository.ListResult.Listed(Vector(previous)),
        storage = storing,
        finalization = finalizing
      )

      for
        result          <- manager.refresh(chapter, original.source)
        photos          <- refs.publications.get
        journalEntries  <- refs.journalEntries.get
        reconciliations <- refs.reconciliations.get
        originals       <- refs.thumbnailOriginals.get
        thumbnails      <- refs.thumbnails.get
      yield
        assertEquals(result, RefreshResult(unsupportedCount = 2, issues = Vector.empty[Issue]))
        assertEquals(photos, Vector(expectedPhoto))
        assertEquals(journalEntries, Vector(expectedIntent))
        assertEquals(reconciliations, Vector(expectedIntent))
        assertEquals(originals, Vector(content))
        assertEquals(thumbnails, Vector((location = stored.location, image = image)))
    }

  test("should generate new identities and skip unchanged hashes at the selected quality"):
    val freshRefs      = Refs()
    val unchangedRefs  = Refs()
    val expectedPhoto  = Photo(PhotoId(new UUID(0L, 9L)), chapter, original, metadata, stored, maybeCaption = None)
    val emptyInventory = PhotoRepository.ListResult.Listed(Vector.empty[Photo])

    for
      firstRefresh          <- buildManager(freshRefs, listed = emptyInventory).refresh(chapter, original.source)
      unchangedRefresh      <- buildManager(unchangedRefs).refresh(chapter, original.source)
      publications          <- freshRefs.publications.get
      unchangedOriginals    <- unchangedRefs.thumbnailOriginals.get
      unchangedPublications <- unchangedRefs.publications.get
    yield
      assertEquals(firstRefresh.issues, Vector.empty[Issue])
      assertEquals(unchangedRefresh.issues, Vector.empty[Issue])
      assertEquals(publications, Vector(expectedPhoto))
      assertEquals(unchangedOriginals, Vector.empty)
      assertEquals(unchangedPublications, Vector.empty)

  test("should attempt absence retirement only after completed enumeration and hand its evidence to recovery"):
    Vector(
      (PhotoRepository.WriteResult.Applied, Vector.empty[Issue]),
      (PhotoRepository.WriteResult.Failed, Vector(Issue.Persistence))
    ).traverse_ { case (removalResult, expectedIssues) =>
      val refs           = Refs()
      val expectedIntent = PhotoWriteIntent.Retirement(PhotoWriteIntentId(new UUID(0L, 9L)), chapter, existing.id, thumbnail.location)
      val manager        = buildManager(refs, discovery = absent, removalResult = removalResult)

      for
        result          <- manager.refresh(chapter, original.source)
        removals        <- refs.removals.get
        journalEntries  <- refs.journalEntries.get
        reconciliations <- refs.reconciliations.get
      yield
        assertEquals(result.issues, expectedIssues)
        assertEquals(removals, Vector(existing.id))
        assertEquals(journalEntries, Vector(expectedIntent))
        assertEquals(reconciliations, Vector(expectedIntent))
    }

  test("should retain inventory when discovery or inventory reading fails"):
    Vector[(PhotoStorage.DiscoveryResult | IO[PhotoStorage.DiscoveryResult], PhotoRepository.ListResult | IO[PhotoRepository.ListResult], Issue)](
      (PhotoStorage.DiscoveryResult.Failed(error), PhotoRepository.ListResult.Listed(Vector(existing)), Issue.Discovery),
      (error.raiseError[IO, PhotoStorage.DiscoveryResult], PhotoRepository.ListResult.Failed, Issue.Unexpected),
      (complete, PhotoRepository.ListResult.Failed, Issue.Persistence),
      (complete, error.raiseError[IO, PhotoRepository.ListResult], Issue.Persistence)
    ).traverse_ { case (discovery, listed, issue) =>
      val refs = Refs()

      for
        result       <- buildManager(refs, discovery = discovery, listed = listed).refresh(chapter, original.source)
        removals     <- refs.removals.get
        publications <- refs.publications.get
      yield
        assertEquals(result.issues, Vector(issue))
        assertEquals(removals, Vector.empty)
        assertEquals(publications, Vector.empty)
    }

  test("should retain previous photos and continue after individual read or generation failures"):
    val failedRead = (
      PhotoStorage.ReadResult.Failed(error),
      PhotoThumbnailGenerator.GenerationResult.Generated(image),
      Issue.Read(original.filename)
    )
    val unstableRead = (
      PhotoStorage.ReadResult.Unstable,
      PhotoThumbnailGenerator.GenerationResult.Generated(image),
      Issue.Unstable(original.filename)
    )
    val undecodableRead = (
      PhotoStorage.ReadResult.Undecodable,
      PhotoThumbnailGenerator.GenerationResult.Generated(image),
      Issue.Undecodable(original.filename)
    )
    val failedGeneration = (
      PhotoStorage.ReadResult.Read(content, metadata.copy(hash = "changed")),
      PhotoThumbnailGenerator.GenerationResult.Failed(error),
      Issue.Generation(original.filename)
    )
    Vector[(PhotoStorage.ReadResult | IO[PhotoStorage.ReadResult], PhotoThumbnailGenerator.GenerationResult, Issue)](
      failedRead,
      unstableRead,
      undecodableRead,
      (error.raiseError[IO, PhotoStorage.ReadResult], PhotoThumbnailGenerator.GenerationResult.Generated(image), Issue.Unexpected),
      failedGeneration
    ).traverse_ { case (reading, generation, issue) =>
      val refs                      = Refs()
      val second                    = original.copy(filename = "two.jpg")
      val discovery                 = PhotoStorage.DiscoveryResult.Complete(Vector(original, second), unsupportedCount = 0)
      val (secondRead, secondIssue) = issue match
        case Issue.Undecodable(_) => (PhotoStorage.ReadResult.Unstable, Issue.Unstable(second.filename))
        case _                    => (PhotoStorage.ReadResult.Undecodable, Issue.Undecodable(second.filename))
      val manager = buildManager(
        refs,
        discovery = discovery,
        originalRead = reading,
        additionalOriginals = Map(second -> secondRead),
        generation = generation
      )

      for
        actual       <- manager.refresh(chapter, original.source)
        publications <- refs.publications.get
        removals     <- refs.removals.get
      yield
        assertEquals(actual.issues, Vector(issue, secondIssue))
        assertEquals(publications, Vector.empty)
        assertEquals(removals, Vector.empty)
    }

  test("should preserve publication failures alongside explicit finalization issues"):
    val id          = PhotoWriteIntentId(new UUID(0L, 9L))
    val storedImage = ThumbnailStorage.StoreResult.Stored(stored)
    val rejected    = PhotoRepository.WriteResult.Failed
    val failures: Vector[(
        storage: ThumbnailStorage.StoreResult | IO[ThumbnailStorage.StoreResult],
        writing: PhotoRepository.WriteResult | IO[PhotoRepository.WriteResult],
        primary: Issue
    )] = Vector(
      (storage = ThumbnailStorage.StoreResult.Failed(error), writing = rejected, primary = Issue.Storage),
      (storage = error.raiseError[IO, ThumbnailStorage.StoreResult], writing = rejected, primary = Issue.Storage),
      (storage = storedImage, writing = rejected, primary = Issue.Persistence),
      (storage = storedImage, writing = error.raiseError[IO, PhotoRepository.WriteResult], primary = Issue.Persistence)
    )
    val outcomes = Vector(
      Vector.empty[PhotoWriteReconciler.Issue],
      Vector(PhotoWriteReconciler.Issue.References(id)),
      Vector(PhotoWriteReconciler.Issue.Cleanup(id, stored.location)),
      Vector(PhotoWriteReconciler.Issue.Completion(id))
    )

    failures.traverse_ { case (storage, writing, primary) =>
      outcomes.traverse_ { issues =>
        val refs    = Refs()
        val outcome = if issues.isEmpty then PhotoWriteReconciler.ReconcileResult.Reconciled else PhotoWriteReconciler.ReconcileResult.Failed(issues)
        val manager =
          buildManager(
            refs,
            listed = PhotoRepository.ListResult.Listed(Vector.empty[Photo]),
            storage = storage,
            publicationResult = writing,
            finalization = outcome
          )

        for
          result          <- manager.refresh(chapter, original.source)
          reconciliations <- refs.reconciliations.get
        yield
          assertEquals(result.issues, primary +: issues.map(Issue.Finalization(_)))
          val intent = PhotoWriteIntent.Publication(id, chapter, PhotoId(id.value), stored.location, maybePrevious = None)
          assertEquals(reconciliations, Vector(intent))
      }
    }

  test("should finish publication and absent-photo retirement handoffs before honoring cancellation"):
    Vector((false, false), (false, true), (true, false), (true, true)).traverse_ { case (retiring, committed) =>
      val refs = Refs()
      (Deferred[IO, Unit], Deferred[IO, Unit]).tupled.flatMap:
        case (saving, release) =>
          val writeResult = if committed then PhotoRepository.WriteResult.Applied else PhotoRepository.WriteResult.Failed
          val handoff     = saving.complete(()).void >> release.get
          val save        = handoff.as(writeResult)
          val remove: PhotoRepository.WriteResult | IO[PhotoRepository.WriteResult] = if committed then writeResult else handoff.as(writeResult)
          val finalization                                                          =
            (if retiring && committed then handoff else IO.unit).as(PhotoWriteReconciler.ReconcileResult.Reconciled)
          val reading   = PhotoStorage.ReadResult.Read(content, metadata.copy(hash = "changed"))
          val discovery = if retiring then absent else complete
          val manager   =
            buildManager(
              refs,
              discovery = discovery,
              publicationResult = save,
              removalResult = remove,
              finalization = finalization,
              originalRead = reading
            )
          val program =
            for
              refresh         <- manager.refresh(chapter, original.source).flatTap(_ => IO.cede).start
              _               <- saving.get
              cancellation    <- refresh.cancel.start
              _               <- cancellation.join
              result          <- refresh.join
              reconciliations <- refs.reconciliations.get
            yield
              assert(result.isCanceled)
              val id                       = PhotoWriteIntentId(new UUID(0L, 9L))
              val intent: PhotoWriteIntent =
                if retiring then PhotoWriteIntent.Retirement(id, chapter, existing.id, thumbnail.location)
                else PhotoWriteIntent.Publication(id, chapter, existing.id, stored.location, thumbnail.location.some)
              assertEquals(reconciliations, Vector(intent))

          for
            control                <- TestControl.execute(program)
            _                      <- control.tick
            maybeWaitingOutcome    <- control.results
            _                      <- release.complete(())
            _                      <- control.tick
            maybeProcessingOutcome <- control.results
          yield
            assertEquals(maybeWaitingOutcome, None)
            assertEquals(maybeProcessingOutcome, Outcome.succeeded[Id, Throwable, Unit](()).some)
    }

  test("should preserve absent photos when a retirement identity cannot be allocated"):
    val refs    = Refs()
    val manager = buildManager(refs, discovery = absent, nextId = error.raiseError[IO, UUID])

    for
      result          <- manager.refresh(chapter, original.source)
      removals        <- refs.removals.get
      journalEntries  <- refs.journalEntries.get
      reconciliations <- refs.reconciliations.get
    yield
      assertEquals(result.issues, Vector(Issue.Persistence))
      assertEquals(removals, Vector.empty)
      assertEquals(journalEntries, Vector.empty)
      assertEquals(reconciliations, Vector.empty)

  test("should reject publication before storing media when its durable evidence cannot be recorded"):
    Vector[PhotoRepository.RecordWriteResult | IO[PhotoRepository.RecordWriteResult]](
      PhotoRepository.RecordWriteResult.Failed,
      error.raiseError[IO, PhotoRepository.RecordWriteResult]
    ).traverse_ { recording =>
      val refs           = Refs()
      val emptyInventory = PhotoRepository.ListResult.Listed(Vector.empty[Photo])

      for
        result     <- buildManager(refs, listed = emptyInventory, recording = recording).refresh(chapter, original.source)
        thumbnails <- refs.thumbnails.get
      yield
        assertEquals(result.issues, Vector(Issue.Persistence))
        assertEquals(thumbnails, Vector.empty)
    }

  final private case class Refs():
    val thumbnailOriginals: Ref[IO, Vector[PhotoContent]]                                   = Ref.unsafe(Vector.empty)
    val thumbnails: Ref[IO, Vector[(location: ThumbnailLocation, image: EncodedThumbnail)]] = Ref.unsafe(Vector.empty)
    val publications: Ref[IO, Vector[Photo]]                                                = Ref.unsafe(Vector.empty)
    val removals: Ref[IO, Vector[PhotoId]]                                                  = Ref.unsafe(Vector.empty)
    val journalEntries: Ref[IO, Vector[PhotoWriteIntent]]                                   = Ref.unsafe(Vector.empty)
    val reconciliations: Ref[IO, Vector[PhotoWriteIntent]]                                  = Ref.unsafe(Vector.empty)
    val captions: Ref[IO, Vector[(chapter: ChapterId, photo: PhotoId, text: String)]]       = Ref.unsafe(Vector.empty)

  private def rejectOriginal(location: OriginalPhotoLocation) =
    new AssertionError(s"Unexpected original lookup for $location").raiseError[IO, PhotoStorage.ReadResult]

  private def buildManager(
      refs: Refs,
      discovery: PhotoStorage.DiscoveryResult | IO[PhotoStorage.DiscoveryResult] = complete,
      originalRead: PhotoStorage.ReadResult | IO[PhotoStorage.ReadResult] = storedOriginal,
      generation: PhotoThumbnailGenerator.GenerationResult = PhotoThumbnailGenerator.GenerationResult.Generated(image),
      storage: ThumbnailStorage.StoreResult | IO[ThumbnailStorage.StoreResult] = ThumbnailStorage.StoreResult.Stored(stored),
      listed: PhotoRepository.ListResult | IO[PhotoRepository.ListResult] = PhotoRepository.ListResult.Listed(Vector(existing)),
      publicationResult: PhotoRepository.WriteResult | IO[PhotoRepository.WriteResult] = PhotoRepository.WriteResult.Applied,
      removalResult: PhotoRepository.WriteResult | IO[PhotoRepository.WriteResult] = PhotoRepository.WriteResult.Applied,
      recording: PhotoRepository.RecordWriteResult | IO[PhotoRepository.RecordWriteResult] = PhotoRepository.RecordWriteResult.Recorded,
      finalization: PhotoWriteReconciler.ReconcileResult | IO[PhotoWriteReconciler.ReconcileResult] = PhotoWriteReconciler.ReconcileResult.Reconciled,
      nextId: UUID | IO[UUID] = new UUID(0L, 9L),
      photoRead: PhotoRepository.FindResult | IO[PhotoRepository.FindResult] = PhotoRepository.FindResult.Found(existing),
      caption: PhotoRepository.SaveCaptionResult | IO[PhotoRepository.SaveCaptionResult] =
        new AssertionError("Unexpected caption mutation").raiseError[IO, PhotoRepository.SaveCaptionResult],
      additionalOriginals: Map[OriginalPhotoLocation, PhotoStorage.ReadResult] = Map.empty
  ) =
    given IdGenerator[IO] with
      override def generateId: IO[UUID] = nextId match
        case value: UUID      => value.pure[IO]
        case effect: IO[UUID] => effect
    given Transaction[IO, IO] with
      override def run[A](program: IO[A]): IO[A]     = program
      override def resolve[A](program: IO[A]): IO[A] = program
    val originals = new PhotoStorage[IO]:
      override def discoverOriginals(source: PhotoSource): IO[PhotoStorage.DiscoveryResult] =
        if (source: String) === (original.source: String) then
          discovery match
            case value: PhotoStorage.DiscoveryResult      => value.pure[IO]
            case effect: IO[PhotoStorage.DiscoveryResult] => effect
        else new AssertionError(s"Unexpected discovery source: $source").raiseError[IO, PhotoStorage.DiscoveryResult]
      override def readOriginal(location: OriginalPhotoLocation): IO[PhotoStorage.ReadResult] =
        if location === original then
          originalRead match
            case value: PhotoStorage.ReadResult      => value.pure[IO]
            case effect: IO[PhotoStorage.ReadResult] => effect
        else additionalOriginals.get(location).fold(rejectOriginal(location))(_.pure[IO])
    val thumbnails = new ThumbnailStorage[IO]:
      override def read(location: ThumbnailLocation, version: String :| Not[Blank]): IO[ThumbnailStorage.ReadResult] =
        new AssertionError("Unexpected thumbnail read").raiseError[IO, ThumbnailStorage.ReadResult]
      override def store(location: ThumbnailLocation, value: EncodedThumbnail): IO[ThumbnailStorage.StoreResult] =
        refs.thumbnails.update(_.appended((location = location, image = value))) >> {
          storage match
            case value: ThumbnailStorage.StoreResult      => value.pure[IO]
            case effect: IO[ThumbnailStorage.StoreResult] => effect
        }
      override def remove(location: ThumbnailLocation): IO[ThumbnailStorage.RemoveResult] =
        new AssertionError("Unexpected cleanup outside recovery").raiseError[IO, ThumbnailStorage.RemoveResult]
    val photos = new PhotoRepository[IO]:
      override def find(photo: PhotoId): IO[PhotoRepository.FindResult] =
        if photo.value === existing.id.value then
          photoRead match
            case value: PhotoRepository.FindResult      => value.pure[IO]
            case effect: IO[PhotoRepository.FindResult] => effect
        else new AssertionError(s"Unexpected photo lookup for ${photo.value}").raiseError[IO, PhotoRepository.FindResult]
      override def saveCaption(chapter: ChapterId, id: PhotoId, text: String): IO[PhotoRepository.SaveCaptionResult] =
        refs.captions.update(_.appended((chapter = chapter, photo = id, text = text))) >> {
          caption match
            case value: PhotoRepository.SaveCaptionResult      => value.pure[IO]
            case effect: IO[PhotoRepository.SaveCaptionResult] => effect
        }
      override def listChapter(id: ChapterId): IO[PhotoRepository.ListResult] =
        if id.value === chapter.value then
          listed match
            case value: PhotoRepository.ListResult      => value.pure[IO]
            case effect: IO[PhotoRepository.ListResult] => effect
        else new AssertionError(s"Unexpected inventory lookup for ${id.value}").raiseError[IO, PhotoRepository.ListResult]
      override def save(photo: Photo): IO[PhotoRepository.WriteResult] =
        refs.publications.update(_ :+ photo) >> {
          publicationResult match
            case value: PhotoRepository.WriteResult      => value.pure[IO]
            case effect: IO[PhotoRepository.WriteResult] => effect
        }
      override def remove(photo: PhotoId): IO[PhotoRepository.WriteResult] =
        refs.removals.update(_ :+ photo) >> {
          removalResult match
            case value: PhotoRepository.WriteResult      => value.pure[IO]
            case effect: IO[PhotoRepository.WriteResult] => effect
        }
      override def recordWrite(intent: PhotoWriteIntent): IO[PhotoRepository.RecordWriteResult] =
        refs.journalEntries.update(_ :+ intent) >> {
          recording match
            case value: PhotoRepository.RecordWriteResult      => value.pure[IO]
            case effect: IO[PhotoRepository.RecordWriteResult] => effect
        }
      override def completeWrite(id: PhotoWriteIntentId): IO[PhotoRepository.CompleteWriteResult] =
        new AssertionError("Unexpected completion outside recovery").raiseError[IO, PhotoRepository.CompleteWriteResult]
      override def listUnfinishedWrites: IO[PhotoRepository.ListUnfinishedWritesResult] =
        new AssertionError("Unexpected listing outside recovery").raiseError[IO, PhotoRepository.ListUnfinishedWritesResult]
    val generator = new PhotoThumbnailGenerator[IO]:
      override def quality: ThumbnailQuality                                                   = ThumbnailQuality.Standard
      override def generate(value: PhotoContent): IO[PhotoThumbnailGenerator.GenerationResult] =
        refs.thumbnailOriginals.update(_ :+ value) >> generation.pure[IO]
    val reconciler = new PhotoWriteReconciler[IO]:
      override def reconcileUnfinished: IO[PhotoWriteReconciler.ReconcileResult] =
        new AssertionError("Unexpected startup recovery").raiseError[IO, PhotoWriteReconciler.ReconcileResult]
      override def reconcile(intent: PhotoWriteIntent): IO[PhotoWriteReconciler.ReconcileResult] =
        refs.reconciliations.update(_ :+ intent) >> {
          finalization match
            case value: PhotoWriteReconciler.ReconcileResult      => value.pure[IO]
            case effect: IO[PhotoWriteReconciler.ReconcileResult] => effect
        }
    PhotoManager.make[IO, IO](originals, thumbnails, photos, generator, reconciler)
