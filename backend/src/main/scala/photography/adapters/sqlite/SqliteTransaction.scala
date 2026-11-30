package photography.adapters.sqlite

import cats.effect.{Async, Ref}
import cats.syntax.all.*
import org.typelevel.doobie.{ConnectionIO, Transactor}
import org.typelevel.doobie.implicits.*
import photography.capabilities.Transaction
import photography.capabilities.Transaction.{WritePlan, WriteResult}

object SqliteTransaction:
  def make[F[_]: Async](transactor: Transactor[F]): SqliteTransaction[F] = new SqliteTransaction(transactor)

  private[sqlite] enum CommitFailure:
    case Start(cause: Throwable)
    case Acknowledgement(cause: Throwable)
    case Other(cause: Throwable)

  final private class TransactionStageFailure(val failure: CommitFailure, cause: Throwable) extends RuntimeException(cause)

final class SqliteTransaction[F[_]: Async] private (transactor: Transactor[F]) extends Transaction.Checked[ConnectionIO, F]:
  import SqliteTransaction.{CommitFailure, TransactionStageFailure}

  override def run[A](program: ConnectionIO[A]): F[A]     = program.transact(transactor)
  override def resolve[A](program: ConnectionIO[A]): F[A] = program.transact(transactor)

  private[sqlite] def commit[A](program: ConnectionIO[A]): F[Either[CommitFailure, A]] =
    val begin = transactor.strategy.before.handleErrorWith: cause =>
      new TransactionStageFailure(CommitFailure.Start(cause), cause).raiseError[ConnectionIO, Unit]
    val acknowledge = transactor.strategy.after.handleErrorWith: cause =>
      new TransactionStageFailure(CommitFailure.Acknowledgement(cause), cause).raiseError[ConnectionIO, Unit]
    val transaction = Transactor.before.set(transactor, begin)
    program.transact(Transactor.after.set(transaction, acknowledge)).attempt.map: commitResult =>
      commitResult.leftMap:
        case stage: TransactionStageFailure => stage.failure
        case cause                          => CommitFailure.Other(cause)

  override def runCheckedWrite[A](check: ConnectionIO[WritePlan[ConnectionIO, A]]): F[WriteResult[A]] =
    Ref.of[F, Boolean](false).flatMap: writeAwaitsCommit =>
      val execute = transactor.liftF: lift =>
        check.flatMap:
          case WritePlan.Skip(result)     => result.pure[ConnectionIO]
          case WritePlan.Proceed(program) => program <* lift(writeAwaitsCommit.set(true))
      execute.attempt.flatMap:
        case Right(result) => WriteResult.Completed(result).pure[F]
        case Left(failure) =>
          writeAwaitsCommit.get.map: awaitsCommit =>
            if awaitsCommit then WriteResult.Uncertain[A](failure) else WriteResult.Failed[A](failure)
