package sbank.service

import java.time.Instant

import cats.effect.*
import cats.syntax.all.*

import sbank.db.{Cards, Users}
import sbank.domain.*
import sbank.external.Galileo

/**
  * Card application + lifecycle.
  *
  * Credit-line decisioning is driven by the cached FICO score. Anything under 580 is rejected; up
  * to 720 gets a starter $500 line; 720+ gets $2_000. The thresholds live in one place so the
  * policy can be tuned without changes to the Galileo wiring.
  */
trait CardService[F[_]] {

  def apply(userId: UserId): F[Either[CardService.Error, Card]]

  /**
    * Only the user's own card; anyone else's is `CardNotFound`.
    */
  def activate(userId: UserId, cardId: CardId): F[Either[CardService.Error, Unit]]
  def freeze(userId: UserId, cardId: CardId): F[Either[CardService.Error, Unit]]

}

object CardService {

  enum Error derives CanEqual {
    case UserNotFound, KycRequired, NoCreditScore, Underwriting, CardNotFound
  }

  def make[F[_]: Async](
      users: Users[F],
      cards: Cards[F],
      galileo: Galileo[F]
  ): CardService[F] = new CardService[F] {

    def apply(userId: UserId): F[Either[Error, Card]] =
      users.find(userId).flatMap {
        case None                                         => Async[F].pure(Left(Error.UserNotFound))
        case Some(u) if u.kycStatus != KycStatus.Approved =>
          Async[F].pure(Left(Error.KycRequired))
        case Some(u) =>
          u.cachedCreditScore match {
            case None        => Async[F].pure(Left(Error.NoCreditScore))
            case Some(score) =>
              underwrite(score) match {
                case None        => Async[F].pure(Left(Error.Underwriting))
                case Some(terms) =>
                  for {
                    issued <- galileo.issueCard(
                                userId,
                                u.fullName,
                                "(student address)"
                              )
                    now <- Async[F].delay(Instant.now())
                    card = Card(
                             id = CardId.assume(Uuids.timeOrdered()),
                             userId = userId,
                             galileoPrn = issued.prn,
                             token = issued.token,
                             brand = issued.brand,
                             last4 = issued.last4,
                             expiry = issued.expiry,
                             status = CardStatus.Issued,
                             creditLimit = terms.limit,
                             balanceMinor = 0L,
                             aprBps = terms.apr,
                             issuedAt = Some(now),
                             createdAt = now
                           )
                    saved <- cards.insert(card)
                    _     <- galileo.setCreditLimit(issued.prn, terms.limit)
                  } yield Right(saved)
              }
          }
      }

    def activate(userId: UserId, cardId: CardId): F[Either[Error, Unit]] =
      change(userId, cardId, CardStatus.Active)(galileo.activate)

    def freeze(userId: UserId, cardId: CardId): F[Either[Error, Unit]] =
      change(userId, cardId, CardStatus.Frozen)(galileo.freeze)

    private def change(userId: UserId, cardId: CardId, status: CardStatus)(
        atGalileo: GalileoPrn => F[Unit]
    ): F[Either[Error, Unit]] =
      cards.find(userId, cardId).flatMap {
        case None    => Async[F].pure(Left(Error.CardNotFound))
        case Some(c) =>
          atGalileo(c.galileoPrn) *> cards
            .setStatus(userId, cardId, status)
            .map(found => if (found) Right(()) else Left(Error.CardNotFound))
      }
  }

  /**
    * Underwriting policy. Centralised so it can be A/B'd or replaced wholesale.
    */
  private final case class Terms(limit: CreditLimit, apr: AprBps)

  private def underwrite(score: CreditScore): Option[Terms] =
    score.value match {
      case s if s < 580 => None
      case s if s < 660 =>
        Some(
          Terms(CreditLimit(50_000), AprBps(2_999))
        ) // $500 limit, 29.99% APR
      case s if s < 720 =>
        Some(
          Terms(CreditLimit(100_000), AprBps(2_499))
        ) // $1,000 / 24.99%
      case _ =>
        Some(
          Terms(CreditLimit(200_000), AprBps(1_999))
        ) // $2,000 / 19.99%
    }

}
