package io.eezo.http

import java.lang.System.Logger.Level
import java.nio.ByteBuffer
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

import org.eclipse.jetty.http.HttpMethod
import org.eclipse.jetty.http.HttpStatus
import org.eclipse.jetty.server.Request as JettyRequest
import org.eclipse.jetty.server.Response as JettyResponse
import org.eclipse.jetty.util.Callback

/** One line per answered request, on the logger `io.eezo.http.access`, at `INFO`.
  *
  * The line is the log record's message: `key=value` fields (logfmt), which log tools parse without
  * extra setup, always in this order:
  *
  * ```
  * method=GET path=/posts/42 route=/posts/:id status=200 bytes=1834 duration_ms=12.031 request_id=3fa85f64-5717-4562-b3fc-2c963f66afa6
  * ```
  *
  * To turn the log off, set the logger's level, `io.eezo.http.access.level = OFF` in the logging
  * configuration.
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

  /** Whether a line written now would reach the log. Checked once per request, so with the log off
    * no listener is registered and no line is built.
    */
  def enabled: Boolean = log.isLoggable(Level.INFO)

  /** What became of the last response handed to Jetty for a request. */
  enum Sent {

    /** Jetty answered on its own, with no body: the `101` of an accepted upgrade, or the empty
      * `500` it sends when its error page has no type the request accepts. Also what a request
      * holds until eezo hands Jetty a response.
      */
    case ByJetty

    /** eezo's response, written whole. */
    case Written

    /** Jetty's error page, written whole in place of a response of eezo's it couldn't send. */
    case Replaced(bytes: Long)

    /** eezo's response or Jetty's page, cut short. */
    case Failed(cause: Throwable)
  }

  /** What the line adds to Jetty's account of a request, filled in while it is answered: its `id`,
    * the method the route was matched with (the one it `arrived` with until a form overrides it),
    * the pattern of the route that matched, and what became of the response.
    *
    * The line is written on whatever thread Jetty completes the request on, which may not be the
    * one that set these. Jetty completes a request only after its response is written, so the
    * writes come first; the fields are volatile so the read sees them without relying on Jetty's
    * own thread handoffs.
    */
  final class Noted(val id: String, arrived: String) {
    @volatile var method: String        = arrived
    @volatile var route: Option[String] = None
    @volatile var sent: Sent            = Sent.ByJetty

    /** `callback`, for the write of eezo's response, noting how that write went. */
    def writing(callback: Callback): Callback =
      new Callback.Nested(callback) {
        override def succeeded(): Unit = {
          sent = Sent.Written
          super.succeeded()
        }
        override def failed(cause: Throwable): Unit = {
          sent = Sent.Failed(cause)
          super.failed(cause)
        }
      }

    /** Runs Jetty's error `handle` with `response` and `callback` wrapped, noting the page's size
      * and how its write went. Jetty counts that page apart from the response it replaces, so it is
      * counted here as it is handed over.
      *
      * The page counts as sent once its last write succeeds, not when Jetty's error handling
      * completes: when the request accepts no type Jetty writes a page in, the handling completes
      * with nothing written, and Jetty sends an empty `500` afterwards, on its own. That `500` is
      * then [[Sent.ByJetty]], so Jetty's own verdict on the request decides the line.
      */
    def replacing[A](
        request: JettyRequest,
        response: JettyResponse,
        callback: Callback
    )(handle: (JettyResponse, Callback) => A): A = {
      val counted  = new AtomicLong
      val finished = new AtomicBoolean
      val counting = new JettyResponse.Wrapper(request, response) {
        override def write(last: Boolean, content: ByteBuffer, written: Callback): Unit = {
          if (content != null) counted.addAndGet(content.remaining.toLong): Unit
          val noted =
            if (!last) written
            else
              new Callback.Nested(written) {
                override def succeeded(): Unit = {
                  finished.set(true)
                  super.succeeded()
                }
              }
          super.write(last, content, noted)
        }
      }
      val noting = new Callback.Nested(callback) {
        override def succeeded(): Unit = {
          sent = if (finished.get) Sent.Replaced(counted.get) else Sent.ByJetty
          super.succeeded()
        }
        override def failed(cause: Throwable): Unit = {
          sent = Sent.Failed(cause)
          super.failed(cause)
        }
      }
      handle(counting, noting)
    }
  }

  /** Writes the line for `request` when Jetty reports it complete, using what `noted` holds by
    * then.
    *
    * The size and the failure are those of the last response handed to Jetty, which is what the
    * client got. Jetty's own verdict on the request counts only when Jetty answered on its own, and
    * then the body is empty: its count still holds the bytes of a response of eezo's it refused, so
    * it is not read. Its verdict can fail a request whose response went out whole: once the
    * response is out, it drains the body the handler left unread, and fails the request when there
    * is more than it will drain, as with a `413` for a body far over the cap.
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
      noted: Noted
  ): Unit =
    JettyRequest.addCompletionListener(
      request,
      failure => {
        val nanos           = System.nanoTime() - request.getBeginNanoTime
        val status          = response.getStatus
        val (bytes, failed) = noted.sent match {
          case Sent.Written =>
            (Some(delivered(request, status, JettyResponse.getContentBytesWritten(response))), None)
          case Sent.Replaced(page) => (Some(delivered(request, status, page)), None)
          case Sent.Failed(cause)  => (None, Some(cause))
          case Sent.ByJetty        =>
            Option(failure).fold((Some(0L), None))(cause => (None, Some(cause)))
        }
        write(
          Entry(noted.method, path, noted.route, status, bytes, noted.id),
          nanos,
          failed.map(_.getClass.getSimpleName)
        )
      }
    )

  /** The body bytes that reached the connection, of the `handed` bytes a completed write was given.
    *
    * Jetty drops the body on the way out for `HEAD` and for statuses that never carry one (`1xx`,
    * `204`, `304`). Those count as zero, by the same rule as Jetty's `HttpStatus.hasNoBody`.
    */
  private def delivered(request: JettyRequest, status: Int, handed: Long): Long =
    if (HttpMethod.HEAD.is(request.getMethod) || HttpStatus.hasNoBody(status)) 0L
    else handed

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
