package hnapp.ingest

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** HTTP client for the APIs that we ingest from */
class Http {

  import Http.*

  private val client = HttpClient.newBuilder()
    .connectTimeout(Duration.ofSeconds(5))
    .followRedirects(HttpClient.Redirect.NORMAL)
    .build()

  /** The whole response must arrive within `timeout`. HttpRequest.timeout only covers the headers, and a body that
    * stops arriving would hang the ingester thread, and with it all jobs.
    */
  def get(url: String): HttpResponse[Array[Byte]] = {
    val request = HttpRequest.newBuilder(URI.create(url))
      .header("User-Agent", "hnapp (https://github.com/raquo/hnapp)")
      .GET()
      .build()
    val future = client.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray())
    try {
      future.get(timeout.toSeconds, TimeUnit.SECONDS)
    } catch {
      case _: TimeoutException =>
        future.cancel(true)
        throw new HttpTimeoutException(s"No complete response within ${timeout.toSeconds}s from $url")
      case e: InterruptedException =>
        future.cancel(true)
        throw e
      case e: ExecutionException =>
        throw e.getCause
    }
  }
}

object Http {

  private val timeout = Duration.ofSeconds(30)
}
