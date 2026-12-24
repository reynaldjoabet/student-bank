package sbank.db

import java.time.Instant

import cats.effect.*
import cats.syntax.all.*

import sbank.domain.*
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

trait Users[F[_]] {

  def create(u: User): F[Either[Users.Taken, User]]
  def find(id: UserId): F[Option[User]]
  def findByEmail(email: Email): F[Option[User]]
  def findBySsnHash(hash: SsnHash): F[Option[User]]

  def updateKyc(
      id: UserId,
      status: KycStatus,
      ssnHash: Option[SsnHash],
      ssnLast4: Option[SsnLast4],
      dob: Option[java.time.LocalDate]
  ): F[Either[Users.Taken, Unit]]

  def cacheCreditScore(id: UserId, score: CreditScore, at: Instant): F[Unit]

}

object Users {

  /**
    * A value that has to be unique belongs to another user already.
    */
  enum Taken derives CanEqual { case Email, Phone, Ssn }

  import Codecs.{
    creditScore,
    email as emailC,
    kycStatus,
    ssnHash,
    ssnLast4,
    user as userC,
    userId as userIdC
  }

  def make[F[_]: Concurrent](pool: Resource[F, Session[F]]): Users[F] =
    new Users[F] {

      def create(u: User): F[Either[Taken, User]] =
        orTaken(pool.use(_.prepare(Q.insert).flatMap(_.unique(u))))
      def find(id: UserId): F[Option[User]] =
        pool.use(_.prepare(Q.byId).flatMap(_.option(id)))
      def findByEmail(e: Email): F[Option[User]] =
        pool.use(_.prepare(Q.byEmail).flatMap(_.option(e)))
      def findBySsnHash(h: SsnHash): F[Option[User]] =
        pool.use(_.prepare(Q.bySsn).flatMap(_.option(h)))

      def updateKyc(
          id: UserId,
          status: KycStatus,
          ssnH: Option[SsnHash],
          ssnL: Option[SsnLast4],
          dob: Option[java.time.LocalDate]
      ): F[Either[Taken, Unit]] =
        orTaken(
          pool.use(
            _.prepare(Q.setKyc)
              .flatMap(_.execute((status, ssnH, ssnL, dob, id)))
              .flatMap(RowCount.one)
          )
        )

      def cacheCreditScore(
          id: UserId,
          score: CreditScore,
          at: Instant
      ): F[Unit] =
        pool.use(
          _.prepare(Q.cacheScore)
            .flatMap(_.execute((score, at.atOffset(java.time.ZoneOffset.UTC), id)))
            .flatMap(RowCount.one)
        )

      // The unique constraints decide, not a query before the write: two requests at
      // once would both find the value free.
      private def orTaken[A](write: F[A]): F[Either[Taken, A]] =
        write.map(_.asRight[Taken]).recoverWith {
          case error @ SqlState.UniqueViolation(violation) =>
            violation.constraintName match {
              case Some("users_email_key")    => Taken.Email.asLeft[A].pure[F]
              case Some("users_phone_key")    => Taken.Phone.asLeft[A].pure[F]
              case Some("users_ssn_hash_key") => Taken.Ssn.asLeft[A].pure[F]
              case _                          => error.raiseError[F, Either[Taken, A]]
            }
        }
    }

  private object Q {

    val insert: Query[User, User] =
      sql"""INSERT INTO users (id, email, phone, password_hash, full_name, ssn_hash, ssn_last4,
                                date_of_birth, kyc_status, cached_credit_score, cached_credit_score_at, created_at)
            VALUES ($userC)
            RETURNING id, email, phone, password_hash, full_name, ssn_hash, ssn_last4,
                      date_of_birth, kyc_status, cached_credit_score, cached_credit_score_at, created_at"""
        .query(userC)

    val byId: Query[UserId, User] =
      sql"""SELECT id, email, phone, password_hash, full_name, ssn_hash, ssn_last4,
                   date_of_birth, kyc_status, cached_credit_score, cached_credit_score_at, created_at
            FROM users WHERE id = $userIdC""".query(userC)

    val byEmail: Query[Email, User] =
      sql"""SELECT id, email, phone, password_hash, full_name, ssn_hash, ssn_last4,
                   date_of_birth, kyc_status, cached_credit_score, cached_credit_score_at, created_at
            FROM users WHERE email = $emailC""".query(userC)

    val bySsn: Query[SsnHash, User] =
      sql"""SELECT id, email, phone, password_hash, full_name, ssn_hash, ssn_last4,
                   date_of_birth, kyc_status, cached_credit_score, cached_credit_score_at, created_at
            FROM users WHERE ssn_hash = $ssnHash""".query(userC)

    val setKyc: Command[
      (
          KycStatus,
          Option[SsnHash],
          Option[SsnLast4],
          Option[java.time.LocalDate],
          UserId
      )
    ] =
      sql"""UPDATE users
            SET kyc_status = $kycStatus,
                ssn_hash   = ${ssnHash.opt},
                ssn_last4  = ${ssnLast4.opt},
                date_of_birth = ${date.opt}
            WHERE id = $userIdC""".command

    val cacheScore: Command[(CreditScore, java.time.OffsetDateTime, UserId)] =
      sql"""UPDATE users
            SET cached_credit_score = $creditScore, cached_credit_score_at = $timestamptz
            WHERE id = $userIdC""".command

  }

}
