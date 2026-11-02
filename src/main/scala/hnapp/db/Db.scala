package hnapp.db

import hnapp.Resources
import org.sqlite.ProgressHandler
import org.sqlite.SQLiteErrorCode

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import scala.util.Using

/** SQLite database file with a minimal connection pool. The pool also caps the number of
  * concurrent queries, so a burst of bot requests waits in line instead of thrashing the disk.
  *
  * In WAL mode, readers don't block the writer (the ingester) or each other.
  */
class Db(path: String, poolSize: Int) {

  private val idle = new ArrayBlockingQueue[Connection](poolSize)
  private val permits = new Semaphore(poolSize, true)

  Option(Path.of(path).toAbsolutePath.getParent).foreach(Files.createDirectories(_))

  /** When the SQL statements of the current thread must be done, from System.nanoTime. 0 for no limit. */
  private val deadline = ThreadLocal.withInitial[Long](() => 0L)

  /** Runs `f` with a time limit for the SQL statements it runs on this thread, including the wait for a connection.
    * A statement that is still running after it fails with Db.TimeLimitExceeded. Only for reads: a write that is
    * interrupted is rolled back.
    */
  def withTimeLimit[A](millis: Long)(f: => A): A = {
    val previous = deadline.get
    deadline.set(System.nanoTime() + millis * 1000000)
    try {
      f
    } catch {
      case e: SQLException if e.getErrorCode == SQLiteErrorCode.SQLITE_INTERRUPT.code =>
        throw new Db.TimeLimitExceeded(millis)
    } finally {
      deadline.set(previous)
    }
  }

  def withConnection[A](f: Connection => A): A = {
    if (!permits.tryAcquire(Db.acquireTimeoutSeconds, TimeUnit.SECONDS)) {
      throw new SQLException(s"No database connection available within ${Db.acquireTimeoutSeconds}s")
    }
    try {
      val conn = Option(idle.poll()).getOrElse(open())
      try {
        f(conn)
      } finally {
        // Roll back if `transaction` failed
        if (!conn.getAutoCommit) {
          conn.rollback()
          conn.setAutoCommit(true)
        }
        idle.offer(conn)
      }
    } finally {
      permits.release()
    }
  }

  /** Run `f` in a transaction, committing if it returns normally */
  def transaction[A](f: Connection => A): A = withConnection { conn =>
    conn.setAutoCommit(false)
    val result = f(conn)
    conn.commit()
    conn.setAutoCommit(true)
    result
  }

  /** Apply schema.sql. All of its statements are idempotent. */
  def migrate(): Unit = {
    val statements = Resources.text("db/schema.sql")
      .split(";\\s*\\n")
      .map(_.linesIterator.filterNot(_.trim.startsWith("--")).mkString("\n").trim)
      .filter(_.nonEmpty)
    withConnection { conn =>
      // Persistent setting, and can't be changed inside a transaction
      exec(conn, "PRAGMA journal_mode = WAL")
    }
    transaction { conn =>
      statements.foreach(exec(conn, _))
    }
  }

  /** Let SQLite update its query planner statistics. Cheap; meant to run periodically. */
  def optimize(): Unit = withConnection(exec(_, "PRAGMA optimize"))

  private def open(): Connection = {
    val conn = DriverManager.getConnection(s"jdbc:sqlite:$path")
    // Durable as of the last checkpoint; a crash can only lose the last few ingested items
    exec(conn, "PRAGMA synchronous = NORMAL")
    // Wait for the write lock instead of failing (only matters if two processes write)
    exec(conn, s"PRAGMA busy_timeout = ${Db.busyTimeoutMillis}")
    // SQLite's own page cache per connection. The OS page cache holds more.
    exec(conn, s"PRAGMA cache_size = -${Db.cacheKibPerConnection}")
    // Called during statements, a non-zero result interrupts the statement (see withTimeLimit)
    ProgressHandler.setHandler(conn, Db.progressHandlerInterval, new ProgressHandler {
      override def progress(): Int = {
        val until = deadline.get
        if (until != 0 && System.nanoTime() - until > 0) 1 else 0
      }
    })
    conn
  }

  private def exec(conn: Connection, sql: String): Unit =
    Using.resource(conn.createStatement())(_.execute(sql))
}

object Db {

  final class TimeLimitExceeded(millis: Long) extends Exception(s"Database time limit of ${millis}ms exceeded")

  private val acquireTimeoutSeconds = 10L
  /** SQLite VM instructions between deadline checks. A check is a nanoTime() call. */
  private val progressHandlerInterval = 1000
  private val busyTimeoutMillis = 10000
  private val cacheKibPerConnection = 4096
}
