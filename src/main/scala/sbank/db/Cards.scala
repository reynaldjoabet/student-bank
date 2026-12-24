package sbank.db

import cats.effect.*
import cats.syntax.all.*

import sbank.domain.*
import skunk.*
import skunk.implicits.*

trait Cards[F[_]] {

  def insert(c: Card): F[Card]

  /**
    * The card, if it is this user's.
    */
  def find(userId: UserId, id: CardId): F[Option[Card]]
  def listFor(userId: UserId): F[List[Card]]

  /**
    * `false` if this user has no such card.
    */
  def setStatus(userId: UserId, id: CardId, status: CardStatus): F[Boolean]

}

object Cards {

  import Codecs.{card as cardC, cardId as cardIdC, cardStatus as statusC, userId as userIdC}

  def make[F[_]: Concurrent](pool: Resource[F, Session[F]]): Cards[F] =
    new Cards[F] {

      def insert(c: Card): F[Card] =
        pool.use(_.prepare(Q.insert).flatMap(_.unique(c)))
      def find(userId: UserId, id: CardId): F[Option[Card]] =
        pool.use(_.prepare(Q.byId).flatMap(_.option((id, userId))))
      def listFor(userId: UserId): F[List[Card]] =
        pool.use(
          _.prepare(Q.listFor).flatMap(_.stream(userId, 16).compile.toList)
        )
      def setStatus(userId: UserId, id: CardId, status: CardStatus): F[Boolean] =
        pool.use(
          _.prepare(Q.setStatus)
            .flatMap(_.execute((status, id, userId)))
            .flatMap(RowCount.oneOrNone)
        )
    }

  private object Q {

    val insert: Query[Card, Card] =
      sql"""INSERT INTO cards (id, user_id, galileo_prn, token, brand, last4, expiry, status,
                                credit_limit, balance_minor, apr_bps, issued_at, created_at)
            VALUES ($cardC)
            RETURNING id, user_id, galileo_prn, token, brand, last4, expiry, status,
                      credit_limit, balance_minor, apr_bps, issued_at, created_at"""
        .query(cardC)

    val byId: Query[(CardId, UserId), Card] =
      sql"""SELECT id, user_id, galileo_prn, token, brand, last4, expiry, status,
                   credit_limit, balance_minor, apr_bps, issued_at, created_at
            FROM cards WHERE id = $cardIdC AND user_id = $userIdC""".query(cardC)

    val listFor: Query[UserId, Card] =
      sql"""SELECT id, user_id, galileo_prn, token, brand, last4, expiry, status,
                   credit_limit, balance_minor, apr_bps, issued_at, created_at
            FROM cards WHERE user_id = $userIdC ORDER BY created_at""".query(
        cardC
      )

    val setStatus: Command[(CardStatus, CardId, UserId)] =
      sql"UPDATE cards SET status = $statusC WHERE id = $cardIdC AND user_id = $userIdC".command

  }

}
