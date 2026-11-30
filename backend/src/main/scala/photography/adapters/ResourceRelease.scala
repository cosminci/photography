package photography.adapters

import cats.Eq
import cats.effect.{Resource, Sync}
import cats.syntax.all.*

private[adapters] object ResourceRelease:
  private given Eq[Object] = Eq.fromUniversalEquals

  def preservePrimaryFailure[F[_]: Sync](release: F[Unit], exit: Resource.ExitCase): F[Unit] =
    release.handleErrorWith: error =>
      exit match
        case Resource.ExitCase.Errored(primary) => Sync[F].delay(if (primary: Object) =!= (error: Object) then primary.addSuppressed(error))
        case Resource.ExitCase.Succeeded | Resource.ExitCase.Canceled => error.raiseError[F, Unit]
