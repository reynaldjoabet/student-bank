package sbank.db

import java.time.temporal.ChronoUnit
import java.time.{Instant, LocalDate}

import scala.concurrent.duration.*

import cats.effect.{IO, Resource}
import cats.syntax.all.*

import munit.CatsEffectSuite
import sbank.config.SslMode
import sbank.domain.*
import sbank.service.PointsService
import skunk.codec.all.{int4, text}
import skunk.implicits.*
import skunk.Session

final class RepositoriesSpec extends CatsEffectSuite {

  override def munitIOTimeout: Duration = 2.minutes

  // Not part of the first test, whose time limit a download of the image could exceed.
  override def beforeAll(): Unit = TestDatabase.start.unsafeRunSync()

  // PostgreSQL stores microseconds.
  private val now = Instant.parse("2026-12-24T10:00:00.123456Z")

  private final class Repositories(val pool: Resource[IO, Session[IO]]) {

    val users         = Users.make[IO](pool)
    val cards         = Cards.make[IO](pool)
    val transactions  = CardTransactions.make[IO](pool)
    val loans         = Loans.make[IO](pool)
    val accounts      = LinkedAccounts.make[IO](pool)
    val autoPays      = AutoPays.make[IO](pool)
    val points        = Points.make[IO](pool)
    val education     = Education.make[IO](pool)
    val taxDocs       = TaxDocs.make[IO](pool)
    val notifications = Notifications.make[IO](pool)
    val pointsService = PointsService.make[IO](points, education)

    def user(n: Int): IO[User] = {
      val u = User(
        UserId.assume(Uuids.timeOrdered()),
        Email.assume(s"user$n@example.com"),
        PhoneE164.assume(f"+1555555$n%04d"),
        PasswordHash("hash"),
        FullName("Ada Lovelace"),
        None,
        None,
        None,
        KycStatus.NotStarted,
        None,
        None,
        now
      )
      users.create(u).map(assertEquals(_, Right(u))).as(u)
    }

    def card(owner: User, n: Int): IO[Card] = {
      val c = Card(
        CardId.assume(Uuids.timeOrdered()),
        owner.id,
        GalileoPrn.assume(f"$n%012d"),
        CardToken("tok_1"),
        CardBrand("VISA"),
        Last4("4242"),
        CardExpiry("12/30"),
        CardStatus.Issued,
        CreditLimit(50_000),
        0L,
        AprBps(2_999),
        Some(now),
        now
      )
      cards.insert(c).map(assertEquals(_, c)).as(c)
    }

    def transaction(card: Card): IO[CardTransaction] = {
      val t = CardTransaction(
        TransactionId.assume(Uuids.timeOrdered()),
        card.id,
        TransactionKind.Purchase,
        AmountMinor.assume(-10_000L),
        CurrencyCode.USD,
        Some(Title("Bookshop")),
        now,
        TransactionStatus.Posted,
        Some("ref")
      )
      transactions.insert(t).map(assertEquals(_, t)).as(t)
    }

    def video: IO[EducationVideo] = {
      val v = EducationVideo(
        EducationVideoId.assume(Uuids.timeOrdered()),
        YoutubeVideoId("dQw4w9WgXcQ"),
        Title("Credit basics"),
        Body("How credit works"),
        60,
        sbank.domain.Points(50),
        now
      )
      education.upsertVideo(v).map(assertEquals(_, v)).as(v)
    }

    def progress(user: User, video: EducationVideo, seconds: Int, completed: Boolean) =
      education.saveProgress(
        WatchProgress(
          WatchProgressId.assume(Uuids.timeOrdered()),
          user.id,
          video.id,
          seconds,
          completed,
          None
        )
      )

    def balanceOf(owner: User, card: Card): IO[Option[Long]] =
      cards.find(owner.id, card.id).map(_.map(_.balanceMinor))

  }

  private def withDatabase(name: String)(body: Repositories => IO[Unit])(using munit.Location) =
    test(name)(TestDatabase.pool.use(pool => body(Repositories(pool))))

  // ---- connection ----

  test("the pool uses the configured database and time limits") {
    TestDatabase.config.use { config =>
      TestDatabase.poolOf(config).use { pool =>
        val settings = sql"""SELECT concat_ws(' ', current_database(), current_setting('application_name'),
                               current_setting('statement_timeout'), current_setting('lock_timeout'),
                               current_setting('idle_in_transaction_session_timeout'))""".query(text)
        pool
          .use(_.unique(settings))
          .assertEquals(s"${config.database.value} student-bank-test 20s 5s 1min")
      }
    }
  }

  test("ssl = require doesn't fall back to an unencrypted connection") {
    TestDatabase.config.use { config =>
      TestDatabase
        .poolOf(config.copy(ssl = SslMode.Require))
        .use(_.use(_.unique(sql"SELECT 1".query(int4))))
        .attempt
        .map(result => assert(result.isLeft, result))
    }
  }

  // ---- every table is written and read back ----

  withDatabase("rows come back as they were stored") { db =>
    for {
      user    <- db.user(1)
      card    <- db.card(user, 1)
      tx      <- db.transaction(card)
      loan     = Loan(
               LoanId.assume(Uuids.timeOrdered()),
               user.id,
               LoanKind.Student,
               PositiveAmount(100_000),
               AprBps(799),
               12,
               LoanStatus.PaidOff,
               100_000L,
               now,
               None
             )
      account  = LinkedBankAccount(
                  LinkedAccountId.assume(Uuids.timeOrdered()),
                  user.id,
                  RoutingNumber("021000021"),
                  Last4("1234"),
                  FullName("Ada Lovelace"),
                  None,
                  now
                )
      autoPay  = AutoPay(
                  AutoPayId.assume(Uuids.timeOrdered()),
                  user.id,
                  card.id,
                  account.id,
                  AutoPayCadence.BiWeekly,
                  PositiveAmount(2_500),
                  LocalDate.of(2026, 12, 24),
                  true
                )
      document = TaxDocument(
                   TaxDocumentId.assume(Uuids.timeOrdered()),
                   user.id,
                   2026,
                   "1098-E",
                   BlobRef("users/1/2026.pdf"),
                   LocalDate.of(2027, 1, 31),
                   now
                 )
      event    = NotificationEvent(
                NotificationId.assume(Uuids.timeOrdered()),
                user.id,
                NotificationKind.EducationNew,
                Title("New video"),
                Body("Watch it"),
                NotificationChannel.Push,
                Some(now),
                None,
                now
              )
      pref     = NotificationPref(user.id, NotificationKind.Support, NotificationChannel.Sms, false)
      _       <- db.users.find(user.id).assertEquals(Some(user))
      _       <- db.users.findByEmail(user.email).assertEquals(Some(user))
      _       <- db.cards.listFor(user.id).assertEquals(List(card))
      _       <- db.transactions.listFor(user.id, card.id, 10).assertEquals(List(tx))
      _       <- db.loans.insert(loan).assertEquals(loan)
      _       <- db.loans.listFor(user.id).assertEquals(List(loan))
      _       <- db.accounts.add(account).assertEquals(account)
      _       <- db.accounts.listFor(user.id).assertEquals(List(account))
      _       <- db.autoPays.insert(autoPay).assertEquals(autoPay)
      _       <- db.autoPays.listFor(user.id).assertEquals(List(autoPay))
      _       <- db.autoPays.dueOn(autoPay.nextRunOn, 10).assertEquals(List(autoPay))
      _       <- db.autoPays.dueOn(autoPay.nextRunOn.minusDays(1), 10).assertEquals(Nil)
      _       <- db.taxDocs.insert(document).assertEquals(document)
      _       <- db.taxDocs.listFor(user.id).assertEquals(List(document))
      _       <- db.notifications.insertEvent(event).assertEquals(event)
      _       <- db.notifications.listFor(user.id, 10).assertEquals(List(event))
      _       <- db.notifications.upsertPref(pref)
      _       <- db.notifications.upsertPref(pref.copy(enabled = true))
      _       <- db.notifications.prefsFor(user.id).assertEquals(List(pref.copy(enabled = true)))
      video   <- db.video
      _       <- db.education.find(video.id).assertEquals(Some(video))
      _       <- db.education.listVideos(10).assertEquals(List(video))
    } yield ()
  }

  // ---- unique values ----

  withDatabase("an email, phone or SSN that is taken is reported, not thrown") { db =>
    val ssn   = SsnHash.assume("a" * 64)
    val last4 = SsnLast4("6789")
    def kyc(user: User) =
      db.users.updateKyc(user.id, KycStatus.Approved, Some(ssn), Some(last4), None)
    for {
      first  <- db.user(1)
      second <- db.user(2)
      newId   = UserId.assume(Uuids.timeOrdered())
      _      <- db.users
             .create(first.copy(id = newId, phone = PhoneE164("+15555559999")))
             .assertEquals(Left(Users.Taken.Email))
      _      <- db.users
             .create(first.copy(id = newId, email = Email("other@example.com")))
             .assertEquals(Left(Users.Taken.Phone))
      _      <- kyc(first).assertEquals(Right(()))
      _      <- kyc(second).assertEquals(Left(Users.Taken.Ssn))
      _      <- db.users.find(second.id).map(_.map(_.kycStatus)).assertEquals(Some(KycStatus.NotStarted))
    } yield ()
  }

  withDatabase("a change to a user that doesn't exist fails") { db =>
    db.users
      .cacheCreditScore(UserId.assume(Uuids.timeOrdered()), CreditScore(700), now)
      .intercept[UnexpectedRowCount]
      .void
  }

  // ---- other users' rows ----

  withDatabase("another user's card can't be read or changed") { db =>
    for {
      owner <- db.user(1)
      other <- db.user(2)
      card  <- db.card(owner, 1)
      _     <- db.transaction(card)
      _     <- db.cards.find(other.id, card.id).assertEquals(None)
      _     <- db.cards.setStatus(other.id, card.id, CardStatus.Frozen).assertEquals(false)
      _     <- db.transactions.listFor(other.id, card.id, 10).assertEquals(Nil)
      _     <- db.cards.find(owner.id, card.id).assertEquals(Some(card))
      _     <- db.cards.setStatus(owner.id, card.id, CardStatus.Frozen).assertEquals(true)
      _     <- db.cards.find(owner.id, card.id).map(_.map(_.status)).assertEquals(Some(CardStatus.Frozen))
    } yield ()
  }

  withDatabase("only the card's owner can dispute a transaction") { db =>
    def dispute(tx: CardTransaction, user: User) = Dispute(
      DisputeId.assume(Uuids.timeOrdered()),
      tx.id,
      user.id,
      Body("Not mine"),
      DisputeStatus.Open,
      now,
      None
    )
    for {
      owner <- db.user(1)
      other <- db.user(2)
      card  <- db.card(owner, 1)
      tx    <- db.transaction(card)
      _     <- db.transactions.openDispute(dispute(tx, other)).assertEquals(None)
      mine   = dispute(tx, owner)
      _     <- db.transactions.openDispute(mine).assertEquals(Some(mine))
      _     <- db.transactions.listDisputes(owner.id, 10).assertEquals(List(mine))
      _     <- db.transactions.listDisputes(other.id, 10).assertEquals(Nil)
    } yield ()
  }

  withDatabase("another user's tax document and notification stay out of reach") { db =>
    val document = (user: User) =>
      TaxDocument(
        TaxDocumentId.assume(Uuids.timeOrdered()),
        user.id,
        2026,
        "1099-INT",
        BlobRef("a.pdf"),
        LocalDate.of(2027, 1, 31),
        now
      )
    val event = (user: User) =>
      NotificationEvent(
        NotificationId.assume(Uuids.timeOrdered()),
        user.id,
        NotificationKind.Support,
        Title("Hello"),
        Body("Hello"),
        NotificationChannel.Email,
        None,
        None,
        now
      )
    for {
      owner <- db.user(1)
      other <- db.user(2)
      doc   <- db.taxDocs.insert(document(owner))
      note  <- db.notifications.insertEvent(event(owner))
      _     <- db.taxDocs.find(other.id, doc.id).assertEquals(None)
      _     <- db.taxDocs.find(owner.id, doc.id).assertEquals(Some(doc))
      _     <- db.notifications.markRead(other.id, note.id, now).assertEquals(false)
      _     <- db.notifications.listFor(owner.id, 1).map(_.map(_.readAt)).assertEquals(List(None))
      _     <- db.notifications.markRead(owner.id, note.id, now).assertEquals(true)
      _     <- db.notifications.markRead(owner.id, note.id, now.plus(1, ChronoUnit.DAYS)).assertEquals(true)
      _     <- db.notifications.listFor(owner.id, 1).map(_.map(_.readAt)).assertEquals(List(Some(now)))
    } yield ()
  }

  // ---- points ----

  withDatabase("a purchase earns points once") { db =>
    for {
      user <- db.user(1)
      card <- db.card(user, 1)
      tx   <- db.transaction(card)
      _    <- List.fill(10)(()).parTraverse_(_ =>
             db.pointsService.awardForPurchase(user.id, tx.id, 10_000L)
           )
      _    <- db.points.balanceFor(user.id).assertEquals(100L)
    } yield ()
  }

  withDatabase("a video rewards a user once, however often it is completed") { db =>
    for {
      user    <- db.user(1)
      video   <- db.video
      _       <- db.progress(user, video, 30, completed = false)
      _       <- db.pointsService
             .awardForVideo(user.id, video.id)
             .assertEquals(Left(PointsService.Error.ProgressIncomplete))
      _       <- db.progress(user, video, 60, completed = true)
      results <- List.fill(10)(()).parTraverse(_ => db.pointsService.awardForVideo(user.id, video.id))
      _        = assertEquals(results.count(_.isRight), 1)
      _       <- db.progress(user, video, 60, completed = true)
      _       <- db.pointsService
             .awardForVideo(user.id, video.id)
             .assertEquals(Left(PointsService.Error.AlreadyRewarded))
      _       <- db.points.balanceFor(user.id).assertEquals(50L)
    } yield ()
  }

  withDatabase("progress is never taken back") { db =>
    for {
      user  <- db.user(1)
      video <- db.video
      _     <- db.progress(user, video, 60, completed = true)
      late  <- db.progress(user, video, 10, completed = false)
    } yield assertEquals((late.secondsWatched, late.completed), (60, true))
  }

  withDatabase("points can't be spent twice at the same time") { db =>
    for {
      user    <- db.user(1)
      card    <- db.card(user, 1)
      tx      <- db.transaction(card)
      _       <- db.pointsService.awardForPurchase(user.id, tx.id, 10_000L)
      results <- List.fill(10)(()).parTraverse(_ =>
                   db.pointsService.redeem(user.id, sbank.domain.Points(60), card.id)
                 )
      _        = assertEquals(results.count(_ == Right(60L)), 1)
      _        = assertEquals(results.count(_ == Left(PointsService.Error.InsufficientPoints)), 9)
      _       <- db.points.balanceFor(user.id).assertEquals(40L)
      _       <- db.balanceOf(user, card).assertEquals(Some(-60L))
    } yield ()
  }

  withDatabase("points can't be redeemed onto another user's card, and are kept") { db =>
    for {
      user  <- db.user(1)
      other <- db.user(2)
      mine  <- db.card(user, 1)
      card  <- db.card(other, 2)
      tx    <- db.transaction(mine)
      _     <- db.pointsService.awardForPurchase(user.id, tx.id, 10_000L)
      _     <- db.pointsService
             .redeem(user.id, sbank.domain.Points(60), card.id)
             .assertEquals(Left(PointsService.Error.CardNotFound))
      _     <- db.points.balanceFor(user.id).assertEquals(100L)
      _     <- db.balanceOf(other, card).assertEquals(Some(0L))
    } yield ()
  }

}
