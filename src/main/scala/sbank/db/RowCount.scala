package sbank.db

import cats.syntax.all.*
import cats.MonadThrow

import skunk.data.Completion

/**
  * A change by key touched another number of rows than it can, which is a bug.
  */
final class UnexpectedRowCount(completion: Completion)
    extends IllegalStateException(s"Expected to change one row, but got $completion")

/**
  * Checks for an `UPDATE` by primary key, which changes one row or none.
  */
private[db] object RowCount {

  /**
    * `false` if there is no such row, or it isn't the caller's.
    */
  def oneOrNone[F[_]: MonadThrow](completion: Completion): F[Boolean] = completion match {
    case Completion.Update(1) => true.pure[F]
    case Completion.Update(0) => false.pure[F]
    case other                => UnexpectedRowCount(other).raiseError[F, Boolean]
  }

  def one[F[_]: MonadThrow](completion: Completion): F[Unit] = completion match {
    case Completion.Update(1) => ().pure[F]
    case other                => UnexpectedRowCount(other).raiseError[F, Unit]
  }

}
