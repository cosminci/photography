package photography.usecases.editing

import cats.effect.{Deferred, IO, Outcome}
import cats.effect.std.{Mutex, Queue}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import io.github.iltotore.iron.*
import munit.CatsEffectSuite
import photography.capabilities.IdGenerator
import photography.domain.editing.*
import photography.domain.album.AlbumId
import photography.domain.layout.SpreadId
import photography.usecases.editing.EditorSessionManager.*

import java.util.UUID
import scala.concurrent.duration.*

final class EditorSessionManagerComponentTest extends CatsEffectSuite:
  private val owner              = EditorId(new UUID(0L, 1L))
  private val tab                = TabId(new UUID(0L, 2L))
  private val duplicate          = TabId(new UUID(0L, 3L))
  private val alias: EditorAlias = "Cosmin"
  private val target             = EditingTarget.Spread(SpreadId(new UUID(0L, 10L)))
  private val cover              = EditingTarget.Cover(AlbumId(new UUID(0L, 11L)))
  private val otherOwner         = EditorId(new UUID(0L, 4L))

  Vector("release", "switch", "expiry", "rename").foreach { transition =>
    test(s"should notify waiting browsers of acquisition and $transition through the ownership stream"):
      TestControl.executeEmbed {
        val target = EditingTarget.Spread(SpreadId(new UUID(0L, 10L)))
        def changeOwnership(manager: EditorSessionManager[IO], writer: EditorConnection, viewer: EditorConnection, lock: EditingLock) =
          transition match
            case "release" => manager.release(writer, TargetRevision.initial.next, lock.grant).void
            case "rename"  => manager.rename(writer, alias = "Nasty rabbit").void
            case "switch"  =>
              manager.select(writer, TargetRevision.initial.next, EditingTarget.Cover(AlbumId(new UUID(0L, 11L)))).void
            case _ =>
              IO.defer(manager.recordHeartbeat(writer)).delayBy(20.seconds) >> manager.recordHeartbeat(viewer) >> IO.sleep(10.seconds)

        def observeTransition(
            manager: EditorSessionManager[IO],
            writer: EditorConnection,
            viewer: EditorConnection,
            events: Queue[IO, OwnershipChangeResult]
        ) =
          manager.subscribeToOwnershipChanges(viewer).evalMap(events.offer).compile.drain.background.use: _ =>
            for
              initial  <- events.take
              lock     <- manager.select(writer, TargetRevision.initial, target).flatMap(requireLock)
              acquired <- events.take
              _        <- changeOwnership(manager, writer, viewer, lock)
              changed  <- events.take
            yield Vector(initial, acquired, changed)

        for
          mutex    <- Mutex[IO]
          manager  <- buildEditorSessionManager()(using mutex)
          writer   <- registerConnection(manager, owner, tab)
          viewer   <- registerConnection(manager, EditorId(new UUID(0L, 4L)), duplicate)
          events   <- Queue.unbounded[IO, OwnershipChangeResult]
          observed <- observeTransition(manager, writer, viewer, events)
        yield assertEquals(observed, Vector.fill(3)(OwnershipChangeResult.Changed))
      }
  }

  test("should close an obsolete ownership subscription without affecting its successor binding"):
    def observeReplacement(manager: EditorSessionManager[IO], connection: EditorConnection, events: Queue[IO, OwnershipChangeResult]) =
      manager.subscribeToOwnershipChanges(connection).evalMap(events.offer).compile.drain.background.use: _ =>
        for
          initial     <- events.take
          replacement <- manager.bind(connection.session, tab).flatMap(requireConnection)
          lost        <- events.take
          alive       <- manager.authorizeConnection(replacement)
        yield (Vector(initial, lost), alive)

    for
      mutex      <- Mutex[IO]
      manager    <- buildEditorSessionManager()(using mutex)
      connection <- registerConnection(manager, owner, tab)
      events     <- Queue.unbounded[IO, OwnershipChangeResult]
      observed   <- observeReplacement(manager, connection, events)
    yield
      val (notifications, authorization) = observed
      assertEquals(notifications, Vector(OwnershipChangeResult.Changed, OwnershipChangeResult.Rejected(Failure.ObsoleteConnection)))
      assertEquals(authorization, ConnectionAuthorizationResult.Authorized)

  test("should require a nonblank identification alias"):
    assert(" \t\n".refineEither[EditorAliasConstraint].isLeft)
    assertEquals("Cosmin".refineEither[EditorAliasConstraint], alias.asRight[String])

  test("should rename only the live exact connection without renewing leases or replacing its grant"):
    TestControl.executeEmbed {
      val target = EditingTarget.Spread(SpreadId(new UUID(0L, 10L)))
      for
        mutex      <- Mutex[IO]
        manager    <- buildEditorSessionManager()(using mutex)
        connection <- registerConnection(manager, owner, tab)
        before     <- manager.read(connection)
        lock       <- manager.select(connection, TargetRevision.initial, target).flatMap(requireLock)
        _          <- IO.sleep(10.seconds)
        renamed    <- manager.rename(connection, alias = "Nasty rabbit")
        current    <- manager.read(connection)
        grant      <- manager.readTarget(connection)
        successor  <- manager.bind(connection.session, tab).flatMap(requireConnection)
        obsolete   <- manager.rename(connection, alias = "Old name")
        _          <- IO.sleep(20.seconds)
        expired    <- manager.rename(successor, alias = "Too late")
      yield
        val expectedSession = before match
          case ReadResult.Current(session) => session.copy(alias = "Nasty rabbit", targetRevision = TargetRevision.initial.next)
          case _                           => fail("Missing session")
        assertEquals(renamed, RenameResult.Renamed(expectedSession))
        assertEquals(current, ReadResult.Current(expectedSession))
        assertEquals(grant, ReadTargetResult.Current(TargetRevision.initial.next, lock.some))
        assertEquals(obsolete, RenameResult.Rejected(Failure.ObsoleteConnection))
        assertEquals(expired, RenameResult.Rejected(Failure.StaleSession))
    }

  test("should resume only with the live private credential without extending its deadline"):
    TestControl.executeEmbed {
      val wrong = SessionId(new UUID(0L, 99L))

      for
        mutex      <- Mutex[IO]
        manager    <- buildEditorSessionManager()(using mutex)
        registered <- manager.register(owner, alias, maybeSession = None)
        session    <- requireSession(registered)
        _          <- IO.sleep(20.seconds)
        denied     <- manager.register(owner, alias, maybeSession = None)
        mismatched <- manager.register(owner, alias, maybeSession = wrong.some)
        resumed    <- manager.register(owner, alias, maybeSession = session.id.some)
        _          <- IO.sleep(10.seconds)
        expired    <- manager.bind(session.id, tab)
      yield
        assertEquals(denied, RegisterResult.CredentialRequired)
        assertEquals(mismatched, RegisterResult.CredentialRequired)
        assertEquals(resumed, RegisterResult.Ready(session))
        assertEquals(expired, BindResult.StaleSession)
    }

  test("should block a different tab without exposing private session credentials"):
    for
      mutex      <- Mutex[IO]
      manager    <- buildEditorSessionManager()(using mutex)
      registered <- manager.register(owner, alias, maybeSession = None)
      session    <- requireSession(registered)
      active     <- manager.bind(session.id, tab).flatMap(requireConnection)
      blocked    <- manager.bind(session.id, duplicate)
    yield
      assertEquals(active, EditorConnection(session.id, tab, active.generation))
      assertEquals(blocked, BindResult.Blocked(owner, alias))

  test("should fence old requests and finalizers when the same document reconnects"):
    TestControl.executeEmbed {
      for
        mutex           <- Mutex[IO]
        manager         <- buildEditorSessionManager()(using mutex)
        registered      <- manager.register(owner, alias, maybeSession = None)
        session         <- requireSession(registered)
        first           <- manager.bind(session.id, tab).flatMap(requireConnection)
        _               <- IO.sleep(20.seconds)
        second          <- manager.bind(session.id, tab).flatMap(requireConnection)
        oldHeartbeat    <- manager.recordHeartbeat(first)
        oldCleanup      <- manager.unbind(first)
        duplicateResult <- manager.bind(session.id, duplicate)
        current         <- manager.read(second)
        _               <- IO.sleep(10.seconds)
        expired         <- manager.recordHeartbeat(second)
      yield
        assertNotEquals(first.generation.value, second.generation.value)
        assertEquals(oldHeartbeat, HeartbeatResult.Rejected(Failure.ObsoleteConnection))
        assertEquals(oldCleanup, UnbindResult.Rejected(Failure.ObsoleteConnection))
        assertEquals(duplicateResult, BindResult.Blocked(owner, alias))
        assertEquals(current, ReadResult.Current(session.copy(maybeConnection = second.some)))
        assertEquals(expired, HeartbeatResult.Rejected(Failure.StaleSession))
    }

  test("should release only the tab binding and allow reload to resume the live session"):
    TestControl.executeEmbed {
      for
        mutex      <- Mutex[IO]
        manager    <- buildEditorSessionManager()(using mutex)
        registered <- manager.register(owner, alias, maybeSession = None)
        session    <- requireSession(registered)
        connection <- manager.bind(session.id, tab).flatMap(requireConnection)
        _          <- IO.sleep(20.seconds)
        released   <- manager.unbind(connection)
        resumed    <- manager.register(owner, alias, maybeSession = session.id.some)
        _          <- IO.sleep(5.seconds)
        reloaded   <- manager.bind(session.id, duplicate).flatMap(requireConnection)
        current    <- manager.read(reloaded)
        old        <- manager.recordHeartbeat(connection)
        _          <- IO.sleep(5.seconds)
        expired    <- manager.recordHeartbeat(reloaded)
      yield
        assertEquals(released, UnbindResult.Released)
        assertEquals(resumed, RegisterResult.Ready(session.copy(maybeConnection = None)))
        assertEquals(current, ReadResult.Current(session.copy(maybeConnection = reloaded.some)))
        assertEquals(old, HeartbeatResult.Rejected(Failure.ObsoleteConnection))
        assertEquals(expired, HeartbeatResult.Rejected(Failure.StaleSession))
    }

  Vector(29.seconds, 30.seconds).foreach { elapsed =>
    test(s"should enforce the session expiry boundary at $elapsed"):
      TestControl.executeEmbed {
        for
          mutex      <- Mutex[IO]
          manager    <- buildEditorSessionManager()(using mutex)
          registered <- manager.register(owner, alias, maybeSession = None)
          session    <- requireSession(registered)
          connection <- manager.bind(session.id, tab).flatMap(requireConnection)
          _          <- IO.sleep(elapsed)
          result     <- manager.recordHeartbeat(connection)
        yield
          if elapsed < 30.seconds then
            val renewed = session.copy(lastHeartbeat = elapsed, expiresAt = elapsed + 30.seconds, maybeConnection = connection.some)
            assertEquals(result, HeartbeatResult.Alive(renewed))
          else assertEquals(result, HeartbeatResult.Rejected(Failure.StaleSession))
      }
  }

  test("should extend only accepted heartbeats and reject old credentials after expiry"):
    TestControl.executeEmbed {
      for
        mutex       <- Mutex[IO]
        manager     <- buildEditorSessionManager()(using mutex)
        registered  <- manager.register(owner, alias, maybeSession = None)
        session     <- requireSession(registered)
        connection  <- manager.bind(session.id, tab).flatMap(requireConnection)
        _           <- IO.sleep(20.seconds)
        renewed     <- manager.recordHeartbeat(connection)
        _           <- IO.sleep(20.seconds)
        alive       <- manager.read(connection)
        _           <- IO.sleep(10.seconds)
        expired     <- manager.recordHeartbeat(connection)
        replacement <- manager.register(owner, alias, maybeSession = session.id.some).flatMap(requireSession)
        oldCleanup  <- manager.unbind(connection)
      yield
        val expected = session.copy(lastHeartbeat = 20.seconds, expiresAt = 50.seconds, maybeConnection = connection.some)
        assertEquals(renewed, HeartbeatResult.Alive(expected))
        assertEquals(alive, ReadResult.Current(expected))
        assertEquals(expired, HeartbeatResult.Rejected(Failure.StaleSession))
        assertNotEquals(replacement.id, session.id)
        assertEquals(oldCleanup, UnbindResult.Rejected(Failure.StaleSession))
    }

  test("should reject every previous credential after a new authority instance starts"):
    for
      mutex        <- Mutex[IO]
      manager      <- buildEditorSessionManager()(using mutex)
      registered   <- manager.register(owner, alias, maybeSession = None)
      session      <- requireSession(registered)
      connection   <- manager.bind(session.id, tab).flatMap(requireConnection)
      restartMutex <- Mutex[IO]
      restarted    <- buildEditorSessionManager()(using restartMutex)
      oldRead      <- restarted.read(connection)
      oldBind      <- restarted.bind(session.id, tab)
      replacement  <- restarted.register(owner, alias, maybeSession = session.id.some).flatMap(requireSession)
    yield
      assertEquals(oldRead, ReadResult.Rejected(Failure.StaleSession))
      assertEquals(oldBind, BindResult.StaleSession)
      assertNotEquals(replacement.id, session.id)
      assertEquals(replacement.owner, owner)
      assertEquals(replacement.alias, alias)

  test("should admit exactly one document when duplicate tabs bind concurrently"):
    for
      mutex      <- Mutex[IO]
      manager    <- buildEditorSessionManager()(using mutex)
      registered <- manager.register(owner, alias, maybeSession = None)
      session    <- requireSession(registered)
      results    <- List(tab, duplicate).parTraverse(manager.bind(session.id, _))
    yield
      val active  = results.collect { case BindResult.Active(connection) => connection }
      val blocked = results.collect { case result @ BindResult.Blocked(_, _) => result }
      assertEquals(active.map(_.session), List(session.id))
      assertEquals(blocked, List(BindResult.Blocked(owner, alias)))

  test("should create one session when registrations for the same browser race"):
    for
      mutex   <- Mutex[IO]
      manager <- buildEditorSessionManager()(using mutex)
      results <- List.fill(2)(manager.register(owner, alias, maybeSession = None)).parSequence
    yield
      val sessions = results.collect { case RegisterResult.Ready(session) => session }
      val rejected = results.collect { case RegisterResult.CredentialRequired => RegisterResult.CredentialRequired }
      assertEquals(sessions.map(_.owner), List(owner))
      assertEquals(rejected, List(RegisterResult.CredentialRequired))

  test("should allow distinct browsers to use the same display alias"):
    val other = EditorId(new UUID(0L, 4L))

    for
      mutex   <- Mutex[IO]
      manager <- buildEditorSessionManager()(using mutex)
      first   <- manager.register(owner, alias, maybeSession = None).flatMap(requireSession)
      second  <- manager.register(other, alias, maybeSession = None).flatMap(requireSession)
    yield
      assertNotEquals(first.id, second.id)
      assertEquals(List(first.owner, second.owner), List(owner, other))
      assertEquals(List(first.alias, second.alias), List(alias, alias))

  test("should not revive an expired session through binding or release retries"):
    TestControl.executeEmbed {
      for
        mutex        <- Mutex[IO]
        manager      <- buildEditorSessionManager()(using mutex)
        registered   <- manager.register(owner, alias, maybeSession = None)
        session      <- requireSession(registered)
        connection   <- manager.bind(session.id, tab).flatMap(requireConnection)
        _            <- IO.sleep(30.seconds)
        staleBind    <- manager.bind(session.id, tab)
        staleRelease <- manager.unbind(connection)
        staleRead    <- manager.read(connection)
      yield
        assertEquals(staleBind, BindResult.StaleSession)
        assertEquals(staleRelease, UnbindResult.Rejected(Failure.StaleSession))
        assertEquals(staleRead, ReadResult.Rejected(Failure.StaleSession))
    }

  test("should cancel a waiting tab admission without changing authority or stranding the shared mutex"):
    TestControl.executeEmbed {
      def cancelWaitingAdmission(mutex: Mutex[IO], submitted: Deferred[IO, Unit], manager: EditorSessionManager[IO], session: EditorSession) =
        mutex.lock.use: _ =>
          for
            pending <- (submitted.complete(()).void *> manager.bind(session.id, tab)).start
            _       <- submitted.get
            _       <- IO.cede
            _       <- pending.cancel
            outcome <- pending.join
          yield outcome

      for
        mutex      <- Mutex[IO]
        submitted  <- Deferred[IO, Unit]
        manager    <- buildEditorSessionManager()(using mutex)
        registered <- manager.register(owner, alias, maybeSession = None)
        session    <- requireSession(registered)
        canceled   <- cancelWaitingAdmission(mutex, submitted, manager, session)
        retained   <- manager.register(owner, alias, maybeSession = session.id.some)
        accepted   <- manager.bind(session.id, duplicate).flatMap(requireConnection)
        current    <- manager.read(accepted)
      yield
        assertEquals(canceled, Outcome.Canceled[IO, Throwable, BindResult]())
        assertEquals(retained, RegisterResult.Ready(session))
        assertEquals(current, ReadResult.Current(session.copy(maybeConnection = accepted.some)))
    }

  test("should release shared coordination when connection identity generation is canceled"):
    TestControl.executeEmbed {
      val sessionId           = new UUID(0L, 101L)
      val successorGeneration = new UUID(0L, 102L)
      for
        mutex         <- Mutex[IO]
        bindingPaused <- Deferred[IO, Unit]
        generatedIds  <- Queue.unbounded[IO, IO[UUID]]
        _             <- generatedIds.offer(sessionId.pure[IO])
        _             <- generatedIds.offer(bindingPaused.complete(()) *> IO.never[UUID])
        _             <- generatedIds.offer(successorGeneration.pure[IO])
        manager       <- buildEditorSessionManager(generatedIds.take.flatten)(using mutex)
        registered    <- manager.register(owner, alias, maybeSession = None)
        session       <- requireSession(registered)
        pending       <- manager.bind(session.id, tab).start
        _             <- bindingPaused.get
        _             <- pending.cancel
        canceled      <- pending.join
        _             <- mutex.lock.use(_ => IO.unit)
        retained      <- manager.register(owner, alias, maybeSession = session.id.some)
        accepted      <- manager.bind(session.id, duplicate).flatMap(requireConnection)
        current       <- manager.read(accepted)
      yield
        val expected = EditorConnection(session.id, duplicate, ConnectionGeneration(successorGeneration))
        assertEquals(canceled, Outcome.Canceled[IO, Throwable, BindResult]())
        assertEquals(retained, RegisterResult.Ready(session))
        assertEquals(accepted, expected)
        assertEquals(current, ReadResult.Current(session.copy(maybeConnection = expected.some)))
    }

  test("should retain unbound authority and release coordination when identity generation fails"):
    TestControl.executeEmbed {
      val unavailable         = new RuntimeException("Identity generation unavailable")
      val sessionId           = new UUID(0L, 103L)
      val successorGeneration = new UUID(0L, 104L)
      for
        mutex         <- Mutex[IO]
        generatedIds  <- Queue.unbounded[IO, IO[UUID]]
        _             <- generatedIds.offer(sessionId.pure[IO])
        _             <- generatedIds.offer(unavailable.raiseError[IO, UUID])
        _             <- generatedIds.offer(successorGeneration.pure[IO])
        manager       <- buildEditorSessionManager(generatedIds.take.flatten)(using mutex)
        registered    <- manager.register(owner, alias, maybeSession = None)
        session       <- requireSession(registered)
        bindingResult <- manager.bind(session.id, tab).attempt
        _             <- mutex.lock.use(_ => IO.unit)
        retained      <- manager.register(owner, alias, maybeSession = session.id.some)
        successor     <- manager.bind(session.id, duplicate).flatMap(requireConnection)
      yield
        assertEquals(bindingResult, unavailable.asLeft[BindResult])
        assertEquals(retained, RegisterResult.Ready(session))
        assertEquals(successor, EditorConnection(session.id, duplicate, ConnectionGeneration(successorGeneration)))
    }

  test("should sample heartbeat admission time after shared coordination crosses the expiry boundary"):
    TestControl.executeEmbed {
      def queueHeartbeatAcrossExpiry(
          mutex: Mutex[IO],
          submitted: Deferred[IO, Unit],
          manager: EditorSessionManager[IO],
          connection: EditorConnection
      ) =
        mutex.lock.use: _ =>
          for
            waiting <- (submitted.complete(()).void *> manager.recordHeartbeat(connection)).start
            _       <- submitted.get
            _       <- IO.cede
            _       <- IO.sleep(10.seconds)
          yield waiting

      for
        mutex      <- Mutex[IO]
        submitted  <- Deferred[IO, Unit]
        manager    <- buildEditorSessionManager()(using mutex)
        registered <- manager.register(owner, alias, maybeSession = None)
        session    <- requireSession(registered)
        connection <- manager.bind(session.id, tab).flatMap(requireConnection)
        _          <- IO.sleep(20.seconds)
        pending    <- queueHeartbeatAcrossExpiry(mutex, submitted, manager, connection)
        result     <- pending.joinWithNever
        read       <- manager.read(connection)
      yield
        assertEquals(result, HeartbeatResult.Rejected(Failure.StaleSession))
        assertEquals(read, ReadResult.Rejected(Failure.StaleSession))
    }

  test("should reconcile a lost reconnect acknowledgement before replacing its generation"):
    val lostAcknowledgement = new RuntimeException("Binding acknowledgement lost")

    for
      mutex               <- Mutex[IO]
      manager             <- buildEditorSessionManager()(using mutex)
      registered          <- manager.register(owner, alias, maybeSession = None)
      session             <- requireSession(registered)
      first               <- manager.bind(session.id, tab).flatMap(requireConnection)
      uncertainBindResult <- (manager.bind(session.id, tab) *> lostAcknowledgement.raiseError[IO, BindResult]).attempt
      recovered           <- manager.register(owner, alias, maybeSession = session.id.some).flatMap(requireSession)
      lost <- recovered.maybeConnection.fold(new AssertionError("Expected retained binding").raiseError[IO, EditorConnection])(_.pure[IO])
      retainedReadResult  <- manager.read(lost)
      duplicateBindResult <- manager.bind(session.id, duplicate)
      successor           <- manager.bind(session.id, tab).flatMap(requireConnection)
      oldCleanup          <- manager.unbind(first)
      lostCleanup         <- manager.unbind(lost)
      successorReadResult <- manager.read(successor)
    yield
      assertEquals(uncertainBindResult, lostAcknowledgement.asLeft[BindResult])
      assertNotEquals(lost.generation, first.generation)
      assertNotEquals(successor.generation, lost.generation)
      assertEquals(retainedReadResult, ReadResult.Current(session.copy(maybeConnection = lost.some)))
      assertEquals(duplicateBindResult, BindResult.Blocked(owner, alias))
      assertEquals(oldCleanup, UnbindResult.Rejected(Failure.ObsoleteConnection))
      assertEquals(lostCleanup, UnbindResult.Rejected(Failure.ObsoleteConnection))
      assertEquals(successorReadResult, ReadResult.Current(session.copy(maybeConnection = successor.some)))

  test("should reconcile lost release knowledge without replaying release against a new binding"):
    val lostAcknowledgement = new RuntimeException("Release acknowledgement lost")

    for
      mutex                 <- Mutex[IO]
      manager               <- buildEditorSessionManager()(using mutex)
      registered            <- manager.register(owner, alias, maybeSession = None)
      session               <- requireSession(registered)
      connection            <- manager.bind(session.id, tab).flatMap(requireConnection)
      uncertainUnbindResult <- (manager.unbind(connection) *> lostAcknowledgement.raiseError[IO, UnbindResult]).attempt
      recovered             <- manager.register(owner, alias, maybeSession = session.id.some)
      reloaded              <- manager.bind(session.id, duplicate).flatMap(requireConnection)
      lateRelease           <- manager.unbind(connection)
      current               <- manager.read(reloaded)
    yield
      assertEquals(uncertainUnbindResult, lostAcknowledgement.asLeft[UnbindResult])
      assertEquals(recovered, RegisterResult.Ready(session.copy(maybeConnection = None)))
      assertEquals(lateRelease, UnbindResult.Rejected(Failure.ObsoleteConnection))
      assertEquals(current, ReadResult.Current(session.copy(maybeConnection = reloaded.some)))

  Vector(
    EditingTarget.Spread(SpreadId(new UUID(0L, 10L))),
    EditingTarget.Cover(AlbumId(new UUID(0L, 11L)))
  ).foreach { target =>
    test(s"should grant exactly one owner of $target and expose only public contender facts"):
      TestControl.executeEmbed {
        val otherOwner                                                                                               = EditorId(new UUID(0L, 4L))
        val otherAlias: EditorAlias                                                                                  = "Alice"
        def selectConcurrently(manager: EditorSessionManager[IO], first: EditorConnection, second: EditorConnection) =
          val firstSelection  = manager.select(first, TargetRevision.initial, target)
          val secondSelection = manager.select(second, TargetRevision.initial, target)
          (firstSelection, secondSelection).parTupled

        for
          mutex         <- Mutex[IO]
          manager       <- buildEditorSessionManager()(using mutex)
          first         <- registerConnection(manager, owner, tab)
          secondSession <- manager.register(otherOwner, otherAlias, maybeSession = None).flatMap(requireSession)
          second        <- manager.bind(secondSession.id, duplicate).flatMap(requireConnection)
          results       <- selectConcurrently(manager, first, second)
          firstState    <- manager.readTarget(first)
          secondState   <- manager.readTarget(second)
        yield
          val revision = TargetRevision.initial.next
          results match
            case (SelectResult.Owned(lock, _), _) =>
              val expectedLock    = EditingLock(target, first.session, lock.grant, 30.seconds)
              val expectedResults = (SelectResult.Owned(expectedLock, revision), SelectResult.Blocked(owner, alias, 30.seconds, revision))
              assertEquals(results, expectedResults)
              assertEquals(firstState, ReadTargetResult.Current(revision, expectedLock.some))
              assertEquals(secondState, ReadTargetResult.Current(revision, maybeLock = None))
            case (_, SelectResult.Owned(lock, _)) =>
              val expectedLock    = EditingLock(target, second.session, lock.grant, 30.seconds)
              val expectedResults = (SelectResult.Blocked(otherOwner, otherAlias, 30.seconds, revision), SelectResult.Owned(expectedLock, revision))
              assertEquals(results, expectedResults)
              assertEquals(firstState, ReadTargetResult.Current(revision, maybeLock = None))
              assertEquals(secondState, ReadTargetResult.Current(revision, expectedLock.some))
            case _ => fail(s"Expected one exact owner and one public contender: $results, $firstState, $secondState")
      }
  }

  test("should release the previous target on contention and fence late navigation retries"):
    val firstTarget = EditingTarget.Spread(SpreadId(new UUID(0L, 10L)))
    val destination = EditingTarget.Cover(AlbumId(new UUID(0L, 11L)))
    val otherOwner  = EditorId(new UUID(0L, 4L))

    for
      mutex       <- Mutex[IO]
      manager     <- buildEditorSessionManager()(using mutex)
      first       <- registerConnection(manager, owner, tab)
      second      <- registerConnection(manager, otherOwner, duplicate)
      original    <- manager.select(first, TargetRevision.initial, firstTarget).flatMap(requireLock)
      busy        <- manager.select(second, TargetRevision.initial, destination).flatMap(requireLock)
      blocked     <- manager.select(first, TargetRevision.initial.next, destination)
      lateSelect  <- manager.select(first, TargetRevision.initial, firstTarget)
      lateRelease <- manager.release(first, TargetRevision.initial.next, original.grant)
      oldRenewal  <- manager.renewTarget(first, original.grant)
      current     <- manager.readTarget(first)
      acquired    <- manager.select(second, TargetRevision.initial.next, firstTarget).flatMap(requireLock)
    yield
      val revision = TargetRevision.initial.next.next
      assertEquals(blocked, SelectResult.Blocked(otherOwner, alias, busy.expiresAt, revision))
      assertEquals(lateSelect, SelectResult.Rejected(Failure.StaleTransition))
      assertEquals(lateRelease, ReleaseResult.Rejected(Failure.StaleTransition))
      assertEquals(oldRenewal, RenewTargetResult.Rejected(Failure.StaleGrant))
      assertEquals(current, ReadTargetResult.Current(revision, maybeLock = None))
      assertEquals(acquired.target, firstTarget)
      assertNotEquals(original.grant, acquired.grant)

  test("should expire a target independently of session heartbeat and fence old grants after reacquisition"):
    TestControl.executeEmbed {
      val target = EditingTarget.Spread(SpreadId(new UUID(0L, 10L)))

      for
        mutex      <- Mutex[IO]
        manager    <- buildEditorSessionManager()(using mutex)
        connection <- registerConnection(manager, owner, tab)
        original   <- manager.select(connection, TargetRevision.initial, target).flatMap(requireLock)
        _          <- IO.sleep(20.seconds)
        _          <- manager.recordHeartbeat(connection)
        _          <- IO.sleep(10.seconds)
        expired    <- manager.readTarget(connection)
        late       <- manager.select(connection, TargetRevision.initial.next, target)
        renewed    <- manager.renewTarget(connection, original.grant)
        fresh      <- manager.select(connection, TargetRevision.initial.next.next, target).flatMap(requireLock)
        oldRelease <- manager.release(connection, TargetRevision.initial.next.next.next, original.grant)
        oldRenewal <- manager.renewTarget(connection, original.grant)
        current    <- manager.readTarget(connection)
      yield
        val expiredRevision = TargetRevision.initial.next.next
        val freshRevision   = expiredRevision.next
        assertEquals(expired, ReadTargetResult.Current(expiredRevision, maybeLock = None))
        assertEquals(late, SelectResult.Rejected(Failure.StaleTransition))
        assertEquals(renewed, RenewTargetResult.Rejected(Failure.StaleGrant))
        assertNotEquals(original.grant, fresh.grant)
        assertEquals(fresh.expiresAt, 60.seconds)
        assertEquals(oldRelease, ReleaseResult.Rejected(Failure.StaleGrant))
        assertEquals(oldRenewal, RenewTargetResult.Rejected(Failure.StaleGrant))
        assertEquals(current, ReadTargetResult.Current(freshRevision, fresh.some))
    }

  test("should renew only the target and remove it when its session expires"):
    TestControl.executeEmbed {
      val target = EditingTarget.Cover(AlbumId(new UUID(0L, 11L)))

      for
        mutex        <- Mutex[IO]
        manager      <- buildEditorSessionManager()(using mutex)
        connection   <- registerConnection(manager, owner, tab)
        lock         <- manager.select(connection, TargetRevision.initial, target).flatMap(requireLock)
        _            <- IO.sleep(29.seconds)
        renewed      <- manager.renewTarget(connection, lock.grant)
        _            <- IO.sleep(1.second)
        expired      <- manager.readTarget(connection)
        staleRelease <- manager.release(connection, TargetRevision.initial.next, lock.grant)
        replacement  <- registerConnection(manager, EditorId(new UUID(0L, 4L)), duplicate)
        acquired     <- manager.select(replacement, TargetRevision.initial, target).flatMap(requireLock)
      yield
        assertEquals(renewed, RenewTargetResult.Renewed(lock.copy(expiresAt = 59.seconds)))
        assertEquals(expired, ReadTargetResult.Rejected(Failure.StaleSession))
        assertEquals(staleRelease, ReleaseResult.Rejected(Failure.StaleSession))
        assertEquals(acquired.target, target)
        assertNotEquals(acquired.grant, lock.grant)
    }

  test("should retain a live grant across reload while fencing obsolete connection operations"):
    val target = EditingTarget.Cover(AlbumId(new UUID(0L, 11L)))

    for
      mutex       <- Mutex[IO]
      manager     <- buildEditorSessionManager()(using mutex)
      first       <- registerConnection(manager, owner, tab)
      lock        <- manager.select(first, TargetRevision.initial, target).flatMap(requireLock)
      _           <- manager.unbind(first)
      second      <- manager.bind(first.session, duplicate).flatMap(requireConnection)
      lateSelect  <- manager.select(first, TargetRevision.initial.next, target)
      lateRenewal <- manager.renewTarget(first, lock.grant)
      lateRelease <- manager.release(first, TargetRevision.initial.next, lock.grant)
      lateRead    <- manager.readTarget(first)
      current     <- manager.readTarget(second)
      released    <- manager.release(second, TargetRevision.initial.next, lock.grant)
      replay      <- manager.release(second, TargetRevision.initial.next, lock.grant)
      retained    <- manager.readTarget(second)
    yield
      assertEquals(lateSelect, SelectResult.Rejected(Failure.ObsoleteConnection))
      assertEquals(lateRenewal, RenewTargetResult.Rejected(Failure.ObsoleteConnection))
      assertEquals(lateRelease, ReleaseResult.Rejected(Failure.ObsoleteConnection))
      assertEquals(lateRead, ReadTargetResult.Rejected(Failure.ObsoleteConnection))
      assertEquals(current, ReadTargetResult.Current(TargetRevision.initial.next, lock.some))
      assertEquals(released, ReleaseResult.Released(TargetRevision.initial.next.next))
      assertEquals(replay, ReleaseResult.Rejected(Failure.StaleTransition))
      assertEquals(retained, ReadTargetResult.Current(TargetRevision.initial.next.next, maybeLock = None))

  test("should reconcile lost target acknowledgements without replaying obsolete transitions"):
    val target              = EditingTarget.Spread(SpreadId(new UUID(0L, 10L)))
    val lostAcknowledgement = new RuntimeException("Target acknowledgement lost")
    def selectWithLostAcknowledgement(manager: EditorSessionManager[IO], connection: EditorConnection) =
      val select = manager.select(connection, TargetRevision.initial, target)
      (select *> lostAcknowledgement.raiseError[IO, SelectResult]).attempt

    def requireRetainedLock(reconciled: ReadTargetResult) = reconciled match
      case ReadTargetResult.Current(_, Some(lock)) => lock.pure[IO]
      case _                                       => new AssertionError("Expected retained acquisition").raiseError[IO, EditingLock]
    def releaseWithLostAcknowledgement(manager: EditorSessionManager[IO], connection: EditorConnection, lock: EditingLock) =
      val release = manager.release(connection, TargetRevision.initial.next, lock.grant)
      (release *> lostAcknowledgement.raiseError[IO, ReleaseResult]).attempt

    for
      mutex                  <- Mutex[IO]
      manager                <- buildEditorSessionManager()(using mutex)
      connection             <- registerConnection(manager, owner, tab)
      uncertainSelectResult  <- selectWithLostAcknowledgement(manager, connection)
      reconciled             <- manager.readTarget(connection)
      lock                   <- requireRetainedLock(reconciled)
      replay                 <- manager.select(connection, TargetRevision.initial, target)
      uncertainReleaseResult <- releaseWithLostAcknowledgement(manager, connection, lock)
      released               <- manager.readTarget(connection)
      replacement            <- manager.select(connection, TargetRevision.initial.next.next, target).flatMap(requireLock)
      lateRelease            <- manager.release(connection, TargetRevision.initial.next, lock.grant)
      current                <- manager.readTarget(connection)
    yield
      assertEquals(uncertainSelectResult, lostAcknowledgement.asLeft[SelectResult])
      assertEquals(reconciled, ReadTargetResult.Current(TargetRevision.initial.next, lock.some))
      assertEquals(replay, SelectResult.Rejected(Failure.StaleTransition))
      assertEquals(uncertainReleaseResult, lostAcknowledgement.asLeft[ReleaseResult])
      assertEquals(released, ReadTargetResult.Current(TargetRevision.initial.next.next, maybeLock = None))
      assertNotEquals(lock.grant, replacement.grant)
      assertEquals(lateRelease, ReleaseResult.Rejected(Failure.StaleTransition))
      assertEquals(current, ReadTargetResult.Current(TargetRevision.initial.next.next.next, replacement.some))

  test("should replace even a same-target acquisition and reject another session's grant"):
    val target      = EditingTarget.Spread(SpreadId(new UUID(0L, 10L)))
    val destination = EditingTarget.Cover(AlbumId(new UUID(0L, 11L)))

    for
      mutex         <- Mutex[IO]
      manager       <- buildEditorSessionManager()(using mutex)
      connection    <- registerConnection(manager, owner, tab)
      other         <- registerConnection(manager, EditorId(new UUID(0L, 4L)), duplicate)
      original      <- manager.select(connection, TargetRevision.initial, target).flatMap(requireLock)
      replacement   <- manager.select(connection, TargetRevision.initial.next, target).flatMap(requireLock)
      stolenRenewal <- manager.renewTarget(other, replacement.grant)
      stolenRelease <- manager.release(other, TargetRevision.initial, replacement.grant)
      switched      <- manager.select(connection, TargetRevision.initial.next.next, destination).flatMap(requireLock)
      staleRenewal  <- manager.renewTarget(connection, replacement.grant)
      current       <- manager.readTarget(connection)
    yield
      assertNotEquals(original.grant, replacement.grant)
      assertEquals(stolenRenewal, RenewTargetResult.Rejected(Failure.StaleGrant))
      assertEquals(stolenRelease, ReleaseResult.Rejected(Failure.StaleGrant))
      assertEquals(staleRenewal, RenewTargetResult.Rejected(Failure.StaleGrant))
      assertEquals(current, ReadTargetResult.Current(TargetRevision.initial.next.next.next, switched.some))
      assertEquals(switched.target, destination)

  test("should reject restarted authority and never retain a former target grant"):
    val target = EditingTarget.Cover(AlbumId(new UUID(0L, 11L)))

    for
      mutex        <- Mutex[IO]
      original     <- buildEditorSessionManager()(using mutex)
      connection   <- registerConnection(original, owner, tab)
      lock         <- original.select(connection, TargetRevision.initial, target).flatMap(requireLock)
      restartMutex <- Mutex[IO]
      restarted    <- buildEditorSessionManager()(using restartMutex)
      selection    <- restarted.select(connection, TargetRevision.initial.next, target)
      renewal      <- restarted.renewTarget(connection, lock.grant)
      released     <- restarted.release(connection, TargetRevision.initial.next, lock.grant)
      current      <- restarted.readTarget(connection)
      fresh        <- registerConnection(restarted, owner, tab)
      acquired     <- restarted.select(fresh, TargetRevision.initial, target).flatMap(requireLock)
    yield
      assertEquals(selection, SelectResult.Rejected(Failure.StaleSession))
      assertEquals(renewal, RenewTargetResult.Rejected(Failure.StaleSession))
      assertEquals(released, ReleaseResult.Rejected(Failure.StaleSession))
      assertEquals(current, ReadTargetResult.Rejected(Failure.StaleSession))
      assertNotEquals(lock.grant, acquired.grant)
      assertNotEquals(connection.session, acquired.session)

  test("should retain the previous grant if canceled while generating its replacement"):
    TestControl.executeEmbed {
      val destination    = EditingTarget.Cover(AlbumId(new UUID(0L, 11L)))
      val initialIds     = List(new UUID(0L, 100L), new UUID(0L, 101L), new UUID(0L, 102L))
      val successorGrant = new UUID(0L, 104L)
      for
        mutex             <- Mutex[IO]
        replacementPaused <- Deferred[IO, Unit]
        generatedIds      <- Queue.unbounded[IO, IO[UUID]]
        _                 <- initialIds.traverse_(id => generatedIds.offer(id.pure[IO]))
        _                 <- generatedIds.offer(replacementPaused.complete(()) *> IO.never[UUID])
        _                 <- generatedIds.offer(successorGrant.pure[IO])
        manager           <- buildEditorSessionManager(generatedIds.take.flatten)(using mutex)
        connection        <- registerConnection(manager, owner, tab)
        lock              <- manager.select(connection, TargetRevision.initial, target).flatMap(requireLock)
        pending           <- manager.select(connection, TargetRevision.initial.next, destination).start
        _                 <- replacementPaused.get
        _                 <- pending.cancel
        canceled          <- pending.join
        _                 <- mutex.lock.use(_ => IO.unit)
        current           <- manager.readTarget(connection)
        accepted          <- manager.select(connection, TargetRevision.initial.next, destination).flatMap(requireLock)
      yield
        assertEquals(canceled, Outcome.Canceled[IO, Throwable, SelectResult]())
        assertEquals(current, ReadTargetResult.Current(TargetRevision.initial.next, lock.some))
        assertEquals(accepted, EditingLock(destination, connection.session, GrantId(successorGrant), 30.seconds))
    }

  test("should sample target renewal and acquisition after waiting coordination crosses expiry"):
    TestControl.executeEmbed {
      val target = EditingTarget.Spread(SpreadId(new UUID(0L, 10L)))
      def queueTargetChangesAcrossExpiry(
          mutex: Mutex[IO],
          submitted: Deferred[IO, Unit],
          manager: EditorSessionManager[IO],
          first: EditorConnection,
          second: EditorConnection,
          lock: EditingLock
      ) =
        mutex.lock.use: _ =>
          val renew   = manager.renewTarget(first, lock.grant)
          val acquire = manager.select(second, TargetRevision.initial, target)
          val compete = submitted.complete(()).void *> (renew, acquire).parTupled
          for
            waiting <- compete.start
            _       <- submitted.get
            _       <- IO.cede
            _       <- IO.sleep(10.seconds)
          yield waiting

      for
        mutex         <- Mutex[IO]
        submitted     <- Deferred[IO, Unit]
        manager       <- buildEditorSessionManager()(using mutex)
        first         <- registerConnection(manager, owner, tab)
        second        <- registerConnection(manager, EditorId(new UUID(0L, 4L)), duplicate)
        lock          <- manager.select(first, TargetRevision.initial, target).flatMap(requireLock)
        _             <- IO.sleep(20.seconds)
        _             <- manager.recordHeartbeat(first)
        _             <- manager.recordHeartbeat(second)
        pending       <- queueTargetChangesAcrossExpiry(mutex, submitted, manager, first, second, lock)
        results       <- pending.joinWithNever
        current       <- manager.readTarget(first)
        acquiredState <- manager.readTarget(second)
      yield
        results match
          case (RenewTargetResult.Rejected(Failure.StaleGrant), SelectResult.Owned(acquired, revision)) =>
            val expectedLock    = EditingLock(target, second.session, acquired.grant, 60.seconds)
            val expectedResults = (RenewTargetResult.Rejected(Failure.StaleGrant), SelectResult.Owned(expectedLock, TargetRevision.initial.next))
            assertEquals(results, expectedResults)
            assertEquals(acquiredState, ReadTargetResult.Current(TargetRevision.initial.next, expectedLock.some))
            assertEquals(revision, TargetRevision.initial.next)
            assertNotEquals(acquired.grant, lock.grant)
          case _ => fail(s"Expected expired renewal and a fresh acquisition: $results")
        assertEquals(current, ReadTargetResult.Current(TargetRevision.initial.next.next, maybeLock = None))
    }

  test("should reject acquisition when identity generation crosses the live session deadline"):
    TestControl.executeEmbed {
      val sessionId  = new UUID(0L, 100L)
      val generation = new UUID(0L, 101L)
      val grant      = IO.sleep(30.seconds).as(new UUID(0L, 102L))
      for
        generatedIds <- Queue.unbounded[IO, IO[UUID]]
        _            <- List(sessionId.pure[IO], generation.pure[IO], grant).traverse_(generatedIds.offer)
        mutex        <- Mutex[IO]
        manager      <- buildEditorSessionManager(generatedIds.take.flatten)(using mutex)
        connection   <- registerConnection(manager, owner, tab)
        result       <- manager.select(connection, TargetRevision.initial, cover)
        current      <- manager.readTarget(connection)
      yield
        assertEquals(result, SelectResult.Rejected(Failure.StaleSession))
        assertEquals(current, ReadTargetResult.Rejected(Failure.StaleSession))
    }

  test("should fence a pending target switch if its prior grant expires during identity generation"):
    TestControl.executeEmbed {
      val initialIds       = List(new UUID(0L, 100L), new UUID(0L, 101L), new UUID(0L, 102L))
      val replacementGrant = IO.sleep(10.seconds).as(new UUID(0L, 103L))
      for
        generatedIds <- Queue.unbounded[IO, IO[UUID]]
        _            <- initialIds.traverse_(id => generatedIds.offer(id.pure[IO]))
        _            <- generatedIds.offer(replacementGrant)
        mutex        <- Mutex[IO]
        manager      <- buildEditorSessionManager(generatedIds.take.flatten)(using mutex)
        connection   <- registerConnection(manager, owner, tab)
        _            <- manager.select(connection, TargetRevision.initial, target).flatMap(requireLock)
        _            <- IO.sleep(20.seconds)
        _            <- manager.recordHeartbeat(connection)
        result       <- manager.select(connection, TargetRevision.initial.next, cover)
        current      <- manager.readTarget(connection)
      yield
        assertEquals(result, SelectResult.Rejected(Failure.StaleTransition))
        assertEquals(current, ReadTargetResult.Current(TargetRevision.initial.next.next, maybeLock = None))
    }

  test("should preserve the original target and error when replacement identity generation fails"):
    TestControl.executeEmbed {
      val unavailable    = new RuntimeException("Target identity unavailable")
      val initialIds     = List(new UUID(0L, 100L), new UUID(0L, 101L), new UUID(0L, 102L))
      val successorGrant = new UUID(0L, 104L)
      for
        mutex        <- Mutex[IO]
        generatedIds <- Queue.unbounded[IO, IO[UUID]]
        _            <- initialIds.traverse_(id => generatedIds.offer(id.pure[IO]))
        _            <- generatedIds.offer(unavailable.raiseError[IO, UUID])
        _            <- generatedIds.offer(successorGrant.pure[IO])
        manager      <- buildEditorSessionManager(generatedIds.take.flatten)(using mutex)
        connection   <- registerConnection(manager, owner, tab)
        lock         <- manager.select(connection, TargetRevision.initial, target).flatMap(requireLock)
        switchResult <- manager.select(connection, TargetRevision.initial.next, cover).attempt
        _            <- mutex.lock.use(_ => IO.unit)
        retained     <- manager.readTarget(connection)
        accepted     <- manager.select(connection, TargetRevision.initial.next, cover)
        current      <- manager.readTarget(connection)
      yield
        val replacement = EditingLock(cover, connection.session, GrantId(successorGrant), 30.seconds)
        assertEquals(switchResult, unavailable.asLeft[SelectResult])
        assertEquals(retained, ReadTargetResult.Current(TargetRevision.initial.next, lock.some))
        assertEquals(accepted, SelectResult.Owned(replacement, TargetRevision.initial.next.next))
        assertEquals(current, ReadTargetResult.Current(TargetRevision.initial.next.next, replacement.some))
    }

  Vector(target, cover).foreach { destination =>
    test(s"should authorize only the exact live grant for $destination"):
      for
        mutex      <- Mutex[IO]
        manager    <- buildEditorSessionManager()(using mutex)
        connection <- registerConnection(manager, owner, tab)
        lock       <- manager.select(connection, TargetRevision.initial, destination).flatMap(requireLock)
        accepted   <- mutex.lock.surround(manager.authorizeTarget(connection, destination, lock.grant))
        wrong      <- mutex.lock.surround(manager.authorizeTarget(connection, destination, GrantId(new UUID(0L, 99L))))
        other <- mutex.lock.surround(manager.authorizeTarget(connection, if Set(target).contains(destination) then cover else target, lock.grant))
      yield
        assertEquals(accepted, AuthorizationResult.Authorized)
        assertEquals(wrong, AuthorizationResult.Rejected(Failure.StaleGrant))
        assertEquals(other, AuthorizationResult.Rejected(Failure.StaleGrant))
  }

  test("should reject an unowned direct target even when it is free"):
    for
      mutex      <- Mutex[IO]
      manager    <- buildEditorSessionManager()(using mutex)
      connection <- registerConnection(manager, owner, tab)
      result     <- mutex.lock.surround(manager.authorizeTarget(connection, target, GrantId(new UUID(0L, 99L))))
    yield assertEquals(result, AuthorizationResult.Rejected(Failure.StaleGrant))

  test("should authorize independent mutations and unlocked affected targets without acquiring them"):
    for
      mutex       <- Mutex[IO]
      manager     <- buildEditorSessionManager()(using mutex)
      connection  <- registerConnection(manager, owner, tab)
      independent <- mutex.lock.surround(manager.authorizeAffected(connection, targets = Set.empty, maybeGrant = none[GrantId]))
      shared      <- mutex.lock.surround(manager.authorizeAffected(connection, targets = Set(target, cover), maybeGrant = none[GrantId]))
      current     <- manager.readTarget(connection)
    yield
      assertEquals(independent, AuthorizationResult.Authorized)
      assertEquals(shared, AuthorizationResult.Authorized)
      assertEquals(current, ReadTargetResult.Current(TargetRevision.initial, none[EditingLock]))

  test("should prove an affected owned grant and reject missing or obsolete evidence"):
    for
      mutex      <- Mutex[IO]
      manager    <- buildEditorSessionManager()(using mutex)
      connection <- registerConnection(manager, owner, tab)
      lock       <- manager.select(connection, TargetRevision.initial, target).flatMap(requireLock)
      missing    <- mutex.lock.surround(manager.authorizeAffected(connection, Set(target, cover), maybeGrant = none[GrantId]))
      obsolete   <- mutex.lock.surround(manager.authorizeAffected(connection, Set(target), GrantId(new UUID(0L, 99L)).some))
      accepted   <- mutex.lock.surround(manager.authorizeAffected(connection, Set(target, cover), lock.grant.some))
      unrelated  <- mutex.lock.surround(manager.authorizeAffected(connection, Set(cover), maybeGrant = none[GrantId]))
    yield
      assertEquals(missing, AuthorizationResult.Rejected(Failure.StaleGrant))
      assertEquals(obsolete, AuthorizationResult.Rejected(Failure.StaleGrant))
      assertEquals(accepted, AuthorizationResult.Authorized)
      assertEquals(unrelated, AuthorizationResult.Authorized)

  test("should reject a shared mutation atomically if another session owns any affected target"):
    TestControl.executeEmbed {
      val otherAlias: EditorAlias = "Alex"

      for
        mutex      <- Mutex[IO]
        manager    <- buildEditorSessionManager()(using mutex)
        connection <- registerConnection(manager, owner, tab)
        other      <- manager.register(otherOwner, otherAlias, maybeSession = none[SessionId]).flatMap(requireSession)
        competing  <- manager.bind(other.id, tab).flatMap(requireConnection)
        ownLock    <- manager.select(connection, TargetRevision.initial, target).flatMap(requireLock)
        _          <- manager.select(competing, TargetRevision.initial, cover)
        result     <- mutex.lock.surround(manager.authorizeAffected(connection, Set(target, cover), ownLock.grant.some))
        current    <- manager.readTarget(connection)
      yield
        assertEquals(result, AuthorizationResult.Blocked(cover, otherOwner, otherAlias))
        assertEquals(current, ReadTargetResult.Current(TargetRevision.initial.next, ownLock.some))
    }

  test("should validate the current tab for independent and protected admissions"):
    for
      mutex        <- Mutex[IO]
      manager      <- buildEditorSessionManager()(using mutex)
      first        <- registerConnection(manager, owner, tab)
      lock         <- manager.select(first, TargetRevision.initial, target).flatMap(requireLock)
      connected    <- mutex.lock.surround(manager.authorizeConnection(first))
      second       <- manager.bind(first.session, tab).flatMap(requireConnection)
      staleBinding <- mutex.lock.surround(manager.authorizeConnection(first))
      independent  <- mutex.lock.surround(manager.authorizeAffected(first, targets = Set.empty, maybeGrant = none[GrantId]))
      obsolete     <- mutex.lock.surround(manager.authorizeTarget(first, target, lock.grant))
      accepted     <- mutex.lock.surround(manager.authorizeTarget(second, target, lock.grant))
      _            <- manager.unbind(second)
      unbound      <- mutex.lock.surround(manager.authorizeConnection(second))
      released     <- mutex.lock.surround(manager.authorizeAffected(second, targets = Set.empty, maybeGrant = none[GrantId]))
    yield
      assertEquals(connected, ConnectionAuthorizationResult.Authorized)
      assertEquals(staleBinding, ConnectionAuthorizationResult.Rejected(Failure.ObsoleteConnection))
      assertEquals(unbound, ConnectionAuthorizationResult.Rejected(Failure.ObsoleteConnection))
      assertEquals(independent, AuthorizationResult.Rejected(Failure.ObsoleteConnection))
      assertEquals(obsolete, AuthorizationResult.Rejected(Failure.ObsoleteConnection))
      assertEquals(accepted, AuthorizationResult.Authorized)
      assertEquals(released, AuthorizationResult.Rejected(Failure.ObsoleteConnection))

  test("should reject expired sessions for every mutation without extending authority"):
    TestControl.executeEmbed {
      for
        mutex        <- Mutex[IO]
        manager      <- buildEditorSessionManager()(using mutex)
        connection   <- registerConnection(manager, owner, tab)
        lock         <- manager.select(connection, TargetRevision.initial, target).flatMap(requireLock)
        _            <- IO.sleep(30.seconds)
        staleSession <- mutex.lock.surround(manager.authorizeConnection(connection))
        direct       <- mutex.lock.surround(manager.authorizeTarget(connection, target, lock.grant))
        shared       <- mutex.lock.surround(manager.authorizeAffected(connection, Set(cover), maybeGrant = none[GrantId]))
        independent  <- mutex.lock.surround(manager.authorizeAffected(connection, targets = Set.empty, maybeGrant = none[GrantId]))
        current      <- manager.read(connection)
      yield
        val rejected = AuthorizationResult.Rejected(Failure.StaleSession)
        assertEquals(staleSession, ConnectionAuthorizationResult.Rejected(Failure.StaleSession))
        assertEquals(direct, rejected)
        assertEquals(shared, rejected)
        assertEquals(independent, rejected)
        assertEquals(current, ReadResult.Rejected(Failure.StaleSession))
    }

  test("should expire grants independently and reject late evidence even for now unlocked shared targets"):
    TestControl.executeEmbed {
      for
        mutex      <- Mutex[IO]
        manager    <- buildEditorSessionManager()(using mutex)
        connection <- registerConnection(manager, owner, tab)
        lock       <- manager.select(connection, TargetRevision.initial, target).flatMap(requireLock)
        _          <- IO.sleep(20.seconds)
        _          <- manager.recordHeartbeat(connection)
        _          <- IO.sleep(10.seconds)
        direct     <- mutex.lock.surround(manager.authorizeTarget(connection, target, lock.grant))
        stale      <- mutex.lock.surround(manager.authorizeAffected(connection, Set(target), lock.grant.some))
        shared     <- mutex.lock.surround(manager.authorizeAffected(connection, Set(target), maybeGrant = none[GrantId]))
        current    <- manager.readTarget(connection)
      yield
        assertEquals(direct, AuthorizationResult.Rejected(Failure.StaleGrant))
        assertEquals(stale, AuthorizationResult.Rejected(Failure.StaleGrant))
        assertEquals(shared, AuthorizationResult.Authorized)
        assertEquals(current, ReadTargetResult.Current(TargetRevision.initial.next.next, none[EditingLock]))
    }

  test("should not let released or replaced grants authorize a later acquisition"):
    for
      mutex      <- Mutex[IO]
      manager    <- buildEditorSessionManager()(using mutex)
      connection <- registerConnection(manager, owner, tab)
      first      <- manager.select(connection, TargetRevision.initial, target).flatMap(requireLock)
      _          <- manager.release(connection, TargetRevision.initial.next, first.grant)
      second     <- manager.select(connection, TargetRevision.initial.next.next, target).flatMap(requireLock)
      obsolete   <- mutex.lock.surround(manager.authorizeTarget(connection, target, first.grant))
      accepted   <- mutex.lock.surround(manager.authorizeTarget(connection, target, second.grant))
    yield
      assertEquals(obsolete, AuthorizationResult.Rejected(Failure.StaleGrant))
      assertEquals(accepted, AuthorizationResult.Authorized)

  test("should reject another session's grant and restart credentials without changing saved state"):
    for
      mutex      <- Mutex[IO]
      manager    <- buildEditorSessionManager()(using mutex)
      connection <- registerConnection(manager, owner, tab)
      competitor <- registerConnection(manager, otherOwner, duplicate)
      lock       <- manager.select(connection, TargetRevision.initial, target).flatMap(requireLock)
      borrowed   <- mutex.lock.surround(manager.authorizeTarget(competitor, target, lock.grant))
      restarted  <- buildEditorSessionManager()(using mutex)
      oldTarget  <- mutex.lock.surround(restarted.authorizeTarget(connection, target, lock.grant))
      oldSession <- mutex.lock.surround(restarted.authorizeAffected(connection, targets = Set.empty, maybeGrant = none[GrantId]))
    yield
      assertEquals(borrowed, AuthorizationResult.Rejected(Failure.StaleGrant))
      assertEquals(oldTarget, AuthorizationResult.Rejected(Failure.StaleSession))
      assertEquals(oldSession, AuthorizationResult.Rejected(Failure.StaleSession))

  test("should never renew either lease through successful authorization"):
    TestControl.executeEmbed {
      for
        mutex          <- Mutex[IO]
        manager        <- buildEditorSessionManager()(using mutex)
        connection     <- registerConnection(manager, owner, tab)
        lock           <- manager.select(connection, TargetRevision.initial, target).flatMap(requireLock)
        _              <- IO.sleep(29.seconds)
        connectionOnly <- mutex.lock.surround(manager.authorizeConnection(connection))
        direct         <- mutex.lock.surround(manager.authorizeTarget(connection, target, lock.grant))
        shared         <- mutex.lock.surround(manager.authorizeAffected(connection, Set(target), lock.grant.some))
        _              <- IO.sleep(1.second)
        expired        <- mutex.lock.surround(manager.authorizeTarget(connection, target, lock.grant))
      yield
        assertEquals(connectionOnly, ConnectionAuthorizationResult.Authorized)
        assertEquals(direct, AuthorizationResult.Authorized)
        assertEquals(shared, AuthorizationResult.Authorized)
        assertEquals(expired, AuthorizationResult.Rejected(Failure.StaleSession))
    }

  private def registerConnection(manager: EditorSessionManager[IO], editor: EditorId, document: TabId) =
    manager.register(editor, alias, maybeSession = None).flatMap(requireSession).flatMap { session =>
      manager.bind(session.id, document).flatMap(requireConnection)
    }

  private def requireLock(result: SelectResult) = result match
    case SelectResult.Owned(lock, _) => lock.pure[IO]
    case _                           => new AssertionError("Expected target ownership").raiseError[IO, EditingLock]

  private def requireSession(result: RegisterResult) = result match
    case RegisterResult.Ready(session)     => session.pure[IO]
    case RegisterResult.CredentialRequired => new AssertionError("Expected registered session").raiseError[IO, EditorSession]

  private def requireConnection(result: BindResult) = result match
    case BindResult.Active(connection) => connection.pure[IO]
    case _                             => new AssertionError("Expected active connection").raiseError[IO, EditorConnection]

  private def buildEditorSessionManager(generatedId: IO[UUID] = IdGenerator.make[IO].generateId)(using Mutex[IO]) =
    given IdGenerator[IO] with
      override def generateId: IO[UUID] = generatedId
    EditorSessionManager.make[IO](lease = 30L)
