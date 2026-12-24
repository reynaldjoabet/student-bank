package sbank.db

import cats.effect.*
import cats.syntax.all.*

import sbank.domain.*
import skunk.*
import skunk.syntax.all.sql

trait CardTransactions[F[_]] {

  def insert(t: CardTransaction): F[CardTransaction]

  /**
    * The newest transactions of this user's card; none if the card is someone else's.
    */
  def listFor(userId: UserId, cardId: CardId, limit: Int): F[List[CardTransaction]]
  def setStatus(id: TransactionId, status: TransactionStatus): F[Unit]

  /**
    * `None` if the disputed transaction isn't on one of the user's own cards.
    */
  def openDispute(d: Dispute): F[Option[Dispute]]
  def listDisputes(userId: UserId, limit: Int): F[List[Dispute]]

}

object CardTransactions {

  import Codecs.{
    cardId as cardIdC,
    dispute as disputeC,
    transaction as txC,
    transactionId as txIdC,
    transactionStatus as statusC,
    userId as userIdC
  }
  import skunk.codec.all.{bool, int4}

  def make[F[_]: Concurrent](
      pool: Resource[F, Session[F]]
  ): CardTransactions[F] =
    new CardTransactions[F] {

      def insert(t: CardTransaction): F[CardTransaction] =
        pool.use(_.prepare(Q.insertTx).flatMap(_.unique(t)))

      def listFor(userId: UserId, cardId: CardId, limit: Int): F[List[CardTransaction]] =
        pool.use(
          _.prepare(Q.listFor).flatMap(
            _.stream((cardId, userId, limit), 256).compile.toList
          )
        )

      def setStatus(id: TransactionId, status: TransactionStatus): F[Unit] =
        pool.use(_.prepare(Q.setStatus).flatMap(_.execute((status, id))).flatMap(RowCount.one))

      // A transaction never moves to another card, nor a card to another user, so
      // the answer of the first query can't become wrong before the insert.
      def openDispute(d: Dispute): F[Option[Dispute]] =
        pool.use { session =>
          session.prepare(Q.ownsTx).flatMap(_.unique((d.transactionId, d.userId))).flatMap {
            case true  => session.prepare(Q.insertDispute).flatMap(_.unique(d)).map(Some(_))
            case false => none[Dispute].pure[F]
          }
        }

      def listDisputes(userId: UserId, limit: Int): F[List[Dispute]] =
        pool.use(
          _.prepare(Q.listDisputes).flatMap(_.stream((userId, limit), 64).compile.toList)
        )
    }

  private object Q {

    val insertTx: Query[CardTransaction, CardTransaction] =
      sql"""INSERT INTO card_transactions (id, card_id, kind, amount_minor, currency, merchant,
                                            occurred_at, status, galileo_ref)
            VALUES ($txC)
            RETURNING id, card_id, kind, amount_minor, currency, merchant,
                      occurred_at, status, galileo_ref""".query(txC)

    val listFor: Query[(CardId, UserId, Int), CardTransaction] =
      sql"""SELECT id, card_id, kind, amount_minor, currency, merchant,
                   occurred_at, status, galileo_ref
            FROM card_transactions t
            WHERE card_id = $cardIdC
              AND EXISTS (SELECT 1 FROM cards c WHERE c.id = t.card_id AND c.user_id = $userIdC)
            ORDER BY occurred_at DESC LIMIT $int4""".query(txC)

    val setStatus: Command[(TransactionStatus, TransactionId)] =
      sql"UPDATE card_transactions SET status = $statusC WHERE id = $txIdC".command

    val ownsTx: Query[(TransactionId, UserId), Boolean] =
      sql"""SELECT EXISTS (
              SELECT 1 FROM card_transactions t JOIN cards c ON c.id = t.card_id
              WHERE t.id = $txIdC AND c.user_id = $userIdC
            )""".query(bool)

    val insertDispute: Query[Dispute, Dispute] =
      sql"""INSERT INTO disputes (id, transaction_id, user_id, reason, status, opened_at, resolved_at)
            VALUES ($disputeC)
            RETURNING id, transaction_id, user_id, reason, status, opened_at, resolved_at"""
        .query(disputeC)

    val listDisputes: Query[(UserId, Int), Dispute] =
      sql"""SELECT id, transaction_id, user_id, reason, status, opened_at, resolved_at
            FROM disputes WHERE user_id = $userIdC ORDER BY opened_at DESC LIMIT $int4"""
        .query(disputeC)

  }

}
