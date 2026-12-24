package sbank.db

import cats.effect.{Concurrent, Resource}
import cats.syntax.all.*

import sbank.domain.*
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

trait Notifications[F[_]] {

  def upsertPref(p: NotificationPref): F[Unit]
  def prefsFor(userId: UserId): F[List[NotificationPref]]
  def insertEvent(e: NotificationEvent): F[NotificationEvent]
  def listFor(userId: UserId, limit: Int): F[List[NotificationEvent]]

  /**
    * `false` if this user has no such notification. Reading it again keeps the first time.
    */
  def markRead(userId: UserId, id: NotificationId, at: java.time.Instant): F[Boolean]

}

object Notifications {

  import Codecs.{
    notificationEvent as eventC,
    notificationId as eventIdC,
    notificationPref as prefC,
    userId as userIdC
  }

  def make[F[_]: Concurrent](pool: Resource[F, Session[F]]): Notifications[F] =
    new Notifications[F] {

      def upsertPref(p: NotificationPref): F[Unit] =
        pool.use(_.prepare(Q.upsertPref).flatMap(_.execute(p))).void

      def prefsFor(userId: UserId): F[List[NotificationPref]] =
        pool.use(
          _.prepare(Q.prefsFor).flatMap(_.stream(userId, 32).compile.toList)
        )

      def insertEvent(e: NotificationEvent): F[NotificationEvent] =
        pool.use(_.prepare(Q.insertEvent).flatMap(_.unique(e)))

      def listFor(userId: UserId, limit: Int): F[List[NotificationEvent]] =
        pool.use(
          _.prepare(Q.listFor).flatMap(
            _.stream((userId, limit), 64).compile.toList
          )
        )

      def markRead(userId: UserId, id: NotificationId, at: java.time.Instant): F[Boolean] =
        pool.use(
          _.prepare(Q.markRead)
            .flatMap(_.execute((at.atOffset(java.time.ZoneOffset.UTC), id, userId)))
            .flatMap(RowCount.oneOrNone)
        )
    }

  private object Q {

    val upsertPref: Command[NotificationPref] =
      sql"""INSERT INTO notification_prefs (user_id, kind, channel, enabled)
            VALUES ($prefC)
            ON CONFLICT (user_id, kind, channel) DO UPDATE SET enabled = EXCLUDED.enabled""".command

    val prefsFor: Query[UserId, NotificationPref] =
      sql"""SELECT user_id, kind, channel, enabled FROM notification_prefs
            WHERE user_id = $userIdC ORDER BY kind, channel""".query(prefC)

    val insertEvent: Query[NotificationEvent, NotificationEvent] =
      sql"""INSERT INTO notification_events (id, user_id, kind, title, body, channel,
                                              delivered_at, read_at, created_at)
            VALUES ($eventC)
            RETURNING id, user_id, kind, title, body, channel, delivered_at, read_at, created_at"""
        .query(eventC)

    val listFor: Query[(UserId, Int), NotificationEvent] =
      sql"""SELECT id, user_id, kind, title, body, channel, delivered_at, read_at, created_at
            FROM notification_events WHERE user_id = $userIdC
            ORDER BY created_at DESC LIMIT $int4""".query(eventC)

    val markRead: Command[(java.time.OffsetDateTime, NotificationId, UserId)] =
      sql"""UPDATE notification_events SET read_at = COALESCE(read_at, $timestamptz)
            WHERE id = $eventIdC AND user_id = $userIdC""".command

  }

}
