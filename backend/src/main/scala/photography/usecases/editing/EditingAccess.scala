package photography.usecases.editing

import cats.effect.kernel.MonadCancelThrow
import cats.syntax.all.*
import photography.capabilities.MutationLock
import photography.domain.editing.*
import photography.domain.album.{AlbumId, ChapterId, PhotoId}
import photography.ports.photo.PhotoPlacementRepository
import photography.ports.photo.PhotoPlacementRepository.TargetResult
import photography.ports.album.AlbumCompositionRepository
import photography.ports.album.AlbumCompositionRepository.OpeningResult
import photography.usecases.editing.EditorSessionManager.{AuthorizationResult, ConnectionAuthorizationResult}

trait EditingAccess[F[_]]:
  def run[A](connection: EditorConnection, protection: EditingAccess.Protection, maybeGrant: Option[GrantId])(write: F[A]): F[EditingAccess.Result[A]]

object EditingAccess:
  def make[F[_]: MonadCancelThrow](
      sessions: EditorSessionManager[F],
      membership: AlbumCompositionRepository.MembershipRead[F],
      photoTargets: PhotoPlacementRepository.TargetRead[F],
      mutationLock: MutationLock[F]
  ): EditingAccess[F] = new LiveEditingAccess(sessions, membership, photoTargets, mutationLock)

  final private class LiveEditingAccess[F[_]: MonadCancelThrow](
      sessions: EditorSessionManager[F],
      membership: AlbumCompositionRepository.MembershipRead[F],
      photoTargets: PhotoPlacementRepository.TargetRead[F],
      mutationLock: MutationLock[F]
  ) extends EditingAccess[F]:
    override def run[A](connection: EditorConnection, protection: Protection, maybeGrant: Option[GrantId])(write: F[A]): F[Result[A]] =
      mutationLock.runExclusive:
        MonadCancelThrow[F].uncancelable: _ =>
          protection match
            case Protection.ActiveTab =>
              sessions.authorizeConnection(connection).flatMap:
                case ConnectionAuthorizationResult.Authorized       => write.map(Result.Completed(_))
                case ConnectionAuthorizationResult.Rejected(reason) => Result.Rejected[A](reason).pure[F]
            case Protection.OwnAlbumOpening(album) =>
              admitOpening(connection, album, maybeChapter = None, maybeGrant)(write)
            case Protection.OwnChapterOpening(album, chapter) =>
              admitOpening(connection, album, maybeChapter = chapter.some, maybeGrant)(write)
            case Protection.OwnPhotoSpread(chapter, photo) =>
              sessions.authorizeConnection(connection).flatMap:
                case ConnectionAuthorizationResult.Rejected(reason) => Result.Rejected[A](reason).pure[F]
                case ConnectionAuthorizationResult.Authorized       =>
                  photoTargets.findTarget(chapter, photo).flatMap:
                    case TargetResult.Found(Some(target)) => admit(connection, target, maybeGrant)(write)
                    case TargetResult.Found(None)         => complete(sessions.authorizeAffected(connection, Set.empty, maybeGrant))(write)
                    case TargetResult.PhotoNotFound       => Result.PhotoNotFound[A]().pure[F]
                    case TargetResult.Failed              => Result.Failed[A]().pure[F]
            case Protection.OwnSpread(spread)      => admit(connection, spread, maybeGrant)(write)
            case Protection.ChangeSpreads(spreads) =>
              complete(sessions.authorizeAffected(connection, spreads, maybeGrant))(write)

    private def admitOpening[A](
        connection: EditorConnection,
        album: AlbumId,
        maybeChapter: Option[ChapterId],
        maybeGrant: Option[GrantId]
    )(write: F[A]) =
      sessions.authorizeConnection(connection).flatMap:
        case ConnectionAuthorizationResult.Rejected(reason) => Result.Rejected[A](reason).pure[F]
        case ConnectionAuthorizationResult.Authorized       =>
          membership.readOpening(album, maybeChapter).flatMap:
            case OpeningResult.Found(spread)   => admit(connection, EditingTarget.Spread(spread), maybeGrant)(write)
            case OpeningResult.AlbumNotFound   => Result.AlbumNotFound[A]().pure[F]
            case OpeningResult.ChapterNotFound => Result.ChapterNotFound[A]().pure[F]
            case _: OpeningResult.Failed       => Result.Failed[A]().pure[F]

    private def admit[A](connection: EditorConnection, spread: EditingTarget, maybeGrant: Option[GrantId])(write: F[A]) =
      val authorization = maybeGrant match
        case Some(grant) => sessions.authorizeTarget(connection, spread, grant)
        case None        => AuthorizationResult.Rejected(EditorSessionManager.Failure.StaleGrant).pure[F]
      complete(authorization)(write)

    private def complete[A](authorization: F[AuthorizationResult])(write: F[A]) =
      authorization.flatMap:
        case AuthorizationResult.Authorized       => write.map(Result.Completed(_))
        case AuthorizationResult.Rejected(reason) => Result.Rejected[A](reason).pure[F]
        case blocked: AuthorizationResult.Blocked => Result.Blocked[A](blocked.owner, blocked.alias).pure[F]

  enum Protection:
    case ActiveTab
    case OwnSpread(spread: EditingTarget)
    case OwnAlbumOpening(album: AlbumId)
    case OwnChapterOpening(album: AlbumId, chapter: ChapterId)
    case OwnPhotoSpread(chapter: ChapterId, photo: PhotoId)
    case ChangeSpreads(spreads: Set[EditingTarget])

  enum Result[A]:
    case Completed(value: A)
    case Rejected(reason: EditorSessionManager.Failure)
    case Blocked(owner: EditorId, alias: EditorAlias)
    case AlbumNotFound()
    case ChapterNotFound()
    case PhotoNotFound()
    case Failed()
