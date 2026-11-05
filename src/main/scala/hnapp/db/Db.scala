package hnapp.db

import hnapp.Resources
import org.sqlite.ProgressHandler
import org.sqlite.SQLiteErrorCode

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Instant
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import scala.util.Try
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

  /** Time limit of the current thread's SQL statements in milliseconds, 0 for none. See withTimeLimit. */
  private val timeLimit = ThreadLocal.withInitial[Long](() => 0L)

  /** When the SQL statements of the current thread must be done, from System.nanoTime. 0 for no limit, or for a
    * limit that starts once the thread gets a connection.
    */
  private val deadline = ThreadLocal.withInitial[Long](() => 0L)

  /** Runs `f` with a time limit for the SQL statements it runs on this thread. The limit starts once the thread
    * has a connection, so that waiting for one in a burst of requests doesn't count. A statement that is still
    * running after it fails with Db.TimeLimitExceeded. Only for reads: a write that is interrupted is rolled back.
    */
  def withTimeLimit[A](millis: Long)(f: => A): A = {
    val previousLimit = timeLimit.get
    val previousDeadline = deadline.get
    timeLimit.set(millis)
    deadline.set(if (current.get != null) startDeadline(millis) else 0L)
    try {
      f
    } catch {
      case e: SQLException if e.getErrorCode == SQLiteErrorCode.SQLITE_INTERRUPT.code =>
        throw new Db.TimeLimitExceeded(millis)
    } finally {
      timeLimit.set(previousLimit)
      deadline.set(previousDeadline)
    }
  }

  private def startDeadline(millis: Long): Long = System.nanoTime() + millis * 1000000

  /** Runs `f` with a connection. Nested calls on the same thread reuse it, instead of waiting for another one.
    * @throws Db.Busy if no connection is free within 10 seconds
    */
  def withConnection[A](f: Connection => A): A =
    Option(current.get) match {
      case Some(conn) => f(conn)
      case None => withPooledConnection(f)
    }

  /** Run `f` in a transaction, committing if it returns normally. Nested in another transaction, it's part of that one.
    * Also for reads that must see the same version of the data.
    */
  def transaction[A](f: Connection => A): A = withConnection { conn =>
    if (!conn.getAutoCommit) {
      f(conn)
    } else {
      conn.setAutoCommit(false)
      try {
        val result = f(conn)
        conn.commit()
        conn.setAutoCommit(true)
        result
      } finally {
        // Rolls back if `f` or the commit failed
        reset(conn)
      }
    }
  }

  /** The connection that the current thread holds */
  private val current = new ThreadLocal[Connection]

  private def withPooledConnection[A](f: Connection => A): A = {
    if (!permits.tryAcquire(Db.acquireTimeoutSeconds, TimeUnit.SECONDS)) {
      throw new Db.Busy
    }
    try {
      val conn = Option(idle.poll()).getOrElse(open())
      current.set(conn)
      // Within withTimeLimit, its limit starts now (with the first connection, if `f` gets several in turn)
      if (timeLimit.get != 0 && deadline.get == 0) {
        deadline.set(startDeadline(timeLimit.get))
      }
      try {
        f(conn)
      } finally {
        current.remove()
        if (reset(conn)) {
          idle.offer(conn)
        } else {
          Try(conn.close())
        }
      }
    } finally {
      permits.release()
    }
  }

  /** Roll back an unfinished transaction. Without the time limit, which would interrupt the rollback.
    * @return false if the connection can't be reused
    */
  private def reset(conn: Connection): Boolean = {
    val previous = deadline.get
    deadline.set(0L)
    try {
      if (!conn.getAutoCommit) {
        conn.rollback()
        conn.setAutoCommit(true)
      }
      true
    } catch {
      case e: SQLException =>
        System.err.println(s"${Instant.now()} ERROR closing a database connection that failed to roll back: $e")
        false
    } finally {
      deadline.set(previous)
    }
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

  /** All connections were in use for too long */
  final class Busy extends Exception("No database connection available")

  private val acquireTimeoutSeconds = 10L
  /** SQLite VM instructions between deadline checks. A check is a nanoTime() call. */
  private val progressHandlerInterval = 1000
  private val busyTimeoutMillis = 10000
  private val cacheKibPerConnection = 4096
}
