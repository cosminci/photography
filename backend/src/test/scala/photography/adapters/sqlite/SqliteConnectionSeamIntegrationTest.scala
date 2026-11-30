package photography.adapters.sqlite

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.flywaydb.core.Flyway
import org.sqlite.{SQLiteConnection, SQLiteDataSource, SQLiteErrorCode, SQLiteException}
import org.typelevel.doobie.{ConnectionIO, Fragment, Transactor}
import org.typelevel.doobie.implicits.*
import photography.app.config.SqliteConfig
import photography.capabilities.Transaction.{WritePlan, WriteResult}
import photography.domain.album.AlbumId
import java.util.UUID

import java.nio.file.{Files, Path}
import java.sql.Connection

final class SqliteConnectionSeamIntegrationTest extends CatsEffectSuite:
  private val recentAlbumsQuery =
    sql"""SELECT id, year, title, synopsis, CASE WHEN typeof(authors) = 'integer' THEN authors ELSE 0 END, created_at_ms
           FROM album ORDER BY created_at_ms DESC, id DESC LIMIT 6"""
  private val indexedReads = Vector(
    (recentAlbumsQuery, "album_created_at_id"),
    (sql"SELECT country_id FROM chapter_country WHERE chapter_id = 'chapter' ORDER BY position", "sqlite_autoindex_chapter_country_2"),
    (sql"SELECT id FROM photo WHERE chapter_id = 'chapter' ORDER BY id", "photo_chapter_id"),
    (sql"SELECT chapter_id FROM chapter_camera WHERE camera_id = 'camera'", "chapter_camera_camera"),
    (sql"SELECT chapter_id FROM chapter_camera_lens WHERE lens_id = 'lens'", "chapter_camera_lens_lens"),
    (sql"SELECT id FROM spread_photo_slot WHERE spread_id = 'spread'", "spread_photo_slot_spread"),
    (sql"SELECT id FROM spread_text_slot WHERE spread_id = 'spread'", "spread_text_slot_spread")
  )

  test("should index ordered inventory and saved ownership lookups without temporary sorting"):
    buildTransactor.use: xa =>
      indexedReads.traverse_ { case (query, expectedIndex) =>
        (Fragment.const("EXPLAIN QUERY PLAN") ++ query).query[(Int, Int, Int, String)].to[Vector].transact(xa).map: plan =>
          val details = plan.map { case (_, _, _, detail) => detail }
          assert(details.exists(_.contains(expectedIndex)), s"Expected $expectedIndex for $query: $details")
          assert(!details.exists(_.contains("USE TEMP B-TREE")), s"Unexpected temporary sorting for $query: $details")
      }

  test("should enforce foreign keys on every pooled connection"):
    buildTransactor.use: xa =>
      (xa.connect(xa.kernel), xa.connect(xa.kernel)).tupled.use { case (first, second) =>
        val distinctConnections = IO.blocking:
          val firstIdentity  = System.identityHashCode(first.unwrap(classOf[SQLiteConnection]))
          val secondIdentity = System.identityHashCode(second.unwrap(classOf[SQLiteConnection]))
          firstIdentity =!= secondIdentity
        val connections = Vector(first, second)

        distinctConnections.flatMap: distinct =>
          assert(distinct)
          connections.traverse_ { connection =>
            val held         = Transactor.fromConnection[IO](connection, logHandler = None)
            val invalidWrite = sql"INSERT INTO cover (album_id, spine_owner) VALUES ('missing', 'front')".update.run

            for
              enabled        <- sql"PRAGMA foreign_keys".query[Int].unique.transact(held)
              rejectedResult <- invalidWrite.transact(held).attempt
            yield
              assertEquals(enabled, 1)
              rejectedResult match
                case Left(error: SQLiteException) => assertEquals(error.getResultCode, SQLiteErrorCode.SQLITE_CONSTRAINT_FOREIGNKEY)
                case unexpectedResult             => fail(s"Expected a foreign-key constraint rejection, obtained $unexpectedResult")
          }
      }

  test("should count both spread ownership kinds using owner indexes rather than scanning other albums"):
    val query = SqliteAlbumQueries.selectInteriorSpreadCount(AlbumId(new UUID(0L, 1L)))

    buildTransactor.use: xa =>
      (Fragment.const("EXPLAIN QUERY PLAN") ++ query).query[(Int, Int, Int, String)].to[Vector].transact(xa).map: plan =>
        val details = plan.map { case (_, _, _, detail) => detail }
        assert(details.exists(_.contains("(album_id=?)")), s"Missing indexed album lookup: $details")
        assert(details.exists(_.contains("(chapter_id=?)")), s"Missing indexed chapter spread lookup: $details")
        assertEquals(details.filter(_.startsWith("SCAN ")), Vector("SCAN CONSTANT ROW"))

  test("should report a write as uncertain only when it may have committed"):
    buildTransactor.use: xa =>
      val unavailable   = new IllegalStateException("SQLite unavailable")
      val noConnection  = Resource.eval(unavailable.raiseError[IO, Connection])
      val cannotConnect = Transactor((), _ => noConnection, xa.interpret, xa.strategy)
      val cannotBegin   = Transactor.before.set(xa, unavailable.raiseError[ConnectionIO, Unit])
      val cannotCommit  = Transactor.after.set(xa, unavailable.raiseError[ConnectionIO, Unit])
      val cannotRelease = xa.connect(xa.kernel).flatMap: connection =>
        Resource.onFinalize(unavailable.raiseError[IO, Unit]).as(connection)
      val cannotCleanUp = Transactor((), _ => cannotRelease, xa.interpret, xa.strategy)
      val write         = sql"CREATE TABLE saved_marker (id INTEGER PRIMARY KEY)".update.run
      val rejectedWrite = sql"INSERT INTO missing_table (id) VALUES (1)".update.run
      val inspect       = sql"SELECT count(*) FROM saved_marker".query[Int].unique

      val writePlan: WritePlan[ConnectionIO, Int]    = WritePlan.Proceed(write)
      val skipPlan: WritePlan[ConnectionIO, Int]     = WritePlan.Skip(0)
      val rejectedPlan: WritePlan[ConnectionIO, Int] = WritePlan.Proceed(rejectedWrite)
      val plannedWrite                               = writePlan.pure[ConnectionIO]
      val skippedWrite                               = skipPlan.pure[ConnectionIO]
      val cases = Vector[(transactor: Transactor[IO], plan: ConnectionIO[WritePlan[ConnectionIO, Int]], expected: WriteOutcome)](
        (transactor = cannotConnect, plan = plannedWrite, expected = WriteOutcome.Failed(unavailable)),
        (transactor = cannotBegin, plan = plannedWrite, expected = WriteOutcome.Failed(unavailable)),
        (transactor = xa, plan = rejectedPlan.pure[ConnectionIO], expected = WriteOutcome.Failed(SQLiteErrorCode.SQLITE_ERROR)),
        (transactor = cannotCommit, plan = plannedWrite, expected = WriteOutcome.Uncertain(unavailable)),
        (transactor = cannotCleanUp, plan = skippedWrite, expected = WriteOutcome.Failed(unavailable)),
        (transactor = cannotCleanUp, plan = plannedWrite, expected = WriteOutcome.Uncertain(unavailable)),
        (transactor = xa, plan = skippedWrite, expected = WriteOutcome.Completed(0))
      )

      for
        outcomes <- cases.traverse(row => SqliteTransaction.make(row.transactor).runCheckedWrite(row.plan).map(readOutcome))
        rows     <- SqliteTransaction.make(xa).resolve(inspect)
        counted  <- SqliteTransaction.make(xa).run(inspect)
      yield
        assertEquals(outcomes, cases.map(_.expected))
        assertEquals(rows, 0)
        assertEquals(counted, 0)

  test("should keep legacy chapter names and assign the historic template defaults when upgrading from V2"):
    buildDatabase.use: path =>
      val migrateLegacy = IO.blocking:
        val source = new SQLiteDataSource
        source.setUrl(s"jdbc:sqlite:$path")
        Flyway.configure().dataSource(source).locations("classpath:db").table("flyway").target("2").load().migrate()
      val seedChapters =
        sql"INSERT INTO album (id, year, title, synopsis, created_at_ms) VALUES ('album', 2025, 'Legacy', '', 0)".update.run >>
          sql"""INSERT INTO chapter (id, album_id, name, description, start_ms, end_ms, position, source_folder)
                VALUES ('trip', 'album', 'Rome', '', 0, 0, 0, '/trip'),
                       ('second', 'album', 'Home', '', 0, 0, 1, '/home')""".update.run
      val readChapters     = sql"SELECT name, kind, position FROM chapter ORDER BY position".query[(String, String, Int)].to[Vector]
      val readDefaults     = sql"SELECT kind, id FROM spread_template WHERE is_default = 1 ORDER BY kind".query[(String, String)].to[Vector]
      val expectedChapters = Vector(("Rome", "vacation", 0), ("Home", "home", 1))
      val expectedDefaults = Vector(
        "album_start"   -> "00000000-0000-0000-0000-000000000001",
        "chapter_start" -> "00000000-0000-0000-0000-000000000005",
        "photos_only"   -> "00000000-0000-0000-0000-000000000113"
      )

      for
        _        <- migrateLegacy
        _        <- connect(path).use(xa => seedChapters.transact(xa))
        _        <- FlywayMigrator.make[IO](path).use(_.migrate)
        chapters <- connect(path).use(xa => readChapters.transact(xa))
        defaults <- connect(path).use(xa => readDefaults.transact(xa))
      yield
        assertEquals(chapters, expectedChapters)
        assertEquals(defaults, expectedDefaults)

  private enum WriteOutcome:
    case Completed(value: Int)
    case Failed(cause: Throwable | SQLiteErrorCode)
    case Uncertain(cause: Throwable)

  private def readOutcome(result: WriteResult[Int]) =
    result match
      case WriteResult.Completed(value)               => WriteOutcome.Completed(value)
      case WriteResult.Failed(cause: SQLiteException) => WriteOutcome.Failed(cause.getResultCode)
      case WriteResult.Failed(cause)                  => WriteOutcome.Failed(cause)
      case WriteResult.Uncertain(cause)               => WriteOutcome.Uncertain(cause)

  private def buildDatabase =
    val acquireDatabase = IO.blocking(Files.createTempFile(Path.of("target"), "connection-", ".sqlite"))
    Resource.make(acquireDatabase)(path => IO.blocking(Files.deleteIfExists(path)).void)

  private def connect(path: Path) =
    SqliteConnection.make[IO](SqliteConfig(path, connectionAcquisitionThreads = 2, maxSessions = 2)).buildTransactor

  private def buildTransactor =
    for
      path <- buildDatabase
      _    <- FlywayMigrator.make[IO](path).evalMap(_.migrate)
      xa   <- connect(path)
    yield xa
