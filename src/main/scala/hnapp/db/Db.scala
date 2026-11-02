package hnapp.db

import hnapp.Resources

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
    conn
  }

  private def exec(conn: Connection, sql: String): Unit =
    Using.resource(conn.createStatement())(_.execute(sql))
}

object Db {
  private val acquireTimeoutSeconds = 10L
  private val busyTimeoutMillis = 10000
  private val cacheKibPerConnection = 4096
}
