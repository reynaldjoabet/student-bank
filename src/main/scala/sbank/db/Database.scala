package sbank.db

import javax.net.ssl.SNIHostName

import scala.concurrent.duration.FiniteDuration

import cats.effect.std.Console
import cats.effect.{Resource, Temporal}

import fs2.io.net.tls.TLSParameters
import fs2.io.net.{Network, SocketOption}
import org.typelevel.otel4s.metrics.MeterProvider
import org.typelevel.otel4s.trace.TracerProvider
import sbank.config.{DbConfig, SslMode}
import skunk.{SSL, Session}

object Database {

  /**
    * The connection pool. The server enforces the time limits, so a slow query, a lock that isn't
    * released or a forgotten transaction can't keep a connection.
    *
    * Skunk's own read timeout stays off: it also counts while a connection is idle in the pool, and
    * would close every connection that isn't used for that long.
    */
  def pool[F[_]: {Temporal, TracerProvider, MeterProvider, Network, Console}](
      cfg: DbConfig
  ): Resource[F, Resource[F, Session[F]]] =
    Session
      .Builder[F]
      .withHost(cfg.host.value)
      .withPort(cfg.port.value)
      .withCredentials(Session.Credentials(cfg.user.value, cfg.password.map(_.value)))
      .withDatabase(cfg.database.value)
      .withSSL(ssl(cfg))
      .withSocketOptions(SocketOption.keepAlive(true) :: Session.DefaultSocketOptions)
      .withConnectionParameters(Session.DefaultConnectionParameters ++ parameters(cfg))
      .pooled(cfg.poolMax.value)

  private def parameters(cfg: DbConfig): Map[String, String] = {
    def millis(limit: FiniteDuration): String = limit.toMillis.toString
    Map(
      "application_name"                    -> cfg.applicationName.value,
      "statement_timeout"                   -> millis(cfg.statementTimeout),
      "lock_timeout"                        -> millis(cfg.lockTimeout),
      "idle_in_transaction_session_timeout" -> millis(cfg.idleInTransactionTimeout)
    )
  }

  /**
    * As in libpq: up to `require` the connection is encrypted but the certificate isn't checked, and
    * only `verify-full` also checks that it was issued for this host.
    */
  private def ssl(cfg: DbConfig): SSL = cfg.ssl match {
    case SslMode.Disable                => SSL.None
    case SslMode.Allow | SslMode.Prefer => SSL.Trusted.withFallback(true)
    case SslMode.Require                => SSL.Trusted
    case SslMode.VerifyCa               => SSL.System
    case SslMode.VerifyFull             =>
      // The socket only knows the address, so the name to check comes from here.
      SSL.System.withTLSParameters(
        TLSParameters(
          endpointIdentificationAlgorithm = Some("HTTPS"),
          serverNames = Some(List(SNIHostName(cfg.host.value)))
        )
      )
  }

}
