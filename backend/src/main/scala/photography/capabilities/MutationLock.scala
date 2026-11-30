package photography.capabilities

import cats.effect.kernel.{Concurrent, MonadCancelThrow}
import cats.effect.std.Mutex
import cats.syntax.all.*

final class MutationLock[F[_]: MonadCancelThrow] private (mutex: Mutex[F]):
  def runExclusive[A](operation: F[A]): F[A] = mutex.lock.surround(operation)

object MutationLock:
  def create[F[_]: Concurrent]: F[MutationLock[F]] = Mutex[F].map(fromMutex(_))

  def fromMutex[F[_]: MonadCancelThrow](mutex: Mutex[F]): MutationLock[F] = new MutationLock(mutex)
