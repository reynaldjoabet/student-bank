package sbank.db

import cats.effect.{Concurrent, Resource}
import cats.syntax.all.*

import sbank.domain.*
import skunk.*
import skunk.implicits.*

trait TaxDocs[F[_]] {

  def insert(d: TaxDocument): F[TaxDocument]
  def listFor(userId: UserId): F[List[TaxDocument]]

  /**
    * The document, if it is this user's.
    */
  def find(userId: UserId, id: TaxDocumentId): F[Option[TaxDocument]]

}

object TaxDocs {

  import Codecs.{taxDocument as docC, taxDocumentId as docIdC, userId as userIdC}

  def make[F[_]: Concurrent](pool: Resource[F, Session[F]]): TaxDocs[F] =
    new TaxDocs[F] {

      def insert(d: TaxDocument): F[TaxDocument] =
        pool.use(_.prepare(Q.insert).flatMap(_.unique(d)))
      def listFor(userId: UserId): F[List[TaxDocument]] =
        pool.use(
          _.prepare(Q.listFor).flatMap(_.stream(userId, 32).compile.toList)
        )
      def find(userId: UserId, id: TaxDocumentId): F[Option[TaxDocument]] =
        pool.use(_.prepare(Q.byId).flatMap(_.option((id, userId))))
    }

  private object Q {

    val insert: Query[TaxDocument, TaxDocument] =
      sql"""INSERT INTO tax_documents (id, user_id, tax_year, document_type, blob_ref, issued_on, created_at)
            VALUES ($docC)
            RETURNING id, user_id, tax_year, document_type, blob_ref, issued_on, created_at"""
        .query(docC)

    val listFor: Query[UserId, TaxDocument] =
      sql"""SELECT id, user_id, tax_year, document_type, blob_ref, issued_on, created_at
            FROM tax_documents WHERE user_id = $userIdC ORDER BY tax_year DESC, issued_on DESC"""
        .query(docC)

    val byId: Query[(TaxDocumentId, UserId), TaxDocument] =
      sql"""SELECT id, user_id, tax_year, document_type, blob_ref, issued_on, created_at
            FROM tax_documents WHERE id = $docIdC AND user_id = $userIdC""".query(docC)

  }

}
