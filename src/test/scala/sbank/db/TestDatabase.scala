package sbank.db

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import java.util.UUID

import scala.concurrent.duration.*
import scala.util.Using

import cats.effect.{IO, Resource}

import javax.sql.DataSource
import org.postgresql.ds.PGSimpleDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import org.typelevel.otel4s.metrics.MeterProvider
import org.typelevel.otel4s.trace.TracerProvider
import sbank.config.*
import skunk.Session

/**
  * Databases with the tables of `schema.sql`, on a PostgreSQL that this JVM starts once, in Docker.
  */
object TestDatabase {

  private given TracerProvider[IO] = TracerProvider.noop[IO]
  private given MeterProvider[IO]  = MeterProvider.noop[IO]

  private val User     = "postgres"
  private val Password = UUID.randomUUID().toString // Docker opens the port to the local network
  private val Template = "sbank"
  private val count    = AtomicInteger()

  // By tag and digest, so that it doesn't change by itself. Nothing proposes updates: do it with
  // the PostgreSQL version.
  private val Image =
    "postgres:19.0-alpine@sha256:6b82e2d3451fb17269ec8993e3aaad8e02f8d729c8c207a0a3cb83a3e938b6b8"

  // Testcontainers removes it when this JVM ends, even if that is a crash.
  private lazy val server: PostgreSQLContainer = {
    val container =
      PostgreSQLContainer(DockerImageName.parse(Image).asCompatibleSubstituteFor("postgres"))
        .withUsername(User)
        .withDatabaseName(User)
        .withPassword(Password)
    // Without fsync, which only protects against a crash; many tests connect at once.
    container.setCommand("postgres", "-c", "fsync=off", "-c", "max_connections=300")
    container.start()
    container
  }

  // Copying a finished database is much faster than creating the tables for each test.
  private lazy val template: String = {
    val schema = Using.resource(getClass.getResourceAsStream("/db/schema.sql")) { in =>
      String(in.readAllBytes(), StandardCharsets.UTF_8)
    }
    onServer(s"CREATE DATABASE $Template")
    // Twice, because the script says it can be run again.
    execute(Template, schema)
    execute(Template, schema)
    // A database with a connection can't be copied, so nobody may connect to this one any more.
    onServer(s"ALTER DATABASE $Template WITH ALLOW_CONNECTIONS false")
    Template
  }

  /**
    * Starts the server. The first start on a computer downloads the image, which can take longer
    * than a test may.
    */
  def start: IO[Unit] = IO.blocking(synchronized { val _ = template })

  /**
    * The configuration for a new, empty database, which is dropped afterwards.
    */
  def config: Resource[IO, DbConfig] =
    Resource
      .make(IO.blocking(create()))(name =>
        IO.blocking(onServer(s"DROP DATABASE $name WITH (FORCE)"))
      )
      .evalMap(name => IO.fromEither(dbConfig(name).left.map(IllegalArgumentException(_))))

  /**
    * The application's own pool on a new, empty database.
    */
  def pool: Resource[IO, Resource[IO, Session[IO]]] = config.flatMap(poolOf)

  def poolOf(config: DbConfig): Resource[IO, Resource[IO, Session[IO]]] =
    Database.pool[IO](config)

  private def create(): String = synchronized {
    val name = s"test_${count.incrementAndGet()}"
    onServer(s"CREATE DATABASE $name TEMPLATE $template")
    name
  }

  private def dbConfig(database: String): Either[String, DbConfig] =
    for {
      host <- NonEmptyString.either(server.getHost)
      port <- PortNumber.either(server.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT))
      pass <- NonEmptyString.either(Password)
      name <- NonEmptyString.either(database)
    } yield DbConfig(
      host = host,
      port = port,
      user = NonEmptyString("postgres"),
      password = Some(pass),
      database = name,
      ssl = SslMode.Disable,
      poolMin = NonNegativeInt(0),
      poolMax = PositiveInt(8),
      connectTimeout = 5.seconds,
      socketTimeout = 30.seconds,
      statementTimeout = 20.seconds,
      lockTimeout = 5.seconds,
      idleInTransactionTimeout = 1.minute,
      idleTimeout = 10.minutes,
      maxLifetime = 30.minutes,
      leakDetectionThreshold = 2.minutes,
      applicationName = NonEmptyString("student-bank-test")
    )

  private def onServer(sql: String): Unit = execute(User, sql)

  private def execute(database: String, sql: String): Unit =
    Using.resource(dataSource(database).getConnection()) { connection =>
      Using.resource(connection.createStatement()) { statement =>
        val _ = statement.execute(sql)
      }
    }

  private def dataSource(database: String): DataSource = {
    val source = PGSimpleDataSource()
    source.setServerNames(Array(server.getHost))
    source.setPortNumbers(Array(server.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)))
    source.setDatabaseName(database)
    source.setUser(User)
    source.setPassword(Password)
    source
  }

}
