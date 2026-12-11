package photography.usecases.editing

import cats.effect.{Deferred, IO, Outcome, Ref}
import cats.effect.std.Mutex
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import fs2.Stream
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import photography.domain.album.{AlbumId, ChapterId, PhotoId}
import photography.domain.editing.*
import photography.domain.layout.SpreadId
import photography.ports.album.AlbumCompositionRepository
import photography.ports.album.AlbumCompositionRepository.{CompositionResult, OpeningResult}
import photography.ports.photo.PhotoPlacementRepository
import photography.ports.photo.PhotoPlacementRepository.TargetResult
import photography.usecases.editing.EditingGuard.{Protection, Result}
import photography.usecases.editing.EditorSessionManager.*

import java.util.UUID
import scala.concurrent.duration.*

final class EditingGuardComponentTest extends CatsEffectSuite:
  private val album            = AlbumId(new UUID(0L, 1L))
  private val opening          = SpreadId(new UUID(0L, 3L))
  private val target           = EditingTarget.Spread(opening)
  private val connection       = EditorConnection(SessionId(new UUID(0L, 7L)), TabId(new UUID(0L, 8L)), ConnectionGeneration(new UUID(0L, 9L)))
  private val grant            = GrantId(new UUID(0L, 10L))
  private val chapter          = ChapterId(new UUID(0L, 11L))
  private val photo            = PhotoId(new UUID(0L, 12L))
  private val openingResult    = OpeningResult.Found(opening)
  private val unusedMembership = new AlbumCompositionRepository.MembershipReader[IO]:
    override def readComposition(album: AlbumId): IO[CompositionResult] =
      new AssertionError("Unexpected whole-album membership acquisition").raiseError[IO, CompositionResult]
    override def readOpening(album: AlbumId, maybeChapter: Option[ChapterId]): IO[OpeningResult] =
      new AssertionError("Unexpected opening acquisition").raiseError[IO, OpeningResult]
  private val unusedTargets = new PhotoPlacementRepository.TargetReader[IO]:
    override def findTarget(chapter: ChapterId, photo: PhotoId): IO[TargetResult] =
      new AssertionError("Unexpected photo target acquisition").raiseError[IO, TargetResult]

  Vector(target.some, EditingTarget.Cover(album).some, none[EditingTarget]).foreach { maybeTarget =>
    test(s"should resolve current caption target $maybeTarget and recheck authority before writing"):
      Mutex[IO].flatMap: mutex =>
        given Mutex[IO] = mutex
        val refs        = Refs()
        (
          Ref.of[IO, ConnectionAuthorizationResult](ConnectionAuthorizationResult.Authorized),
          Ref.of[IO, AuthorizationResult](AuthorizationResult.Authorized),
          Ref.of[IO, TargetResult](TargetResult.Found(maybeTarget))
        ).flatMapN { (connectionAuthorization, grantAuthorization, photoTarget) =>
          val sessions     = new AuthorizationStub(refs.calls, connectionAuthorization.get, grantAuthorization.get)
          val targets      = buildTargets(refs.calls, photoTarget.get)
          val guard        = EditingGuard.make(sessions, unusedMembership, targets)
          val ownSpread    = Protection.OwnPhotoSpread(chapter, photo)
          val write        = refs.calls.update(_ :+ Call.Written)
          val guardedWrite = guard.runAuthorized(connection, ownSpread, grant.some)(write)

          for
            writeResult              <- guardedWrite
            _                        <- photoTarget.set(TargetResult.Found(maybeTarget = None))
            unplacedResult           <- guard.runAuthorized(connection, ownSpread, maybeGrant = None)(write)
            _                        <- photoTarget.set(TargetResult.Found(maybeTarget))
            _                        <- grantAuthorization.set(AuthorizationResult.Rejected(Failure.StaleGrant))
            staleGrantResult         <- guardedWrite
            _                        <- photoTarget.set(TargetResult.PhotoNotFound)
            photoNotFoundResult      <- guardedWrite
            _                        <- photoTarget.set(TargetResult.Failed)
            targetFailureResult      <- guardedWrite
            _                        <- connectionAuthorization.set(ConnectionAuthorizationResult.Rejected(Failure.ObsoleteConnection))
            obsoleteConnectionResult <- guardedWrite
            calls                    <- refs.calls.get
          yield
            val grantCheck    = maybeTarget.fold[Call](Call.Affected(connection, Set.empty, grant.some))(Call.Target(connection, _, grant))
            val targetLookup  = Vector(Call.Connection(connection), Call.PhotoTarget(chapter, photo))
            val expectedCalls =
              targetLookup ++ Vector(grantCheck, Call.Written) ++ targetLookup ++
                Vector(Call.Affected(connection, Set.empty, maybeGrant = None), Call.Written) ++
                targetLookup ++ Vector(grantCheck) ++ targetLookup ++ targetLookup ++ Vector(Call.Connection(connection))
            assertEquals(writeResult, Result.Completed(()))
            assertEquals(unplacedResult, Result.Completed(()))
            assertEquals(staleGrantResult, Result.Rejected[Unit](Failure.StaleGrant))
            assertEquals(photoNotFoundResult, Result.PhotoNotFound[Unit]())
            assertEquals(targetFailureResult, Result.Failed[Unit]())
            assertEquals(obsoleteConnectionResult, Result.Rejected[Unit](Failure.ObsoleteConnection))
            assertEquals(calls, expectedCalls)
        }
  }

  Vector(none[ChapterId], chapter.some).foreach { maybeChapter =>
    test(s"should resolve only opening $maybeChapter and preserve missing, failed, stale and obsolete outcomes"):
      Mutex[IO].flatMap: mutex =>
        given Mutex[IO]     = mutex
        val protection      = maybeChapter.fold[Protection](Protection.OwnAlbumOpening(album))(Protection.OwnChapterOpening(album, _))
        val replacedOpening = SpreadId(new UUID(0L, 4L))
        val relationship    = Vector(Call.Connection(connection), Call.Opening(album, maybeChapter))
        val refs            = Refs()

        (
          Ref.of[IO, ConnectionAuthorizationResult](ConnectionAuthorizationResult.Authorized),
          Ref.of[IO, AuthorizationResult](AuthorizationResult.Authorized),
          Ref.of[IO, OpeningResult](openingResult)
        ).flatMapN { (connected, authorized, current) =>
          val sessions   = new AuthorizationStub(refs.calls, connected.get, authorized.get)
          val membership = buildMembership(refs.calls, current.get)
          val guard      = EditingGuard.make(sessions, membership, unusedTargets)
          val save       = guard.runAuthorized(connection, protection, grant.some)(refs.calls.update(_ :+ Call.Written))

          for
            initialResult            <- save
            _                        <- current.set(OpeningResult.Found(replacedOpening))
            _                        <- authorized.set(AuthorizationResult.Rejected(Failure.StaleGrant))
            replacedOpeningResult    <- save
            _                        <- current.set(maybeChapter.fold[OpeningResult](OpeningResult.AlbumNotFound)(_ => OpeningResult.ChapterNotFound))
            missingOpeningResult     <- save
            _                        <- current.set(OpeningResult.AlbumNotFound)
            absentAlbumResult        <- save
            _                        <- current.set(OpeningResult.Failed(AlbumCompositionRepository.Failure.Unavailable))
            failedOpeningResult      <- save
            _                        <- connected.set(ConnectionAuthorizationResult.Rejected(Failure.ObsoleteConnection))
            obsoleteConnectionResult <- save
            observed                 <- refs.calls.get
          yield
            val initial  = relationship ++ Vector(Call.Target(connection, target, grant), Call.Written)
            val changed  = relationship :+ Call.Target(connection, EditingTarget.Spread(replacedOpening), grant)
            val expected = initial ++ changed ++ Vector.fill(3)(relationship).flatten :+ Call.Connection(connection)
            assertEquals(initialResult, Result.Completed(()))
            assertEquals(replacedOpeningResult, Result.Rejected[Unit](Failure.StaleGrant))
            assertEquals(missingOpeningResult, maybeChapter.fold[Result[Unit]](Result.AlbumNotFound())(_ => Result.ChapterNotFound()))
            assertEquals(absentAlbumResult, Result.AlbumNotFound[Unit]())
            assertEquals(failedOpeningResult, Result.Failed[Unit]())
            assertEquals(obsoleteConnectionResult, Result.Rejected[Unit](Failure.ObsoleteConnection))
            assertEquals(observed, expected)
        }
  }

  Vector(Protection.OwnAlbumOpening(album), Protection.OwnChapterOpening(album, chapter), Protection.OwnPhotoSpread(chapter, photo)).foreach {
    protection =>
      Vector(Failure.StaleSession, Failure.StaleGrant).foreach { failure =>
        test(s"should preserve $failure for $protection after a paused relationship read and keep coordination usable"):
          Mutex[IO].flatMap: mutex =>
            given Mutex[IO]  = mutex
            val refs         = Refs()
            val relationship = protection match
              case Protection.OwnAlbumOpening(_)       => Call.Opening(album, maybeChapter = None)
              case Protection.OwnChapterOpening(_, id) => Call.Opening(album, maybeChapter = id.some)
              case _                                   => Call.PhotoTarget(chapter, photo)
            def pausedTarget(entered: Deferred[IO, Unit], finish: Deferred[IO, Unit]) =
              buildTargets(refs.calls, entered.complete(()).void >> finish.get.as(TargetResult.Found(target.some)))

            (
              Ref.of[IO, AuthorizationResult](AuthorizationResult.Authorized),
              Deferred[IO, Unit],
              Deferred[IO, Unit]
            ).flatMapN { (authorization, entered, finish) =>
              val sessions   = new AuthorizationStub(refs.calls, ConnectionAuthorizationResult.Authorized.pure[IO], authorization.get)
              val membership = buildMembership(refs.calls, entered.complete(()).void >> finish.get.as(openingResult))
              val targets    = pausedTarget(entered, finish)
              val guard      = EditingGuard.make(sessions, membership, targets)

              for
                writing             <- guard.runAuthorized(connection, protection, grant.some)(refs.written.update(_ + 1)).start
                _                   <- entered.get
                paused              <- refs.calls.get
                _                   <- authorization.set(AuthorizationResult.Rejected(failure))
                _                   <- finish.complete(())
                authorizationResult <- writing.joinWithNever
                before              <- refs.written.get
                _                   <- authorization.set(AuthorizationResult.Authorized)
                writeResult         <- guard.runAuthorized(connection, protection, grant.some)(refs.written.update(_ + 1))
                after               <- refs.written.get
                observed            <- refs.calls.get
              yield
                val expected = Vector.fill(2)(Vector(Call.Connection(connection), relationship, Call.Target(connection, target, grant))).flatten
                assertEquals(paused, Vector(Call.Connection(connection), relationship))
                assertEquals(authorizationResult, Result.Rejected[Unit](failure))
                assertEquals(before, 0)
                assertEquals(writeResult, Result.Completed(()))
                assertEquals(after, 1)
                assertEquals(observed, expected)
            }
      }
  }

  test("should finish admitted writes across authority loss and cancellation while waiting coordination sees their result"):
    TestControl.executeEmbed:
      Mutex[IO].flatMap: mutex =>
        given Mutex[IO]                                                          = mutex
        val refs                                                                 = Refs()
        def finishWrite(entered: Deferred[IO, Unit], finish: Deferred[IO, Unit]) =
          entered.complete(()).void >> finish.get >> refs.written.update(_ + 1)

        (
          Ref.of[IO, AuthorizationResult](AuthorizationResult.Authorized),
          Deferred[IO, Unit],
          Deferred[IO, Unit],
          Deferred[IO, Unit],
          Deferred[IO, Int]
        ).flatMapN { (authorization, entered, finish, canceled, acquired) =>
          val sessions = new AuthorizationStub(refs.calls, ConnectionAuthorizationResult.Authorized.pure[IO], authorization.get)
          val guard    = EditingGuard.make(sessions, unusedMembership, unusedTargets)
          val write    = guard.runAuthorized(connection, Protection.OwnSpread(target), grant.some)(finishWrite(entered, finish))

          for
            writing       <- write.start
            _             <- entered.get
            waiter        <- write.start
            _             <- IO.sleep(1.second)
            _             <- waiter.cancel
            waiting       <- waiter.join
            queued        <- write.start
            canceling     <- (writing.cancel >> canceled.complete(())).start
            _             <- authorization.set(AuthorizationResult.Rejected(Failure.StaleSession))
            acquiring     <- mutex.lock.surround(refs.written.get.flatMap(count => acquired.complete(count).void)).start
            _             <- IO.sleep(1.second)
            maybeCanceled <- canceled.tryGet
            maybeAcquired <- acquired.tryGet
            _             <- finish.complete(())
            _             <- canceling.joinWithNever
            writeResult   <- writing.joinWithNever
            queuedResult  <- queued.joinWithNever
            _             <- acquiring.joinWithNever
            observed      <- acquired.get
            calls         <- refs.calls.get
          yield
            assertEquals(maybeCanceled, none[Unit])
            assertEquals(maybeAcquired, none[Int])
            assertEquals(writeResult, Result.Completed(()))
            assertEquals(queuedResult, Result.Rejected[Unit](Failure.StaleSession))
            waiting match
              case Outcome.Canceled() => ()
              case other              => fail(s"Expected canceled waiter, obtained $other")
            assertEquals(observed, 1)
            assertEquals(calls, Vector.fill(2)(Call.Target(connection, target, grant)))
        }

  test("should keep relationship acquisition, admission and persistence in one interval before waiting coordination"):
    TestControl.executeEmbed:
      Mutex[IO].flatMap: mutex =>
        given Mutex[IO] = mutex
        val refs        = Refs()
        (
          Deferred[IO, Unit],
          Deferred[IO, Unit],
          Deferred[IO, Int]
        ).flatMapN { (entered, finish, acquired) =>
          val sessions = new AuthorizationStub(refs.calls, ConnectionAuthorizationResult.Authorized.pure[IO], AuthorizationResult.Authorized.pure[IO])
          val membership = buildMembership(refs.calls, entered.complete(()).void >> finish.get.as(openingResult))
          val guard      = EditingGuard.make(sessions, membership, unusedTargets)

          for
            writing               <- guard.runAuthorized(connection, Protection.OwnAlbumOpening(album), grant.some)(refs.written.update(_ + 1)).start
            _                     <- entered.get
            acquiring             <- mutex.lock.surround(refs.written.get.flatMap(count => acquired.complete(count).void)).start
            _                     <- IO.sleep(1.second)
            maybeEarlyAcquisition <- acquired.tryGet
            _                     <- finish.complete(())
            writeResult           <- writing.joinWithNever
            _                     <- acquiring.joinWithNever
            observed              <- acquired.get
            reads                 <- refs.calls.get
          yield
            assertEquals(maybeEarlyAcquisition, none[Int])
            assertEquals(reads, Vector(Call.Connection(connection), Call.Opening(album, maybeChapter = None), Call.Target(connection, target, grant)))
            assertEquals(writeResult, Result.Completed(()))
            assertEquals(observed, 1)
        }

  Vector(target, EditingTarget.Cover(album)).foreach { destination =>
    test(s"should forward direct and shared $destination proof and preserve the authority's decisions without replay"):
      Mutex[IO].flatMap: mutex =>
        given Mutex[IO] = mutex
        val refs        = Refs()
        Ref.of[IO, AuthorizationResult](AuthorizationResult.Authorized).flatMap: authorization =>
          val sessions = new AuthorizationStub(refs.calls, ConnectionAuthorizationResult.Authorized.pure[IO], authorization.get)
          val guard    = EditingGuard.make(sessions, unusedMembership, unusedTargets)
          val mutation = refs.written.update(_ + 1)

          for
            unownedTargetResult <- guard.runAuthorized(connection, Protection.OwnSpread(destination), maybeGrant = None)(mutation)
            ownedTargetResult   <- guard.runAuthorized(connection, Protection.OwnSpread(destination), grant.some)(mutation)
            sharedResult        <- guard.runAuthorized(connection, Protection.ChangeSpreads(Set(destination)), grant.some)(mutation)
            unlockedResult      <- guard.runAuthorized(connection, Protection.ChangeSpreads(Set(destination)), maybeGrant = None)(mutation)
            _                   <- authorization.set(AuthorizationResult.Rejected(Failure.StaleGrant))
            staleGrantResult    <- guard.runAuthorized(connection, Protection.OwnSpread(destination), grant.some)(mutation)
            _                   <- authorization.set(AuthorizationResult.Blocked(destination, EditorId(new UUID(0L, 6L)), "Other"))
            blockedResult       <- guard.runAuthorized(connection, Protection.ChangeSpreads(Set(destination)), maybeGrant = None)(mutation)
            count               <- refs.written.get
            observed            <- refs.calls.get
          yield
            val expected = Vector(
              Call.Target(connection, destination, grant),
              Call.Affected(connection, Set(destination), grant.some),
              Call.Affected(connection, Set(destination), maybeGrant = None),
              Call.Target(connection, destination, grant),
              Call.Affected(connection, Set(destination), maybeGrant = None)
            )
            assertEquals(unownedTargetResult, Result.Rejected[Unit](Failure.StaleGrant))
            assertEquals(blockedResult, Result.Blocked[Unit](EditorId(new UUID(0L, 6L)), "Other"))
            assertEquals(ownedTargetResult, Result.Completed(()))
            assertEquals(sharedResult, Result.Completed(()))
            assertEquals(unlockedResult, Result.Completed(()))
            assertEquals(staleGrantResult, Result.Rejected[Unit](Failure.StaleGrant))
            assertEquals(count, 3)
            assertEquals(observed, expected)
  }

  test("should allow independent shared writes and release coordination after application failure"):
    Mutex[IO].flatMap: mutex =>
      given Mutex[IO] = mutex
      val refs        = Refs()
      Ref.of[IO, ConnectionAuthorizationResult](ConnectionAuthorizationResult.Authorized).flatMap: connected =>
        val sessions = new AuthorizationStub(refs.calls, connected.get, AuthorizationResult.Authorized.pure[IO])
        val guard    = EditingGuard.make(sessions, unusedMembership, unusedTargets)
        val cause    = new IllegalStateException("Persistence failed")
        val spreads  = Protection.ChangeSpreads(Set(target))
        val write    = refs.written.update(_ + 1)

        for
          failedWriteResult        <- guard.runAuthorized(connection, spreads, maybeGrant = None)(cause.raiseError[IO, Unit]).attempt
          spreadWriteResult        <- guard.runAuthorized(connection, spreads, maybeGrant = None)(write)
          independentWriteResult   <- guard.runAuthorized(connection, Protection.ActiveTab, maybeGrant = None)(write)
          _                        <- connected.set(ConnectionAuthorizationResult.Rejected(Failure.ObsoleteConnection))
          obsoleteConnectionResult <- guard.runAuthorized(connection, Protection.ActiveTab, maybeGrant = None)(write)
          count                    <- refs.written.get
          observed                 <- refs.calls.get
        yield
          val expected = Vector(
            Call.Affected(connection, Set(target), maybeGrant = None),
            Call.Affected(connection, Set(target), maybeGrant = None),
            Call.Connection(connection),
            Call.Connection(connection)
          )
          assertEquals(failedWriteResult, cause.asLeft[Result[Unit]])
          assertEquals(spreadWriteResult, Result.Completed(()))
          assertEquals(independentWriteResult, Result.Completed(()))
          assertEquals(obsoleteConnectionResult, Result.Rejected[Unit](Failure.ObsoleteConnection))
          assertEquals(count, 2)
          assertEquals(observed, expected)

  private enum Call:
    case Connection(connection: EditorConnection)
    case Target(connection: EditorConnection, target: EditingTarget, grant: GrantId)
    case Affected(connection: EditorConnection, targets: Set[EditingTarget], maybeGrant: Option[GrantId])
    case Opening(album: AlbumId, maybeChapter: Option[ChapterId])
    case PhotoTarget(chapter: ChapterId, photo: PhotoId)
    case Written

  final private case class Refs():
    val calls: Ref[IO, Vector[Call]] = Ref.unsafe(Vector.empty)
    val written: Ref[IO, Int]        = Ref.unsafe(0)

  private def buildMembership(calls: Ref[IO, Vector[Call]], response: IO[OpeningResult]) =
    new AlbumCompositionRepository.MembershipReader[IO]:
      override def readComposition(album: AlbumId): IO[CompositionResult] =
        new AssertionError("Unexpected whole-album membership acquisition").raiseError[IO, CompositionResult]
      override def readOpening(album: AlbumId, maybeChapter: Option[ChapterId]): IO[OpeningResult] =
        calls.update(_ :+ Call.Opening(album, maybeChapter)) >> response

  private def buildTargets(calls: Ref[IO, Vector[Call]], response: IO[TargetResult]) =
    new PhotoPlacementRepository.TargetReader[IO]:
      override def findTarget(chapter: ChapterId, photo: PhotoId): IO[TargetResult] =
        calls.update(_ :+ Call.PhotoTarget(chapter, photo)) >> response

  private class AuthorizationStub(calls: Ref[IO, Vector[Call]], connected: IO[ConnectionAuthorizationResult], authorized: IO[AuthorizationResult])
      extends EditorSessionManager[IO]:
    override def authorizeConnection(connection: EditorConnection): IO[ConnectionAuthorizationResult] =
      calls.update(_ :+ Call.Connection(connection)) >> connected
    override def authorizeTarget(connection: EditorConnection, target: EditingTarget, grant: GrantId): IO[AuthorizationResult] =
      calls.update(_ :+ Call.Target(connection, target, grant)) >> authorized
    override def authorizeAffected(connection: EditorConnection, targets: Set[EditingTarget], maybeGrant: Option[GrantId]): IO[AuthorizationResult] =
      calls.update(_ :+ Call.Affected(connection, targets, maybeGrant)) >> authorized
    override def register(owner: EditorId, alias: EditorAlias, maybeSession: Option[SessionId]): IO[RegisterResult] =
      new AssertionError("Unexpected registration").raiseError[IO, RegisterResult]
    override def bind(session: SessionId, tab: TabId): IO[BindResult] =
      new AssertionError("Unexpected binding").raiseError[IO, BindResult]
    override def unbind(connection: EditorConnection): IO[UnbindResult] =
      new AssertionError("Unexpected release").raiseError[IO, UnbindResult]
    override def recordHeartbeat(connection: EditorConnection): IO[HeartbeatResult] =
      new AssertionError("Unexpected heartbeat").raiseError[IO, HeartbeatResult]
    override def read(connection: EditorConnection): IO[ReadResult] =
      new AssertionError("Unexpected session read").raiseError[IO, ReadResult]
    override def rename(connection: EditorConnection, alias: EditorAlias): IO[RenameResult] =
      new AssertionError("Unexpected alias change").raiseError[IO, RenameResult]
    override def subscribeToOwnershipChanges(connection: EditorConnection): Stream[IO, OwnershipChangeResult] =
      Stream.raiseError[IO](new AssertionError("Unexpected ownership subscription"))
    override def select(connection: EditorConnection, revision: TargetRevision, target: EditingTarget): IO[SelectResult] =
      new AssertionError("Unexpected acquisition").raiseError[IO, SelectResult]
    override def release(connection: EditorConnection, revision: TargetRevision, grant: GrantId): IO[ReleaseResult] =
      new AssertionError("Unexpected target release").raiseError[IO, ReleaseResult]
    override def renewTarget(connection: EditorConnection, grant: GrantId): IO[RenewTargetResult] =
      new AssertionError("Unexpected renewal").raiseError[IO, RenewTargetResult]
    override def readTarget(connection: EditorConnection): IO[ReadTargetResult] =
      new AssertionError("Unexpected ownership read").raiseError[IO, ReadTargetResult]
