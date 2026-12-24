package sbank.service

import java.time.Instant

import cats.effect.*
import cats.syntax.all.*

import sbank.db.Users
import sbank.domain.*
import com.password4j.Password

trait Auth[F[_]] {

  def signup(
      email: Email,
      phone: PhoneE164,
      password: String,
      fullName: FullName
  ): F[Either[Auth.Error, User]]

  def login(email: Email, password: String): F[Either[Auth.Error, User]]

}

object Auth {

  enum Error derives CanEqual {
    case EmailTaken, PhoneTaken, PasswordTooWeak, InvalidCredentials
  }

  def make[F[_]: Sync](users: Users[F]): Auth[F] = new Auth[F] {

    def signup(
        email: Email,
        phone: PhoneE164,
        password: String,
        fullName: FullName
    ): F[Either[Error, User]] =
      validatePassword(password) match {
        case Left(err) => Sync[F].pure(Left(err))
        case Right(_)  =>
          users.findByEmail(email).flatMap {
            case Some(_) => Sync[F].pure(Left(Error.EmailTaken))
            case None    =>
              for {
                hash <- Sync[F].blocking(
                          Password
                            .hash(password)
                            .`with`(com.password4j.AlgorithmFinder.getBcryptInstance)
                            .getResult
                        )
                now <- Sync[F].delay(Instant.now())
                u    = User(
                      id = UserId.assume(Uuids.timeOrdered()),
                      email = email,
                      phone = phone,
                      passwordHash = PasswordHash.assume(hash),
                      fullName = fullName,
                      ssnHash = None,
                      ssnLast4 = None,
                      dateOfBirth = None,
                      kycStatus = KycStatus.NotStarted,
                      cachedCreditScore = None,
                      cachedCreditScoreAt = None,
                      createdAt = now
                    )
                saved <- users.create(u)
              } yield saved.leftMap {
                case Users.Taken.Phone => Error.PhoneTaken
                // A new user has no SSN yet, so this is the email.
                case Users.Taken.Email | Users.Taken.Ssn => Error.EmailTaken
              }
          }
      }

    def login(email: Email, password: String): F[Either[Error, User]] =
      users.findByEmail(email).flatMap {
        case None    => Sync[F].pure(Left(Error.InvalidCredentials))
        case Some(u) =>
          // Slow on purpose, so not on the threads that serve requests.
          Sync[F]
            .blocking(
              Password
                .check(password, u.passwordHash.value)
                .`with`(com.password4j.AlgorithmFinder.getBcryptInstance)
            )
            .map(matches => if (matches) Right(u) else Left(Error.InvalidCredentials))
      }
  }

  private def validatePassword(p: String): Either[Error, Unit] =
    if (p.length < 8 || !p.exists(_.isDigit) || !p.exists(_.isLetter))
      Left(Error.PasswordTooWeak)
    else Right(())

}
