package photography.usecases.editing

import cats.effect.kernel.MonadCancelThrow
import cats.effect.std.Mutex
import cats.syntax.all.*
import photography.domain.album.AlbumId
import photography.domain.album.ChapterId
import photography.domain.album.PhotoId
import photography.domain.editing.*
import photography.ports.album.AlbumCompositionRepository
import photography.ports.album.AlbumCompositionRepository.OpeningResult
import photography.ports.photo.PhotoPlacementRepository
import photography.ports.photo.PhotoPlacementRepository.TargetResult
import photography.usecases.editing.EditorSessionManager.AuthorizationResult
import photography.usecases.editing.EditorSessionManager.ConnectionAuthorizationResult

trait EditingGuard[F[_]]:
  def runAuthorized[A](
      connection: EditorConnection,
      protection: EditingGuard.Protection,
      maybeGrant: Option[GrantId]
  )(write: F[A]): F[EditingGuard.Result[A]]

object EditingGuard:
  def make[F[_]: MonadCancelThrow: Mutex](
      sessions: EditorSessionManager[F],
      membership: AlbumCompositionRepository.MembershipReader[F],
      placementTargets: PhotoPlacementRepository.TargetReader[F]
  ): EditingGuard[F] = new LiveEditingGuard(sessions, membership, placementTargets)

  final private class LiveEditingGuard[F[_]: MonadCancelThrow: Mutex](
      sessions: EditorSessionManager[F],
      membership: AlbumCompositionRepository.MembershipReader[F],
      placementTargets: PhotoPlacementRepository.TargetReader[F]
  ) extends EditingGuard[F]:
    override def runAuthorized[A](connection: EditorConnection, protection: Protection, maybeGrant: Option[GrantId])(write: F[A]): F[Result[A]] =
      summon[Mutex[F]].lock.surround:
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
                  placementTargets.findTarget(chapter, photo).flatMap:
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
