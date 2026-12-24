package sbank.service

import java.time.{Instant, LocalDate}

import cats.effect.*
import cats.syntax.all.*

import sbank.db.TaxDocs
import sbank.domain.*
import sbank.external.BlobStorage

/**
  * Tax-document management. Documents themselves live in blob storage; the row in `tax_documents`
  * just carries a [[BlobRef]]. The mobile app downloads via a short-lived signed URL — the actual
  * PDF is then cached on-device for the "available offline" requirement.
  */
trait TaxDocService[F[_]] {

  def publish(
      userId: UserId,
      taxYear: Int,
      documentType: String,
      bytes: Array[Byte],
      issuedOn: LocalDate
  ): F[TaxDocument]

  def list(userId: UserId): F[List[TaxDocument]]

  /**
    * `None` if this user has no such document.
    */
  def signedUrlFor(userId: UserId, id: TaxDocumentId, ttlSeconds: Int): F[Option[String]]

}

object TaxDocService {

  def make[F[_]: Async](
      taxDocs: TaxDocs[F],
      blob: BlobStorage[F]
  ): TaxDocService[F] =
    new TaxDocService[F] {

      def publish(
          userId: UserId,
          taxYear: Int,
          docType: String,
          bytes: Array[Byte],
          issuedOn: LocalDate
      ): F[TaxDocument] =
        for {
          now <- Async[F].delay(Instant.now())
          ref <- Async[F].fromEither(
                   BlobRef
                     .either(
                       s"users/${userId.value}/${taxYear}_${docType}_${Uuids.random().toString.take(8)}.pdf"
                     )
                     .leftMap(IllegalArgumentException(_))
                 )
          _  <- blob.put(ref, bytes, "application/pdf")
          doc = TaxDocument(
                  id = TaxDocumentId.assume(Uuids.timeOrdered()),
                  userId = userId,
                  taxYear = taxYear,
                  documentType = docType,
                  blobRef = ref,
                  issuedOn = issuedOn,
                  createdAt = now
                )
          saved <- taxDocs.insert(doc)
        } yield saved

      def list(userId: UserId): F[List[TaxDocument]] =
        taxDocs.listFor(userId)

      def signedUrlFor(
          userId: UserId,
          id: TaxDocumentId,
          ttlSeconds: Int
      ): F[Option[String]] =
        taxDocs
          .find(userId, id)
          .flatMap(_.traverse(d => blob.signedUrl(d.blobRef, ttlSeconds)))
    }

}
