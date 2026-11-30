package photography.capabilities

trait Transaction[Db[_], F[_]]:
  def run[A](program: Db[A]): F[A]
  def resolve[A](program: Db[A]): F[A]

object Transaction:
  def apply[Db[_], F[_]](using transaction: Transaction[Db, F]): Transaction[Db, F] = transaction

  trait Checked[Db[_], F[_]] extends Transaction[Db, F]:
    def runCheckedWrite[A](check: Db[WritePlan[Db, A]]): F[WriteResult[A]]

  enum WritePlan[Db[_], A]:
    case Skip(value: A)
    case Proceed(program: Db[A])

  enum WriteResult[A]:
    case Completed(value: A)
    case Failed(cause: Throwable)
    case Uncertain(cause: Throwable)
