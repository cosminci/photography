package photography.usecases.editing

import cats.Eq
import cats.effect.Async
import cats.effect.Clock
import cats.effect.std.Mutex
import cats.instances.bigInt.*
import cats.instances.uuid.*
import cats.syntax.all.*
import fs2.Stream
import fs2.concurrent.SignallingRef
import photography.capabilities.IdGenerator
import photography.domain.editing.*

import scala.concurrent.duration.*

trait EditorSessionManager[F[_]]:
  def register(owner: EditorId, alias: EditorAlias, maybeSession: Option[SessionId]): F[EditorSessionManager.RegisterResult]
  def bind(session: SessionId, tab: TabId): F[EditorSessionManager.BindResult]
  def unbind(connection: EditorConnection): F[EditorSessionManager.UnbindResult]
  def recordHeartbeat(connection: EditorConnection): F[EditorSessionManager.HeartbeatResult]
  def read(connection: EditorConnection): F[EditorSessionManager.ReadResult]
  def rename(connection: EditorConnection, alias: EditorAlias): F[EditorSessionManager.RenameResult]
  def subscribeToOwnershipChanges(connection: EditorConnection): Stream[F, EditorSessionManager.OwnershipChangeResult]
  def select(connection: EditorConnection, revision: TargetRevision, target: EditingTarget): F[EditorSessionManager.SelectResult]
  def release(connection: EditorConnection, revision: TargetRevision, grant: GrantId): F[EditorSessionManager.ReleaseResult]
  def renewTarget(connection: EditorConnection, grant: GrantId): F[EditorSessionManager.RenewTargetResult]
  def readTarget(connection: EditorConnection): F[EditorSessionManager.ReadTargetResult]
  def authorizeConnection(connection: EditorConnection): F[EditorSessionManager.ConnectionAuthorizationResult]
  def authorizeTarget(connection: EditorConnection, target: EditingTarget, grant: GrantId): F[EditorSessionManager.AuthorizationResult]
  def authorizeAffected(
      connection: EditorConnection,
      targets: Set[EditingTarget],
      maybeGrant: Option[GrantId]
  ): F[EditorSessionManager.AuthorizationResult]

object EditorSessionManager:
  def make[F[_]: Async: IdGenerator: Mutex](lease: SessionLease): F[EditorSessionManager[F]] =
    SignallingRef[F, EditorSessionState](EditorSessionState(Map.empty, Set.empty)).map(new LiveEditorSessionManager(_, lease))

  final private class LiveEditorSessionManager[F[_]: Async: IdGenerator: Mutex](state: SignallingRef[F, EditorSessionState], lease: SessionLease)
      extends EditorSessionManager[F]:
    override def subscribeToOwnershipChanges(connection: EditorConnection): Stream[F, OwnershipChangeResult] =
      val changes = state.discrete.map { current =>
        findConnection(current, connection).map { _ =>
          current.locks.map { lock =>
            (lock.target, lock.grant, current.sessions.values.find(_.id.value === lock.session.value).map(_.alias))
          }
        }
      }.changes(using Eq.fromUniversalEquals).map[OwnershipChangeResult] {
        case Right(_)      => OwnershipChangeResult.Changed
        case Left(failure) => OwnershipChangeResult.Rejected(failure)
      }
      val expiry = Stream.awakeEvery[F](1.second).evalMap { _ =>
        summon[Mutex[F]].lock.surround(Clock[F].monotonic.flatMap(expire))
      }.void
      changes.concurrently(expiry).takeThrough {
        case OwnershipChangeResult.Changed     => true
        case _: OwnershipChangeResult.Rejected => false
      }

    override def register(owner: EditorId, alias: EditorAlias, maybeSession: Option[SessionId]): F[RegisterResult] =
      summon[Mutex[F]].lock.surround {
        runAfterExpiry: (current, now) =>
          current.sessions.get(owner) match
            case Some(session) if maybeSession.contains(session.id) => RegisterResult.Ready(session).pure[F]
            case Some(_)                                            => RegisterResult.CredentialRequired.pure[F]
            case None                                               => registerNewSession(owner, alias, now)
      }

    override def bind(session: SessionId, tab: TabId): F[BindResult] =
      summon[Mutex[F]].lock.surround {
        runAfterExpiry: (current, _) =>
          current.sessions.values.find(_.id.value === session.value) match
            case None                                                                                          => BindResult.StaleSession.pure[F]
            case Some(existing) if existing.maybeConnection.exists(binding => binding.tab.value =!= tab.value) =>
              BindResult.Blocked(existing.owner, existing.alias).pure[F]
            case Some(existing) => connect(existing, tab)
      }

    override def unbind(connection: EditorConnection): F[UnbindResult] =
      summon[Mutex[F]].lock.surround {
        expireAndFindSession(connection).flatMap {
          case Left(failure)  => UnbindResult.Rejected(failure).pure[F]
          case Right(session) => updateSession(session.copy(maybeConnection = None)).as(UnbindResult.Released)
        }
      }

    override def recordHeartbeat(connection: EditorConnection): F[HeartbeatResult] =
      summon[Mutex[F]].lock.surround {
        runAfterExpiry: (current, now) =>
          findConnection(current, connection) match
            case Left(failure)  => HeartbeatResult.Rejected(failure).pure[F]
            case Right(session) => renew(session, now)
      }

    override def read(connection: EditorConnection): F[ReadResult] =
      summon[Mutex[F]].lock.surround {
        expireAndFindSession(connection).map {
          case Left(failure)  => ReadResult.Rejected(failure)
          case Right(session) => ReadResult.Current(session)
        }
      }

    override def rename(connection: EditorConnection, alias: EditorAlias): F[RenameResult] =
      summon[Mutex[F]].lock.surround {
        expireAndFindSession(connection).flatMap {
          case Left(failure)  => RenameResult.Rejected(failure).pure[F]
          case Right(session) =>
            val renamed = session.copy(alias = alias)
            updateSession(renamed).as(RenameResult.Renamed(renamed))
        }
      }

    override def select(connection: EditorConnection, revision: TargetRevision, target: EditingTarget): F[SelectResult] =
      summon[Mutex[F]].lock.surround {
        runAfterExpiry: (current, _) =>
          findTransition(current, connection, revision) match
            case Left(failure)  => SelectResult.Rejected(failure).pure[F]
            case Right(session) => acquire(current, session, connection, target)
      }

    override def release(connection: EditorConnection, revision: TargetRevision, grant: GrantId): F[ReleaseResult] =
      summon[Mutex[F]].lock.surround {
        runAfterExpiry: (current, _) =>
          findTransition(current, connection, revision).flatMap(session => findGrant(current, session, grant).as(session)) match
            case Left(failure)  => ReleaseResult.Rejected(failure).pure[F]
            case Right(session) =>
              changeTarget(session, maybeLock = None).as(ReleaseResult.Released(session.targetRevision.next))
      }

    override def renewTarget(connection: EditorConnection, grant: GrantId): F[RenewTargetResult] =
      summon[Mutex[F]].lock.surround {
        runAfterExpiry: (current, now) =>
          findConnection(current, connection).flatMap(session => findGrant(current, session, grant)) match
            case Left(failure) => RenewTargetResult.Rejected(failure).pure[F]
            case Right(lock)   => renewLock(lock, now)
      }

    override def readTarget(connection: EditorConnection): F[ReadTargetResult] =
      summon[Mutex[F]].lock.surround {
        for
          now     <- Clock[F].monotonic
          current <- expire(now)
        yield findConnection(current, connection) match
          case Left(failure)  => ReadTargetResult.Rejected(failure)
          case Right(session) => ReadTargetResult.Current(session.targetRevision, current.locks.find(_.session.value === session.id.value))
      }

    override def authorizeConnection(connection: EditorConnection): F[ConnectionAuthorizationResult] =
      expireAndFindSession(connection).map {
        case Left(failure) => ConnectionAuthorizationResult.Rejected(failure)
        case Right(_)      => ConnectionAuthorizationResult.Authorized
      }

    override def authorizeTarget(connection: EditorConnection, target: EditingTarget, grant: GrantId): F[AuthorizationResult] =
      authorizeAffected(connection, Set(target), grant.some).flatMap {
        case AuthorizationResult.Authorized =>
          state.get.map { current =>
            val ownsTarget = current.locks.exists(lock => lock.grant.value === grant.value && Set(target).contains(lock.target))
            if ownsTarget then AuthorizationResult.Authorized else AuthorizationResult.Rejected(Failure.StaleGrant)
          }
        case rejected => rejected.pure[F]
      }

    override def authorizeAffected(
        connection: EditorConnection,
        targets: Set[EditingTarget],
        maybeGrant: Option[GrantId]
    ): F[AuthorizationResult] =
      for
        now     <- Clock[F].monotonic
        current <- expire(now)
      yield findConnection(current, connection) match
        case Left(failure)  => AuthorizationResult.Rejected(failure)
        case Right(session) => checkAffected(current, session, targets, maybeGrant)

    private def checkAffected(current: EditorSessionState, session: EditorSession, targets: Set[EditingTarget], maybeGrant: Option[GrantId]) =
      val grantCheckResult = maybeGrant.traverse(findGrant(current, session, _))
      grantCheckResult match
        case Left(failure)    => AuthorizationResult.Rejected(failure)
        case Right(maybeLock) =>
          val affected = current.locks.filter(lock => targets.contains(lock.target))
          findOtherOwner(current, session, targets) match
            case Some((lock, existing)) => AuthorizationResult.Blocked(lock.target, existing.owner, existing.alias)
            case None                   =>
              val ownsAffected = affected.exists(_.session.value === session.id.value)
              if ownsAffected && maybeLock.isEmpty then AuthorizationResult.Rejected(Failure.StaleGrant)
              else AuthorizationResult.Authorized

    private def findOtherOwner(current: EditorSessionState, session: EditorSession, targets: Set[EditingTarget]) =
      current.locks.toList.flatMap { lock =>
        current.sessions.values.find(_.id.value === lock.session.value).map(existing => (lock, existing))
      }.find { case (lock, existing) =>
        existing.id.value =!= session.id.value && targets.contains(lock.target)
      }

    private def acquire(current: EditorSessionState, session: EditorSession, connection: EditorConnection, target: EditingTarget) =
      findOtherOwner(current, session, Set(target)) match
        case Some((lock, existing)) =>
          changeTarget(
            session,
            maybeLock = None
          ).as(SelectResult.Blocked(existing.owner, existing.alias, lock.expiresAt, session.targetRevision.next))
        case None =>
          IdGenerator[F].generateId.flatMap(id => finishAcquisition(session.targetRevision, connection, target, GrantId(id)))

    private def finishAcquisition(revision: TargetRevision, connection: EditorConnection, target: EditingTarget, grant: GrantId) =
      runAfterExpiry[SelectResult]: (current, now) =>
        findTransition(current, connection, revision) match
          case Left(failure)  => SelectResult.Rejected(failure).pure[F]
          case Right(session) =>
            val lock = EditingLock(target, session.id, grant, now + lease.seconds)
            changeTarget(session, lock.some).as(SelectResult.Owned(lock, session.targetRevision.next))

    private def runAfterExpiry[A](action: (EditorSessionState, FiniteDuration) => F[A]) =
      for
        now     <- Clock[F].monotonic
        current <- expire(now)
        result  <- action(current, now)
      yield result

    private def changeTarget(session: EditorSession, maybeLock: Option[EditingLock]) =
      state.update { current =>
        val sessions = current.sessions.updated(session.owner, session.copy(targetRevision = session.targetRevision.next))
        val locks    = current.locks.filterNot(_.session.value === session.id.value) ++ maybeLock
        current.copy(sessions = sessions, locks = locks)
      }

    private def renewLock(lock: EditingLock, now: FiniteDuration) =
      val renewed = lock.copy(expiresAt = now + lease.seconds)
      state.update(current => current.copy(locks = current.locks - lock + renewed)).as(RenewTargetResult.Renewed(renewed))

    private def findTransition(current: EditorSessionState, connection: EditorConnection, revision: TargetRevision) =
      findConnection(current, connection).flatMap { session =>
        if session.targetRevision.value === revision.value then session.asRight[Failure]
        else Failure.StaleTransition.asLeft[EditorSession]
      }

    private def findGrant(current: EditorSessionState, session: EditorSession, grant: GrantId) =
      current.locks.find(lock => lock.session.value === session.id.value && lock.grant.value === grant.value).toRight(Failure.StaleGrant)

    private def registerNewSession(owner: EditorId, alias: EditorAlias, now: FiniteDuration) =
      IdGenerator[F].generateId.map: id =>
        EditorSession(SessionId(id), owner, alias, now, now + lease.seconds, maybeConnection = None, TargetRevision.initial)
      .flatTap(updateSession).map(RegisterResult.Ready(_))

    private def connect(session: EditorSession, tab: TabId) =
      IdGenerator[F].generateId.map(generation => EditorConnection(session.id, tab, ConnectionGeneration(generation)))
        .flatTap(connection => updateSession(session.copy(maybeConnection = connection.some))).map(BindResult.Active(_))

    private def renew(session: EditorSession, now: FiniteDuration) =
      val renewed = session.copy(lastHeartbeat = now, expiresAt = now + lease.seconds)
      updateSession(renewed).as(HeartbeatResult.Alive(renewed))

    private def expireAndFindSession(connection: EditorConnection) =
      for
        now     <- Clock[F].monotonic
        current <- expire(now)
      yield findConnection(current, connection)

    private def findConnection(current: EditorSessionState, connection: EditorConnection) =
      current.sessions.values.find(_.id.value === connection.session.value) match
        case None                                                           => Failure.StaleSession.asLeft[EditorSession]
        case Some(session) if !session.maybeConnection.contains(connection) => Failure.ObsoleteConnection.asLeft[EditorSession]
        case Some(session)                                                  => session.asRight[Failure]

    private def updateSession(session: EditorSession) =
      state.update(current => current.copy(sessions = current.sessions.updated(session.owner, session)))

    private def expire(now: FiniteDuration) =
      state.updateAndGet { current =>
        val liveSessions = current.sessions.filter { case (_, session) => now < session.expiresAt }
        val sessions     = liveSessions.map { case (owner, session) =>
          val expiredTarget = current.locks.exists(lock => lock.session.value === session.id.value && now >= lock.expiresAt)
          owner -> (if expiredTarget then session.copy(targetRevision = session.targetRevision.next) else session)
        }
        val locks = current.locks.filter(lock => now < lock.expiresAt && sessions.values.exists(_.id.value === lock.session.value))
        current.copy(sessions = sessions, locks = locks)
      }

  enum RegisterResult:
    case Ready(session: EditorSession)
    case CredentialRequired

  enum BindResult:
    case Active(connection: EditorConnection)
    case Blocked(owner: EditorId, alias: EditorAlias)
    case StaleSession

  enum UnbindResult:
    case Released
    case Rejected(failure: Failure)

  enum HeartbeatResult:
    case Alive(session: EditorSession)
    case Rejected(failure: Failure)

  enum ReadResult:
    case Current(session: EditorSession)
    case Rejected(failure: Failure)

  enum OwnershipChangeResult:
    case Changed
    case Rejected(failure: Failure)

  enum RenameResult:
    case Renamed(session: EditorSession)
    case Rejected(failure: Failure)

  enum SelectResult:
    case Owned(lock: EditingLock, revision: TargetRevision)
    case Blocked(owner: EditorId, alias: EditorAlias, expiresAt: FiniteDuration, revision: TargetRevision)
    case Rejected(failure: Failure)

  enum ReleaseResult:
    case Released(revision: TargetRevision)
    case Rejected(failure: Failure)

  enum RenewTargetResult:
    case Renewed(lock: EditingLock)
    case Rejected(failure: Failure)

  enum ReadTargetResult:
    case Current(revision: TargetRevision, maybeLock: Option[EditingLock])
    case Rejected(failure: Failure)

  enum ConnectionAuthorizationResult:
    case Authorized
    case Rejected(failure: Failure)

  enum AuthorizationResult:
    case Authorized
    case Blocked(target: EditingTarget, owner: EditorId, alias: EditorAlias)
    case Rejected(failure: Failure)

  enum Failure:
    case StaleSession
    case ObsoleteConnection
    case StaleTransition
    case StaleGrant
