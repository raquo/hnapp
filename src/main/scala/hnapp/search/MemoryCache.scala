package hnapp.search

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicLong
import scala.jdk.CollectionConverters.*

/** In-memory cache with expiry and an approximate memory limit. Concurrent requests
  * for the same missing key share a single computation, so a burst of identical
  * requests runs one database query.
  *
  * @param weight approximate size of a value in bytes
  */
class MemoryCache[K, V](
  ttlMillis: Long,
  maxBytes: Long,
  weight: V => Long
) {

  final private case class Entry(future: CompletableFuture[V], expiresAt: Long) {
    @volatile var bytes: Long = 0
  }

  private val entries = new ConcurrentHashMap[K, Entry]()

  private val totalBytes = new AtomicLong(0)

  def getOrCompute(key: K)(compute: => V): V = {
    val now = System.currentTimeMillis()
    var created = false
    val entry = entries.compute(key, (_, existing) => {
      if (existing != null && existing.expiresAt > now) {
        existing
      } else {
        if (existing != null) {
          totalBytes.addAndGet(-existing.bytes)
        }
        created = true
        Entry(new CompletableFuture[V](), now + ttlMillis)
      }
    })
    if (created) {
      try {
        val value = compute
        entries.computeIfPresent(key, (_, current) => {
          // Only count the entry if it wasn't replaced or removed in the meantime
          if (current eq entry) {
            entry.bytes = weight(value)
            totalBytes.addAndGet(entry.bytes)
          }
          current
        })
        entry.future.complete(value)
      } catch {
        case e: Throwable =>
          entry.future.completeExceptionally(e)
          // Don't cache failures
          entries.remove(key, entry)
      }
      if (totalBytes.get > maxBytes) {
        evict()
      }
    }
    try {
      entry.future.get()
    } catch {
      case e: ExecutionException => throw e.getCause
    }
  }

  def size: Int = entries.size

  def bytes: Long = totalBytes.get

  private def remove(key: K, entry: Entry): Unit =
    if (entries.remove(key, entry)) {
      totalBytes.addAndGet(-entry.bytes)
    }

  private def evict(): Unit = synchronized {
    val now = System.currentTimeMillis()
    entries.asScala.foreach { (k, e) =>
      if (e.expiresAt <= now) {
        remove(k, e)
      }
    }
    if (totalBytes.get > maxBytes) {
      // Still too big, drop the entries closest to expiry, down to 3/4 of the limit
      val sorted = entries.asScala.toList.sortBy(_._2.expiresAt).iterator
      while (totalBytes.get > maxBytes * 3 / 4 && sorted.hasNext) {
        val (k, e) = sorted.next()
        remove(k, e)
      }
    }
  }
}
