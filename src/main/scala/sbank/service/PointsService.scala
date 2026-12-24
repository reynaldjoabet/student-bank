package sbank.service

import java.time.Instant

import cats.effect.*
import cats.syntax.all.*

import sbank.db.{Education, Points as PointsRepo}
import sbank.domain.*

/**
  * Points engine.
  *
  *   - **Cashback on purchases**: 1 point per dollar spent (`Earn`).
  *   - **Education rewards**: when a video is marked complete, the user receives
  *     `EducationVideo.pointsReward` points (idempotent — second completion yields nothing).
  *   - **Redemption**: convert points to a card credit at a configurable rate (e.g. 100 points =
  *     $1.00).
  */
trait PointsService[F[_]] {

  def awardForPurchase(
      userId: UserId,
      txId: TransactionId,
      purchaseMinor: Long
  ): F[Unit]

  def awardForVideo(
      userId: UserId,
      videoId: EducationVideoId
  ): F[Either[PointsService.Error, Points]]

  def redeem(
      userId: UserId,
      points: Points,
      ontoCard: CardId
  ): F[Either[PointsService.Error, Long]]

  def balance(userId: UserId): F[Long]

}

object PointsService {

  enum Error derives CanEqual {
    case VideoNotFound, AlreadyRewarded, ProgressIncomplete, InsufficientPoints, CardNotFound
  }

  /**
    * 100 points = $1.00. Tune by region / promo.
    */
  private val PointsPerCent = 100

  def make[F[_]: Async](
      points: PointsRepo[F],
      education: Education[F]
  ): PointsService[F] = new PointsService[F] {

    def awardForPurchase(
        userId: UserId,
        txId: TransactionId,
        purchaseMinor: Long
    ): F[Unit] = {
      val pts =
        (purchaseMinor.abs / 100).max(0) // 1 pt per dollar, ignoring cents
      if (pts == 0) Async[F].unit
      else
        Async[F]
          .delay(Instant.now())
          .flatMap(now =>
            points
              .earnForPurchase(
                PointsLedger(
                  id = PointsLedgerId.assume(Uuids.timeOrdered()),
                  userId = userId,
                  kind = PointsEventKind.Earn,
                  amount = sbank.domain.Points.assume(pts),
                  centsValue = pts * 100 / PointsPerCent,
                  relatedTransactionId = Some(txId),
                  relatedVideoId = None,
                  note = Some(Title.assume(s"Cashback on tx ${txId.value}")),
                  createdAt = now
                )
              )
              .void
          )
    }

    def awardForVideo(
        userId: UserId,
        videoId: EducationVideoId
    ): F[Either[Error, Points]] =
      education.find(videoId).flatMap {
        case None    => Async[F].pure(Left(Error.VideoNotFound))
        case Some(v) =>
          for {
            now   <- Async[F].delay(Instant.now())
            entry = PointsLedger(
                      id = PointsLedgerId.assume(Uuids.timeOrdered()),
                      userId = userId,
                      kind = PointsEventKind.Earn,
                      amount = v.pointsReward,
                      centsValue = v.pointsReward.value * 100 / PointsPerCent,
                      relatedTransactionId = None,
                      relatedVideoId = Some(videoId),
                      note = Some(Title.assume(s"Education reward: ${v.title.value}".take(200))),
                      createdAt = now
                    )
            claimed <- points.rewardVideo(videoId, entry)
            result  <- if (claimed) Async[F].pure(Right(v.pointsReward))
                      else whyNotRewarded(userId, videoId).map(Left(_))
          } yield result
      }

    private def whyNotRewarded(userId: UserId, videoId: EducationVideoId): F[Error] =
      education.progress(userId, videoId).map {
        case Some(p) if p.rewardedAt.isDefined => Error.AlreadyRewarded
        case _                                 => Error.ProgressIncomplete
      }

    def redeem(
        userId: UserId,
        ptsAmount: Points,
        ontoCard: CardId
    ): F[Either[Error, Long]] =
      for {
        now  <- Async[F].delay(Instant.now())
        cents = ptsAmount.value * 100 / PointsPerCent
        entry = PointsLedger(
                  id = PointsLedgerId.assume(Uuids.timeOrdered()),
                  userId = userId,
                  kind = PointsEventKind.Redeem,
                  amount = ptsAmount,
                  centsValue = cents,
                  relatedTransactionId = None,
                  relatedVideoId = None,
                  note = Some(Title.assume(s"Redeem to card ${ontoCard.value}")),
                  createdAt = now
                )
        result <- points.redeem(ontoCard, entry)
      } yield result match {
        case PointsRepo.Redemption.Redeemed           => Right(cents)
        case PointsRepo.Redemption.InsufficientPoints => Left(Error.InsufficientPoints)
        case PointsRepo.Redemption.CardNotFound       => Left(Error.CardNotFound)
      }

    def balance(userId: UserId): F[Long] = points.balanceFor(userId)
  }

}
