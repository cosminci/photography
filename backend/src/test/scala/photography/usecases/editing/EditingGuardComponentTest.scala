package photography.usecases.editing

import cats.effect.{Deferred, IO, Outcome, Ref}
import cats.effect.std.Mutex
import cats.effect.testkit.TestControl
import cats.Eq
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
  private given Eq[EditingTarget] = Eq.fromUniversalEquals
  private val album               = AlbumId(new UUID(0L, 1L))
  private val opening             = SpreadId(new UUID(0L, 3L))
  private val target              = EditingTarget.Spread(opening)
  private val connection          = EditorConnection(SessionId(new UUID(0L, 7L)), TabId(new UUID(0L, 8L)), ConnectionGeneration(new UUID(0L, 9L)))
  private val grant               = GrantId(new UUID(0L, 10L))
  private val chapter             = ChapterId(new UUID(0L, 11L))
  private val photo               = PhotoId(new UUID(0L, 12L))
  private val openingResult       = OpeningResult.Found(opening)
  Vector(target.some, EditingTarget.Cover(album).some, none[EditingTarget]).foreach { maybeTarget =>
    test(s"should resolve current caption target $maybeTarget and recheck authority before writing"):
      Mutex[IO].flatMap: mutex =>
        given Mutex[IO]             = mutex
        val connectionAuthorization = Ref.unsafe[IO, ConnectionAuthorizationResult](ConnectionAuthorizationResult.Authorized)
        val grantAuthorization      = Ref.unsafe[IO, AuthorizationResult](AuthorizationResult.Authorized)
        val currentTarget           = Ref.unsafe[IO, TargetResult](TargetResult.Found(maybeTarget))

        def authorizePlaced(requested: EditingTarget) =
          if maybeTarget.contains(requested) then grantAuthorization.get else unexpected[AuthorizationResult]

        val guard = buildGuard(
          connectionAuthorization = connectionAuthorization.get,
          targetAuthorization = authorizePlaced,
          affectedAuthorizations = Map(Affected(Set.empty, grant.some) -> grantAuthorization.get),
          photoTarget = currentTarget.get
        )
        val protection    = Protection.OwnPhotoSpread(chapter, photo)
        val rejectedWrite = guard.runAuthorized(connection, protection, grant.some)(unexpectedWrite)

        for
          writeResult              <- guard.runAuthorized(connection, protection, grant.some)(saveOnce("Placed caption"))
          _                        <- currentTarget.set(TargetResult.Found(maybeTarget = None))
          unplacedResult           <- guard.runAuthorized(connection, protection, grant.some)(saveOnce("Unplaced caption"))
          _                        <- currentTarget.set(TargetResult.Found(maybeTarget))
          _                        <- grantAuthorization.set(AuthorizationResult.Rejected(Failure.StaleGrant))
          staleGrantResult         <- rejectedWrite
          _                        <- currentTarget.set(TargetResult.PhotoNotFound)
          photoNotFoundResult      <- rejectedWrite
          _                        <- currentTarget.set(TargetResult.Failed)
          targetFailureResult      <- rejectedWrite
          _                        <- connectionAuthorization.set(ConnectionAuthorizationResult.Rejected(Failure.ObsoleteConnection))
          obsoleteConnectionResult <- rejectedWrite
        yield
          assertEquals(writeResult, Result.Completed("Placed caption"))
          assertEquals(unplacedResult, Result.Completed("Unplaced caption"))
          assertEquals(staleGrantResult, Result.Rejected[Unit](Failure.StaleGrant))
          assertEquals(photoNotFoundResult, Result.PhotoNotFound[Unit]())
          assertEquals(targetFailureResult, Result.Failed[Unit]())
          assertEquals(obsoleteConnectionResult, Result.Rejected[Unit](Failure.ObsoleteConnection))
  }

  test("should authorize a caption on an unplaced photo without a grant"):
    Mutex[IO].flatMap: mutex =>
      given Mutex[IO] = mutex

      val guard = buildGuard(
        affectedAuthorizations = Map(Affected(Set.empty, maybeGrant = None) -> AuthorizationResult.Authorized),
        photoTarget = TargetResult.Found(maybeTarget = None)
      )

      guard.runAuthorized(connection, Protection.OwnPhotoSpread(chapter, photo), maybeGrant = None)(saveOnce("Caption")).map: result =>
        assertEquals(result, Result.Completed("Caption"))

  Vector(none[ChapterId], chapter.some).foreach { maybeChapter =>
    test(s"should resolve only opening $maybeChapter and preserve missing, failed, stale and obsolete outcomes"):
      Mutex[IO].flatMap: mutex =>
        given Mutex[IO]             = mutex
        val protection              = maybeChapter.fold[Protection](Protection.OwnAlbumOpening(album))(Protection.OwnChapterOpening(album, _))
        val replacedOpening         = SpreadId(new UUID(0L, 4L))
        val connectionAuthorization = Ref.unsafe[IO, ConnectionAuthorizationResult](ConnectionAuthorizationResult.Authorized)
        val grantAuthorization      = Ref.unsafe[IO, AuthorizationResult](AuthorizationResult.Authorized)
        val currentOpening          = Ref.unsafe[IO, OpeningResult](openingResult)

        def authorizeOpening(target: EditingTarget) =
          currentOpening.get.flatMap {
            case OpeningResult.Found(id) if target === EditingTarget.Spread(id) => grantAuthorization.get
            case _                                                              => unexpected[AuthorizationResult]
          }
        val guard = buildGuard(
          connectionAuthorization = connectionAuthorization.get,
          targetAuthorization = authorizeOpening,
          openings = Map(maybeChapter -> currentOpening.get)
        )
        val rejectedWrite = guard.runAuthorized(connection, protection, grant.some)(unexpectedWrite)

        for
          initialResult         <- guard.runAuthorized(connection, protection, grant.some)(saveOnce("Opening saved"))
          _                     <- currentOpening.set(OpeningResult.Found(replacedOpening))
          _                     <- grantAuthorization.set(AuthorizationResult.Rejected(Failure.StaleGrant))
          replacedOpeningResult <- rejectedWrite
          _ <- currentOpening.set(maybeChapter.fold[OpeningResult](OpeningResult.AlbumNotFound)(_ => OpeningResult.ChapterNotFound))
          missingOpeningResult     <- rejectedWrite
          _                        <- currentOpening.set(OpeningResult.AlbumNotFound)
          absentAlbumResult        <- rejectedWrite
          _                        <- currentOpening.set(OpeningResult.Failed(AlbumCompositionRepository.Failure.Unavailable))
          failedOpeningResult      <- rejectedWrite
          _                        <- connectionAuthorization.set(ConnectionAuthorizationResult.Rejected(Failure.ObsoleteConnection))
          obsoleteConnectionResult <- rejectedWrite
        yield
          assertEquals(initialResult, Result.Completed("Opening saved"))
          assertEquals(replacedOpeningResult, Result.Rejected[Unit](Failure.StaleGrant))
          assertEquals(missingOpeningResult, maybeChapter.fold[Result[Unit]](Result.AlbumNotFound())(_ => Result.ChapterNotFound()))
          assertEquals(absentAlbumResult, Result.AlbumNotFound[Unit]())
          assertEquals(failedOpeningResult, Result.Failed[Unit]())
          assertEquals(obsoleteConnectionResult, Result.Rejected[Unit](Failure.ObsoleteConnection))
  }

  Vector(Protection.OwnAlbumOpening(album), Protection.OwnChapterOpening(album, chapter), Protection.OwnPhotoSpread(chapter, photo)).foreach {
    protection =>
      Vector(Failure.StaleSession, Failure.StaleGrant).foreach { failure =>
        test(s"should preserve $failure for $protection after a paused relationship read and keep coordination usable"):
          Mutex[IO].flatMap: mutex =>
            given Mutex[IO]   = mutex
            val authorization = Ref.unsafe[IO, AuthorizationResult](AuthorizationResult.Authorized)
            val entered       = Deferred.unsafe[IO, Unit]
            val finish        = Deferred.unsafe[IO, Unit]
            val pause         = entered.complete(()).void >> finish.get
            val guard         = buildGuard(
              targetAuthorization = authorization.get,
              openings = Map(None -> pause.as(openingResult), chapter.some -> pause.as(openingResult)),
              photoTarget = pause.as(TargetResult.Found(target.some))
            )

            for
              writing             <- guard.runAuthorized(connection, protection, grant.some)(unexpectedWrite).start
              _                   <- entered.get
              _                   <- authorization.set(AuthorizationResult.Rejected(failure))
              _                   <- finish.complete(())
              authorizationResult <- writing.joinWithNever
              _                   <- authorization.set(AuthorizationResult.Authorized)
              writeResult         <- guard.runAuthorized(connection, protection, grant.some)(saveOnce("Saved after authority returned"))
            yield
              assertEquals(authorizationResult, Result.Rejected[Unit](failure))
              assertEquals(writeResult, Result.Completed("Saved after authority returned"))
      }
  }

  test("should finish admitted writes across authority loss and cancellation while waiting coordination sees their result"):
    TestControl.executeEmbed:
      Mutex[IO].flatMap: mutex =>
        given Mutex[IO]                                                          = mutex
        val written                                                              = Ref.unsafe[IO, Int](0)
        def finishWrite(entered: Deferred[IO, Unit], finish: Deferred[IO, Unit]) =
          entered.complete(()).void >> finish.get >> written.update(_ + 1)

        (
          Deferred[IO, Unit],
          Deferred[IO, Unit],
          Deferred[IO, Unit],
          Deferred[IO, Int],
          Deferred[IO, Unit]
        ).flatMapN { (entered, finish, canceled, acquired, authorityLost) =>
          val authorization = entered.tryGet.flatMap {
            case None    => AuthorizationResult.Authorized.pure[IO]
            case Some(_) =>
              authorityLost.tryGet.flatMap {
                case Some(_) => AuthorizationResult.Rejected(Failure.StaleSession).pure[IO]
                case None    => new AssertionError("Authority checked before acquiring coordination").raiseError[IO, AuthorizationResult]
              }
          }
          val guard = buildGuard(targetAuthorization = authorization)
          val write = guard.runAuthorized(connection, Protection.OwnSpread(target), grant.some)(finishWrite(entered, finish))

          for
            writing       <- write.start
            _             <- entered.get
            waiter        <- write.start
            _             <- IO.sleep(1.second)
            _             <- waiter.cancel
            waiting       <- waiter.join
            queued        <- write.start
            canceling     <- (writing.cancel >> canceled.complete(())).start
            _             <- authorityLost.complete(())
            acquiring     <- mutex.lock.surround(written.get.flatMap(count => acquired.complete(count).void)).start
            _             <- IO.sleep(1.second)
            maybeCanceled <- canceled.tryGet
            maybeAcquired <- acquired.tryGet
            _             <- finish.complete(())
            _             <- canceling.joinWithNever
            writeResult   <- writing.joinWithNever
            queuedResult  <- queued.joinWithNever
            _             <- acquiring.joinWithNever
            observed      <- acquired.get
          yield
            assertEquals(maybeCanceled, none[Unit])
            assertEquals(maybeAcquired, none[Int])
            assertEquals(writeResult, Result.Completed(()))
            assertEquals(queuedResult, Result.Rejected[Unit](Failure.StaleSession))
            waiting match
              case Outcome.Canceled() => ()
              case other              => fail(s"Expected canceled waiter, obtained $other")
            assertEquals(observed, 1)
        }

  test("should keep relationship acquisition, admission and persistence in one interval before waiting coordination"):
    TestControl.executeEmbed:
      Mutex[IO].flatMap: mutex =>
        given Mutex[IO] = mutex
        val written     = Ref.unsafe[IO, Int](0)
        (
          Deferred[IO, Unit],
          Deferred[IO, Unit],
          Deferred[IO, Int]
        ).flatMapN { (entered, finish, acquired) =>
          val guard = buildGuard(
            targetAuthorization = AuthorizationResult.Authorized,
            openings = Map(None -> (entered.complete(()).void >> finish.get.as(openingResult)))
          )

          for
            writing               <- guard.runAuthorized(connection, Protection.OwnAlbumOpening(album), grant.some)(written.update(_ + 1)).start
            _                     <- entered.get
            acquiring             <- mutex.lock.surround(written.get.flatMap(count => acquired.complete(count).void)).start
            _                     <- IO.sleep(1.second)
            maybeEarlyAcquisition <- acquired.tryGet
            _                     <- finish.complete(())
            writeResult           <- writing.joinWithNever
            _                     <- acquiring.joinWithNever
            observed              <- acquired.get
          yield
            assertEquals(maybeEarlyAcquisition, none[Int])
            assertEquals(writeResult, Result.Completed(()))
            assertEquals(observed, 1)
        }

  Vector(target, EditingTarget.Cover(album)).foreach { destination =>
    test(s"should forward direct and shared $destination proof and preserve the authority's decisions"):
      Mutex[IO].flatMap: mutex =>
        given Mutex[IO] = mutex
        val written     = Ref.unsafe[IO, Int](0)
        Ref.of[IO, AuthorizationResult](AuthorizationResult.Authorized).flatMap: authorization =>
          def authorizeDirect(requested: EditingTarget) =
            if requested === destination then authorization.get else unexpected[AuthorizationResult]

          val grantGuard = buildGuard(
            targetAuthorization = authorizeDirect,
            affectedAuthorizations = Map(Affected(Set(destination), grant.some) -> authorization.get)
          )
          val unlockedGuard = buildGuard(affectedAuthorizations = Map(Affected(Set(destination), maybeGrant = None) -> authorization.get))
          val mutation      = written.update(_ + 1)

          for
            unownedTargetResult <- grantGuard.runAuthorized(connection, Protection.OwnSpread(destination), maybeGrant = None)(mutation)
            ownedTargetResult   <- grantGuard.runAuthorized(connection, Protection.OwnSpread(destination), grant.some)(mutation)
            sharedResult        <- grantGuard.runAuthorized(connection, Protection.ChangeSpreads(Set(destination)), grant.some)(mutation)
            unlockedResult      <- unlockedGuard.runAuthorized(connection, Protection.ChangeSpreads(Set(destination)), maybeGrant = None)(mutation)
            _                   <- authorization.set(AuthorizationResult.Rejected(Failure.StaleGrant))
            staleGrantResult    <- grantGuard.runAuthorized(connection, Protection.OwnSpread(destination), grant.some)(mutation)
            _                   <- authorization.set(AuthorizationResult.Blocked(destination, EditorId(new UUID(0L, 6L)), "Other"))
            blockedResult       <- unlockedGuard.runAuthorized(connection, Protection.ChangeSpreads(Set(destination)), maybeGrant = None)(mutation)
            count               <- written.get
          yield
            assertEquals(unownedTargetResult, Result.Rejected[Unit](Failure.StaleGrant))
            assertEquals(blockedResult, Result.Blocked[Unit](EditorId(new UUID(0L, 6L)), "Other"))
            assertEquals(ownedTargetResult, Result.Completed(()))
            assertEquals(sharedResult, Result.Completed(()))
            assertEquals(unlockedResult, Result.Completed(()))
            assertEquals(staleGrantResult, Result.Rejected[Unit](Failure.StaleGrant))
            assertEquals(count, 3)
  }

  test("should allow independent shared writes and release coordination after application failure"):
    Mutex[IO].flatMap: mutex =>
      given Mutex[IO] = mutex
      val written     = Ref.unsafe[IO, Int](0)
      Ref.of[IO, ConnectionAuthorizationResult](ConnectionAuthorizationResult.Authorized).flatMap: connected =>
        val affected = Affected(Set(target), maybeGrant = None)
        val allowed  = AuthorizationResult.Authorized
        val guard    = buildGuard(connectionAuthorization = connected.get, affectedAuthorizations = Map(affected -> allowed))
        val cause    = new IllegalStateException("Persistence failed")
        val spreads  = Protection.ChangeSpreads(Set(target))
        val write    = written.update(_ + 1)

        for
          failedWriteResult        <- guard.runAuthorized(connection, spreads, maybeGrant = None)(cause.raiseError[IO, Unit]).attempt
          spreadWriteResult        <- guard.runAuthorized(connection, spreads, maybeGrant = None)(write)
          independentWriteResult   <- guard.runAuthorized(connection, Protection.ActiveTab, maybeGrant = None)(write)
          _                        <- connected.set(ConnectionAuthorizationResult.Rejected(Failure.ObsoleteConnection))
          obsoleteConnectionResult <- guard.runAuthorized(connection, Protection.ActiveTab, maybeGrant = None)(write)
          count                    <- written.get
        yield
          assertEquals(failedWriteResult, cause.asLeft[Result[Unit]])
          assertEquals(spreadWriteResult, Result.Completed(()))
          assertEquals(independentWriteResult, Result.Completed(()))
          assertEquals(obsoleteConnectionResult, Result.Rejected[Unit](Failure.ObsoleteConnection))
          assertEquals(count, 2)

  private def unexpected[A]: IO[A] = new AssertionError("Unexpected dependency request").raiseError[IO, A]

  private def unexpectedWrite = new AssertionError("Rejected write executed").raiseError[IO, Unit]

  private def saveOnce(value: String) =
    val saved = Deferred.unsafe[IO, Unit]
    saved.complete(()).flatMap: firstSave =>
      if firstSave then value.pure[IO] else new AssertionError("Admitted write executed twice").raiseError[IO, String]

  final private case class Affected(targets: Set[EditingTarget], maybeGrant: Option[GrantId])

  private def buildGuard(
      connectionAuthorization: ConnectionAuthorizationResult | IO[ConnectionAuthorizationResult] = ConnectionAuthorizationResult.Authorized,
      targetAuthorization: AuthorizationResult | IO[AuthorizationResult] | (EditingTarget => IO[AuthorizationResult]) =
        unexpected[AuthorizationResult],
      openings: Map[Option[ChapterId], OpeningResult | IO[OpeningResult]] = Map.empty,
      photoTarget: TargetResult | IO[TargetResult] = unexpected,
      affectedAuthorizations: Map[Affected, AuthorizationResult | IO[AuthorizationResult]] = Map.empty
  )(using Mutex[IO]) =
    val membership = new AlbumCompositionRepository.MembershipReader[IO]:
      override def readComposition(album: AlbumId): IO[CompositionResult] =
        new AssertionError("Unexpected whole-album membership acquisition").raiseError[IO, CompositionResult]
      override def readOpening(id: AlbumId, maybeChapter: Option[ChapterId]): IO[OpeningResult] =
        if id.value === album.value then
          openings.getOrElse(maybeChapter, unexpected[OpeningResult]) match
            case value: OpeningResult      => value.pure[IO]
            case effect: IO[OpeningResult] => effect
        else unexpected
    val targets = new PhotoPlacementRepository.TargetReader[IO]:
      override def findTarget(owner: ChapterId, id: PhotoId): IO[TargetResult] =
        if owner.value === chapter.value && id.value === photo.value then
          photoTarget match
            case value: TargetResult      => value.pure[IO]
            case effect: IO[TargetResult] => effect
        else unexpected
    val sessions = new EditorSessionManager[IO]:
      override def authorizeConnection(editor: EditorConnection): IO[ConnectionAuthorizationResult] =
        if matchesConnection(editor) then
          connectionAuthorization match
            case value: ConnectionAuthorizationResult      => value.pure[IO]
            case effect: IO[ConnectionAuthorizationResult] => effect
        else unexpected
      override def authorizeTarget(editor: EditorConnection, target: EditingTarget, requested: GrantId): IO[AuthorizationResult] =
        if matchesConnection(editor) && requested.value === grant.value then
          targetAuthorization match
            case result: AuthorizationResult                         => result.pure[IO]
            case result: IO[AuthorizationResult]                     => result
            case respond: (EditingTarget => IO[AuthorizationResult]) => respond(target)
        else unexpected
      override def authorizeAffected(editor: EditorConnection, targets: Set[EditingTarget], maybeGrant: Option[GrantId]): IO[AuthorizationResult] =
        if matchesConnection(editor) && maybeGrant.forall(_.value === grant.value) then
          affectedAuthorizations.getOrElse(Affected(targets, maybeGrant), unexpected[AuthorizationResult]) match
            case value: AuthorizationResult      => value.pure[IO]
            case effect: IO[AuthorizationResult] => effect
        else unexpected
      override def register(owner: EditorId, alias: EditorAlias, maybeSession: Option[SessionId]): IO[RegisterResult] = unexpected
      override def bind(session: SessionId, tab: TabId): IO[BindResult]                                               = unexpected
      override def unbind(connection: EditorConnection): IO[UnbindResult]                                             = unexpected
      override def recordHeartbeat(connection: EditorConnection): IO[HeartbeatResult]                                 = unexpected
      override def read(connection: EditorConnection): IO[ReadResult]                                                 = unexpected
      override def rename(connection: EditorConnection, alias: EditorAlias): IO[RenameResult]                         = unexpected
      override def subscribeToOwnershipChanges(connection: EditorConnection): Stream[IO, OwnershipChangeResult]       =
        Stream.eval(unexpected[OwnershipChangeResult])
      override def select(connection: EditorConnection, revision: TargetRevision, target: EditingTarget): IO[SelectResult] = unexpected
      override def release(connection: EditorConnection, revision: TargetRevision, grant: GrantId): IO[ReleaseResult]      = unexpected
      override def renewTarget(connection: EditorConnection, grant: GrantId): IO[RenewTargetResult]                        = unexpected
      override def readTarget(connection: EditorConnection): IO[ReadTargetResult]                                          = unexpected
    EditingGuard.make(sessions, membership, targets)

  private def matchesConnection(editor: EditorConnection) =
    editor.session.value === connection.session.value && editor.tab.value === connection.tab.value &&
      editor.generation.value === connection.generation.value
