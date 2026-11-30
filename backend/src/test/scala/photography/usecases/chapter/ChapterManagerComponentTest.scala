package photography.usecases.chapter

import cats.data.NonEmptyList
import cats.effect.{Deferred, IO, Ref}
import cats.effect.std.Mutex
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import photography.domain.album.*
import photography.capabilities.{Transaction, MutationLock}
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.domain.gear.*
import photography.ports.chapter.ChapterRepository
import photography.usecases.gear.GearManager
import photography.usecases.chapter.ChapterManager.*
import java.util.UUID
import scala.concurrent.duration.*

final class ChapterManagerComponentTest extends CatsEffectSuite:
  private given Logger[IO]   = Slf4jLogger.getLogger[IO]
  private val album          = AlbumId(new UUID(0L, 1L))
  private val chapter        = ChapterId(new UUID(0L, 2L))
  private val camera         = Camera(CameraId(new UUID(0L, 3L)), code = "camera", friendlyName = "Camera", kind = CameraKind.FixedLens)
  private val selection      = Vector(CameraSelection(camera.id, CameraUse.FixedLens))
  private val savedSelection = GearSelection.from(selection).fold(reason => fail(s"Invalid gear fixture: $reason"), identity)

  test("should read saved chapter gear without disguising missing or failed reads as empty selections"):
    val emptySelection = GearSelection.empty
    val noGear         = ChapterRepository.GearReadResult.Found(selection = emptySelection) -> GearReadResult.Found(selection = emptySelection)
    val cases          = Vector(
      ChapterRepository.GearReadResult.Found(selection = savedSelection) -> GearReadResult.Found(selection = savedSelection),
      noGear,
      ChapterRepository.GearReadResult.NotFound -> GearReadResult.NotFound,
      ChapterRepository.GearReadResult.Failed   -> GearReadResult.Failed
    )

    cases.traverse_ { case (response, expected) =>
      val refs = Refs()

      for
        manager <- buildManager(refs, gearReadResult = response)
        result  <- manager.readGear(album, chapter)
        calls   <- refs.reads.get
      yield
        assertEquals(result, expected)
        assertEquals(calls, Vector((album = album, chapter = chapter)))
    }

  test("should replace complete ordered gear once with the checked selection"):
    val cases = Vector(
      ChapterRepository.GearWriteResult.Saved     -> GearReplaceResult.Saved,
      ChapterRepository.GearWriteResult.NotFound  -> GearReplaceResult.NotFound,
      ChapterRepository.GearWriteResult.Failed    -> GearReplaceResult.Failed,
      ChapterRepository.GearWriteResult.Uncertain -> GearReplaceResult.Uncertain
    )

    cases.traverse_ { case (response, expected) =>
      val refs = Refs()

      for
        manager <- buildManager(refs, gearWriteResult = response)
        result  <- manager.replaceGear(album, chapter, selection = selection)
        events  <- refs.events.get
        writes  <- refs.writes.get
      yield
        assertEquals(result, expected)
        assertEquals(events, Vector("check", "replace"))
        assertEquals(writes.map(_.selection.entries), Vector(selection))
        assertEquals(writes.map(write => (write.album, write.chapter)), Vector((album, chapter)))
    }

  test("should report rejected selections and unavailable catalogs without persistence"):
    val duplicate = GearSelection.Failure.DuplicateCamera
    val cases     = Vector(
      GearManager.SelectionResult.Rejected(duplicate) -> GearReplaceResult.Rejected(duplicate),
      GearManager.SelectionResult.Failed              -> GearReplaceResult.Failed
    )

    cases.traverse_ { case (checked, expected) =>
      val refs = Refs()

      for
        manager <- buildManager(refs, checked = checked)
        result  <- manager.replaceGear(album, chapter, selection = selection)
        events  <- refs.events.get
        checks  <- refs.checks.get
      yield
        assertEquals(result, expected)
        assertEquals(events, Vector("check"))
        assertEquals(checks, Vector(selection))
    }

  test("should coordinate selection checks and replacement while preserving cancellation-safe handoff"):
    TestControl.executeEmbed:
      val refs = Refs()

      for
        mutex      <- Mutex[IO]
        reading    <- Deferred[IO, Unit]
        release    <- Deferred[IO, Unit]
        first      <- buildManager(refs, maybeMutex = mutex.some, beforeCheck = reading.complete(()).void >> release.get)
        second     <- buildManager(refs, maybeMutex = mutex.some)
        pending    <- first.replaceGear(album, chapter, selection = selection).start
        _          <- reading.get
        cancelling <- pending.cancel.start
        waiting    <- second.replaceGear(album, chapter, selection = selection).start
        _          <- IO.sleep(1.millis)
        _          <- waiting.cancel
        before     <- refs.events.get
        _          <- release.complete(())
        _          <- pending.join
        _          <- cancelling.joinWithNever
        result     <- second.replaceGear(album, chapter, selection = selection)
        after      <- refs.events.get
      yield
        assertEquals(before, Vector("check"))
        assertEquals(result, GearReplaceResult.Saved)
        assertEquals(after, Vector("check", "replace", "check", "replace"))

  test("should report failed transaction reads and uncertain write acknowledgements without replay"):
    val failure = new IllegalStateException("Transaction failed").raiseError[IO, Unit]

    for
      manager <- buildManager(Refs(), beforeTransaction = failure)
      read    <- manager.readGear(album, chapter)
      write   <- manager.replaceGear(album, chapter, selection = selection)
    yield
      assertEquals(read, GearReadResult.Failed)
      assertEquals(write, GearReplaceResult.Uncertain)

  final private case class Refs():
    val events: Ref[IO, Vector[String]]                                                         = Ref.unsafe(Vector.empty)
    val checks: Ref[IO, Vector[Vector[CameraSelection]]]                                        = Ref.unsafe(Vector.empty)
    val reads: Ref[IO, Vector[(album: AlbumId, chapter: ChapterId)]]                            = Ref.unsafe(Vector.empty)
    val writes: Ref[IO, Vector[(album: AlbumId, chapter: ChapterId, selection: GearSelection)]] = Ref.unsafe(Vector.empty)

  private def buildManager(
      refs: Refs,
      gearReadResult: ChapterRepository.GearReadResult = ChapterRepository.GearReadResult.Found(selection = savedSelection),
      gearWriteResult: ChapterRepository.GearWriteResult = ChapterRepository.GearWriteResult.Saved,
      checked: GearManager.SelectionResult = GearManager.SelectionResult.Accepted(savedSelection),
      maybeMutex: Option[Mutex[IO]] = None,
      beforeCheck: IO[Unit] = IO.unit,
      beforeTransaction: IO[Unit] = IO.unit
  ) =
    given Transaction[IO, IO] with
      override def run[A](program: IO[A]): IO[A]     = beforeTransaction >> program
      override def resolve[A](program: IO[A]): IO[A] = failUnexpected
    val chapters = new ChapterRepository[IO]:
      override def readGear(owner: AlbumId, id: ChapterId): IO[ChapterRepository.GearReadResult] =
        refs.reads.update(_.appended((album = owner, chapter = id))).as(gearReadResult)
      override def replaceGear(owner: AlbumId, id: ChapterId, values: GearSelection): IO[ChapterRepository.GearWriteResult] =
        refs.writes.update(_.appended((album = owner, chapter = id, selection = values))) >> refs.events.update(_ :+ "replace").as(gearWriteResult)
      override def readSelections: IO[ChapterRepository.SelectionsReadResult]                                                = failUnexpected
      override def saveDescription(owner: AlbumId, id: ChapterId, text: String): IO[ChapterRepository.SaveDescriptionResult] = failUnexpected
      override def findSource(id: ChapterId): IO[ChapterRepository.SourceResult]                                             = failUnexpected
      override def create(owner: AlbumId, value: ChapterRepository.NewChapter, order: NonEmptyList[ChapterId]): IO[ChapterRepository.CreateResult] =
        failUnexpected
      override def update(command: ChapterRepository.Update): IO[ChapterRepository.UpdateResult] = failUnexpected
    val gear = new GearManager.SelectionCheck[IO]:
      override def checkSelection(entries: Vector[CameraSelection]): IO[GearManager.SelectionResult] =
        refs.checks.update(_ :+ entries) >> refs.events.update(_ :+ "check") >> beforeCheck.as(checked)
    maybeMutex.fold(Mutex[IO])(_.pure[IO]).map { mutex =>
      val mutationLock = MutationLock.fromMutex(mutex)
      ChapterManager.make(chapters, gear, mutationLock)
    }

  private def failUnexpected[A]: IO[A] = new AssertionError("Unexpected operation").raiseError[IO, A]
