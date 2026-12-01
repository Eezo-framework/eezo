package io.eezo.http

import java.lang.System.Logger.Level
import java.util.HexFormat

import org.eclipse.jetty.http.HttpMethod
import org.eclipse.jetty.http.HttpStatus
import org.eclipse.jetty.server.Request as JettyRequest
import org.eclipse.jetty.server.Response as JettyResponse

/** One line per answered request, on the logger `io.eezo.http.access`, at `INFO`.
  *
  * The line is the log record's message: `key=value` fields (logfmt), which log tools parse without
  * extra setup, always in this order:
  *
  * ```
  * method=GET path=/posts/42 route=/posts/:id status=200 bytes=1834 duration_ms=12.031 request_id=3fa85f64-5717-4562-b3fc-2c963f66afa6
  * ```
  *
  * The logging backend decides what is printed around the message. `java.util.logging`'s default
  * format splits every record over two lines; `docs/explanation/the-server.md` shows a format that
  * keeps it on one.
  *
  * `route` is the pattern that matched, so lines group by route however many paths it serves. A
  * request no route matched (a 404) has none. The path is Jetty's canonical form without the query
  * string, where credentials and personal data usually ride: escaped letters and digits are decoded
  * (`/posts/%34%32` is `/posts/42`), and escapes for characters a path can't hold bare, like `%20`,
  * stay.
  *
  * The line is written when Jetty reports the exchange complete, so the numbers describe what
  * actually went out. `status` is the status sent. `bytes` is the body bytes handed to the
  * connection, so a `HEAD` response counts none. A failed write gets `failure=` with the
  * exception's class name and no `bytes`, because Jetty counts the body before writing it and that
  * count would claim the whole body reached a client that left partway. The duration runs from the
  * request's first byte arriving to the server finishing its write. A large page to a slow client
  * takes longer, since the server waits for the connection to take the bytes; when the client
  * finished reading is invisible to the server.
  *
  * A WebSocket upgrade gets a line when its handshake response goes out: `101` with `bytes=0` if
  * accepted, the refusal otherwise, and `failure=` if the client gave up first. The open socket
  * leaves no line. Every request eezo answers is logged, the health check and the dev server's
  * included.
  *
  * To turn the log off, set the logger's level, `io.eezo.http.access.level = OFF` in the logging
  * configuration. Numbers are always ASCII digits whatever the JVM's locale, because programs read
  * the line.
  */
private[http] object AccessLog {

  private val log = System.getLogger("io.eezo.http.access")

  private val hex = HexFormat.of()

  /** The facts on one request's line. */
  final case class Entry(
      method: String,
      path: String,
      route: Option[String],
      status: Int,
      bytes: Option[Long],
      requestId: String
  )

  /** Whether a line written now would reach the log. Checked once per request before anything is
    * registered, so with the log off a request costs one level check.
    */
  def enabled: Boolean = log.isLoggable(Level.INFO)

  /** The two facts the request's own thread fills in while answering it: the method the route was
    * matched with (the one it `arrived` with until a form overrides it), and the pattern of the
    * route that matched.
    *
    * The line is written on whatever thread Jetty completes the request on, which may not be the
    * one that set these. Jetty completes a request only after its response is written, so the
    * writes come first; the fields are volatile so the read sees them without relying on Jetty's
    * own thread handoffs.
    */
  final class Noted(arrived: String) {
    @volatile var method: String        = arrived
    @volatile var route: Option[String] = None
  }

  /** Writes the line for `request` when Jetty reports it complete, whether or not the write
    * succeeded, using what `noted` holds by then.
    *
    * The clock starts when Jetty began reading the request off the connection, so slow headers and
    * time in the handlers ahead of eezo's count. It stops before the line is built. A failure is
    * named by its class only, `EofException` for a client that went away, because Jetty's message
    * can repeat the path.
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
    * Jetty counts everything the response was handed, then drops the body on the way out for `HEAD`
    * and for statuses that never carry one (`1xx`, `204`, `304`). Those count as zero, by the same
    * rule as Jetty's `HttpStatus.hasNoBody`.
    */
  private def delivered(request: JettyRequest, response: JettyResponse, status: Int): Long =
    if (HttpMethod.HEAD.is(request.getMethod) || HttpStatus.hasNoBody(status)) 0L
    else JettyResponse.getContentBytesWritten(response)

  private def write(entry: Entry, nanos: Long, failure: Option[String]): Unit =
    if (enabled) log.log(Level.INFO, line(entry, nanos, failure))

  /** The line itself. `failure` names why the response couldn't be written, `None` if it was. */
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

  /** Milliseconds to the microsecond, `12.031`. Most requests take under a millisecond, so whole
    * numbers would show them all as `0`. Built with `Long.toString`, which writes ASCII digits in
    * every locale; a format string would use the locale's digits.
    */
  private[http] def millis(nanos: Long): String = {
    val micros   = Math.max(0L, nanos) / 1000
    val fraction = (micros % 1000).toString
    s"${micros / 1000}.${"0" * (3 - fraction.length)}$fraction"
  }

  /** The value as is if it reads back as one field, quoted otherwise.
    *
    * This is a second guard. Jetty's canonical path already escapes spaces and quotes, Jetty
    * refuses a path with a raw control character, and `RequestId.of` replaces any id that could
    * break a line. The line's shape shouldn't depend on those layers staying that way, though. A
    * bare space, quote or line break would split a field or a line, which is how a caller forges
    * log lines, so quoting escapes quotes and backslashes and writes control characters and the
    * Unicode line and paragraph separators as four digit `\u` escapes.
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

  /** A character a field can hold unquoted: printable ASCII other than separators and quotes. */
  private def isBare(c: Char): Boolean =
    c > ' ' && c < 0x7f && c != '"' && c != '=' && c != '\\'

  /** A C0 or C1 control character, or Unicode's line and paragraph separators (U+2028, U+2029):
    * some log reader treats each as a line end. The separators are written as numbers because the
    * characters themselves would break this file's lines in an editor.
    */
  private def breaksLine(c: Char): Boolean =
    c < ' ' || (c >= 0x7f && c <= 0x9f) || c.toInt == 0x2028 || c.toInt == 0x2029
}
