package sbank.db

import java.time.ZoneOffset

import cats.effect.{Concurrent, Resource}
import cats.syntax.all.*

import sbank.domain.*
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

trait Points[F[_]] {

  /**
    * Adds the points earned with a purchase. `false` if this purchase has already earned some, so a
    * repeated request changes nothing.
    */
  def earnForPurchase(entry: PointsLedger): F[Boolean]

  /**
    * Marks the watched video as rewarded and adds the points, both or neither. `false` if there was
    * nothing to claim: the video isn't completed, or it is rewarded already.
    */
  def rewardVideo(videoId: EducationVideoId, entry: PointsLedger): F[Boolean]

  /**
    * Takes the points and lowers the balance of the user's card by `entry.centsValue`, both or
    * neither.
    */
  def redeem(ontoCard: CardId, entry: PointsLedger): F[Points.Redemption]

  def listFor(userId: UserId, limit: Int): F[List[PointsLedger]]
  def balanceFor(userId: UserId): F[Long]

}

object Points {

  enum Redemption derives CanEqual { case Redeemed, InsufficientPoints, CardNotFound }

  import Codecs.{
    cardId as cardIdC,
    educationVideoId as videoIdC,
    pointsLedger as ledgerC,
    userId as userIdC
  }

  def make[F[_]: Concurrent](pool: Resource[F, Session[F]]): Points[F] =
    new Points[F] {

      def earnForPurchase(entry: PointsLedger): F[Boolean] =
        pool.use(
          _.prepare(Q.earnOnce).flatMap(_.execute(entry)).flatMap {
            case data.Completion.Insert(count) => (count == 1).pure[F]
            case other                         => UnexpectedRowCount(other).raiseError[F, Boolean]
          }
        )

      // Of several requests at once, the UPDATE lets only one through.
      def rewardVideo(videoId: EducationVideoId, entry: PointsLedger): F[Boolean] =
        inTransaction { session =>
          for {
            claim  <- session.prepare(Q.claimReward)
            result <- claim.execute(
                        (entry.createdAt.atOffset(ZoneOffset.UTC), entry.userId, videoId)
                      )
            claimed <- RowCount.oneOrNone(result)
            _       <- insert(session, entry).whenA(claimed)
          } yield claimed
        }

      // The lock makes redemptions of one user wait for each other. Without it, two at
      // once would both see the full balance and spend it twice.
      def redeem(ontoCard: CardId, entry: PointsLedger): F[Redemption] =
        inTransaction { session =>
          for {
            _       <- session.prepare(Q.lockUser).flatMap(_.option(entry.userId))
            balance <- session.prepare(Q.balanceFor).flatMap(_.unique(entry.userId))
            result  <-
              if (balance < entry.amount.value) Redemption.InsufficientPoints.pure[F]
              else
                for {
                  credit   <- session.prepare(Q.creditCard)
                  update   <- credit.execute((entry.centsValue, ontoCard, entry.userId))
                  credited <- RowCount.oneOrNone(update)
                  _        <- insert(session, entry).whenA(credited)
                } yield if (credited) Redemption.Redeemed else Redemption.CardNotFound
          } yield result
        }

      def listFor(userId: UserId, limit: Int): F[List[PointsLedger]] =
        pool.use(
          _.prepare(Q.listFor).flatMap(
            _.stream((userId, limit), 64).compile.toList
          )
        )

      /**
        * Balance is computed as the signed sum of the ledger:
        *   - `earn` and positive `adjustment` add
        *   - `redeem` subtracts
        *
        * Conservatively clamps below at 0 (a ledger that goes negative is a bug upstream — but we'd
        * rather report 0 than a confusing negative balance).
        */
      def balanceFor(userId: UserId): F[Long] =
        pool
          .use(_.prepare(Q.balanceFor).flatMap(_.unique(userId)))
          .map(_.max(0L))

      private def insert(session: Session[F], entry: PointsLedger): F[Unit] =
        session.prepare(Q.insert).flatMap(_.execute(entry)).void

      private def inTransaction[A](body: Session[F] => F[A]): F[A] =
        pool.use(session => session.transaction.surround(body(session)))
    }

  private object Q {

    val insert: Command[PointsLedger] =
      sql"""INSERT INTO points_ledger (id, user_id, kind, amount, cents_value, related_transaction_id,
                                        related_video_id, note, created_at)
            VALUES ($ledgerC)""".command

    // Uses the unique index points_earned_tx_key.
    val earnOnce: Command[PointsLedger] =
      sql"""INSERT INTO points_ledger (id, user_id, kind, amount, cents_value, related_transaction_id,
                                        related_video_id, note, created_at)
            VALUES ($ledgerC)
            ON CONFLICT (related_transaction_id)
              WHERE kind = 'earn' AND related_transaction_id IS NOT NULL
              DO NOTHING""".command

    val claimReward: Command[(java.time.OffsetDateTime, UserId, EducationVideoId)] =
      sql"""UPDATE watch_progress SET rewarded_at = $timestamptz
            WHERE user_id = $userIdC AND video_id = $videoIdC
              AND completed AND rewarded_at IS NULL""".command

    // NO KEY: rows that refer to this user can still be inserted meanwhile.
    val lockUser: Query[UserId, UserId] =
      sql"SELECT id FROM users WHERE id = $userIdC FOR NO KEY UPDATE".query(userIdC)

    val creditCard: Command[(Long, CardId, UserId)] =
      sql"""UPDATE cards SET balance_minor = balance_minor - $int8
            WHERE id = $cardIdC AND user_id = $userIdC""".command

    val listFor: Query[(UserId, Int), PointsLedger] =
      sql"""SELECT id, user_id, kind, amount, cents_value, related_transaction_id,
                   related_video_id, note, created_at
            FROM points_ledger WHERE user_id = $userIdC
            ORDER BY created_at DESC LIMIT $int4""".query(ledgerC)

    val balanceFor: Query[UserId, Long] =
      sql"""SELECT COALESCE(SUM(CASE
                                  WHEN kind = 'redeem' THEN -amount
                                  ELSE amount
                                END), 0)::bigint
            FROM points_ledger WHERE user_id = $userIdC""".query(int8)

  }

}
