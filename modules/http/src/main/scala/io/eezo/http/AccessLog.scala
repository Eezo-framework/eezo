package io.eezo.http

import java.lang.System.Logger.Level
import java.util.HexFormat

import org.eclipse.jetty.http.HttpMethod
import org.eclipse.jetty.http.HttpStatus
import org.eclipse.jetty.server.Request as JettyRequest
import org.eclipse.jetty.server.Response as JettyResponse

/** One line per request the server answered, on the logger `io.eezo.http.access`, at `INFO`.
  *
  * The line is the log record's message, a row of `key=value` fields, the shape log tools read
  * without a pattern of their own (logfmt), in a fixed order:
  *
  * ```
  * method=GET path=/posts/42 route=/posts/:id status=200 bytes=1834 duration_ms=12.031 request_id=3fa85f64-5717-4562-b3fc-2c963f66afa6
  * ```
  *
  * What is printed around the message is the logging backend's: `java.util.logging`'s default
  * format puts every record on two lines, and `docs/explanation/the-server.md` shows the format
  * that keeps it on one.
  *
  * `route` is the pattern of the route that answered, so lines group by route however many paths it
  * serves, and it is left out when no route answered, a 404 for one. The path is Jetty's canonical
  * form of the one the request named, without its query, which is where credentials and personal
  * data most often ride: an escaped letter or digit is decoded, `/posts/%34%32` is `/posts/42`, and
  * an escape for a character a path cannot hold bare, `%20`, is kept.
  *
  * The line is written when Jetty reports the exchange complete, and every number in it is Jetty's
  * account of what happened rather than eezo's plan for it. `status` is the status that went out.
  * `bytes` is the body bytes handed to the connection, so a `HEAD` response, whose body Jetty
  * suppresses, counts none. A write that failed has no `bytes` at all: Jetty counts the body it was
  * handed before it writes any of it, so the only count on offer would claim the whole body reached
  * a client that dropped the connection partway, and how much did is not known. The duration runs
  * from the moment the request's first bytes arrived to the moment its write completed on the
  * server's side: a large page to a slow client shows in it, because the server waits on the
  * connection to take the bytes, but the server cannot see when the client finished reading. A
  * failed write adds `failure=` and the exception's class name.
  *
  * A WebSocket upgrade gets a line too, written when the handshake's response has been sent: a
  * `101` with `bytes=0` for one that was accepted, or the refusal, and a handshake the client
  * abandoned names its failure like any other. The socket itself runs on long after and has no
  * line. The health check gets none, and neither does any request to the dev server;
  * `HttpServer.logsAccess` says why.
  *
  * A level, not a flag, turns it off: `io.eezo.http.access.level = OFF` in the logging
  * configuration, or `WARNING` for the logger, as for any other. Every number is written in ASCII
  * digits whatever the JVM's locale, since the line is read by programs.
  */
private[http] object AccessLog {

  private val log = System.getLogger("io.eezo.http.access")

  private val hex = HexFormat.of()

  /** What one line says about one request. */
  final case class Entry(
      method: String,
      path: String,
      route: Option[String],
      status: Int,
      bytes: Option[Long],
      requestId: String
  )

  /** Whether a line written now would reach the log. Asked once per request, before anything is
    * registered for the line, so a server with the access log turned off pays one level check.
    */
  def enabled: Boolean = log.isLoggable(Level.INFO)

  /** What the line says beyond Jetty's account of the exchange, settled by the request's thread
    * while it is answered: the method the route was matched with, which starts as the one the
    * request `arrived` with, and the pattern of the route that matched, once one has.
    *
    * The line reads them on whichever thread Jetty completes the request on, which need not be the
    * one that wrote them. Jetty completes a request only after its response is written, so the
    * writes come first, and the fields are volatile so that the read sees them without leaning on
    * how Jetty orders its own threads.
    */
  final class Noted(arrived: String) {
    @volatile var method: String        = arrived
    @volatile var route: Option[String] = None
  }

  /** Writes the line for `request` once Jetty reports it complete, successfully or not, with the
    * status Jetty sent, the body bytes it wrote, none when the write failed, and what `noted` holds
    * by then.
    *
    * The duration runs from the moment Jetty began reading the request off the connection, so time
    * spent waiting for slow headers or in the handlers ahead of eezo's is counted. The clock is
    * read first, so the duration does not include building the line. A failure is named by its
    * class, `EofException` for a client that went away, because its message is Jetty's and can
    * repeat the path.
    */
  def onCompletion(
      request: JettyRequest,
      response: JettyResponse,
      path: String,
      id: String,
      noted: Noted
  ): Unit =
    JettyRequest.addCompletionListener(
      request,
      failure => {
        val nanos  = System.nanoTime() - request.getBeginNanoTime
        val status = response.getStatus
        val failed = Option(failure).map(_.getClass.getSimpleName)
        val bytes  = if (failed.isEmpty) Some(delivered(request, response, status)) else None
        write(Entry(noted.method, path, noted.route, status, bytes, id), nanos, failed)
      }
    )

  /** The body bytes that reached the connection, for a write that completed.
    *
    * Jetty counts what the response was handed, and then drops the body of a `HEAD` response and of
    * one whose status never carries a body, a `1xx`, a `204` or a `304`, on the way out. Those are
    * answered as none, by the same rule Jetty's own `HttpStatus.hasNoBody` writes them by.
    */
  private def delivered(request: JettyRequest, response: JettyResponse, status: Int): Long =
    if (HttpMethod.HEAD.is(request.getMethod) || HttpStatus.hasNoBody(status)) 0L
    else JettyResponse.getContentBytesWritten(response)

  private def write(entry: Entry, nanos: Long, failure: Option[String]): Unit =
    if (enabled) log.log(Level.INFO, line(entry, nanos, failure))

  /** The line itself. `failure` names why the response could not be written, and is `None` when it
    * was.
    */
  def line(entry: Entry, nanos: Long, failure: Option[String]): String = {
    val fields = Seq.newBuilder[(String, String)]
    fields += "method" -> entry.method
    fields += "path"   -> entry.path
    entry.route.foreach(route => fields += "route" -> route)
    fields += "status" -> entry.status.toString
    entry.bytes.foreach(bytes => fields += "bytes" -> bytes.toString)
    fields += "duration_ms" -> millis(nanos)
    fields += "request_id"  -> entry.requestId
    failure.foreach(name => fields += "failure" -> name)
    fields.result().map((key, value) => s"$key=${quoted(value)}").mkString(" ")
  }

  /** Milliseconds to the microsecond, `12.031`: most requests a server answers take under one
    * millisecond, and a whole number would show them all as `0`. Built from `Long.toString`, which
    * writes ASCII digits in every locale, where a format string would write the locale's own.
    */
  private[http] def millis(nanos: Long): String = {
    val micros   = Math.max(0L, nanos) / 1000
    val fraction = (micros % 1000).toString
    s"${micros / 1000}.${"0" * (3 - fraction.length)}$fraction"
  }

  /** The value as it is when it reads back as one field, and quoted otherwise.
    *
    * Every value here is either eezo's own or one it has already checked, so this is the second
    * guard rather than the first: Jetty's canonical path keeps a space or a quote escaped, Jetty
    * refuses a request whose path holds a raw control character, and a request id that could break
    * a line never survives `RequestId.of`. It is here because the line's shape should not rest on
    * what another layer happens to do today. Any space, quote or line break left bare would split
    * one field into two or one line into two, which is how a caller forges a line in someone's log,
    * so quoting escapes the quote and the backslash, and writes every control character and every
    * Unicode line or paragraph separator as a `\u` escape of four hex digits.
    */
  private[http] def quoted(value: String): String =
    if (value.nonEmpty && value.forall(isBare)) value
    else {
      val out = new StringBuilder(value.length + 8)
      out += '"'
      value.foreach {
        case '"'                => out ++= "\\\""
        case '\\'               => out ++= "\\\\"
        case c if breaksLine(c) => out ++= "\\u" ++= hex.toHexDigits(c)
        case c                  => out += c
      }
      out += '"'
      out.result()
    }

  /** A character a field may hold unquoted: printable ASCII that is neither a separator nor a
    * quote.
    */
  private def isBare(c: Char): Boolean =
    c > ' ' && c < 0x7f && c != '"' && c != '=' && c != '\\'

  /** A control character, C0 or C1, or one of the two separators Unicode added, U+2028 and U+2029:
    * each ends a line in some reader of the log. The separators are spelled as numbers, because
    * either one written out would itself break this file's line in an editor.
    */
  private def breaksLine(c: Char): Boolean =
    c < ' ' || (c >= 0x7f && c <= 0x9f) || c.toInt == 0x2028 || c.toInt == 0x2029
}
