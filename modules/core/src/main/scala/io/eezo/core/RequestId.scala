package io.eezo.core

import java.util.UUID

/** The id of the request this thread is answering, if any.
  *
  * The server gives every request an id when it arrives: the caller's own from [[Header]] if it is
  * safe to keep, a fresh one otherwise. The response sends it back, and the access log line and the
  * line the server logs for a 5xx it answers name it; the warning Jetty logs for a 500 of its own
  * doesn't. Code answering the request reads it with [[current]]; a line that code logs names the
  * id only if the code puts it there.
  *
  * It lives in `core` because the code that answers a request is spread across layers that can't
  * see each other, `http` and `db` among them. It's held in a `ScopedValue` instead of on `Request`
  * so that a query several calls below a handler can read it without anyone passing it down.
  *
  * Only the request's own thread sees it, and the forks of a `StructuredTaskScope` opened on that
  * thread, which inherit its scoped values. Every other thread sees none: a live page's, and one
  * the request starts itself.
  */
object RequestId {

  /** The header the id arrives and leaves in. Proxies and platforms already use this name, so an id
    * a load balancer assigned shows up unchanged in eezo's log.
    */
  val Header: String = "X-Request-Id"

  private val scoped: ScopedValue[String] = ScopedValue.newInstance()

  /** The id of the request this thread is answering, or `None` outside one. */
  def current: Option[String] = if (scoped.isBound) Some(scoped.get) else None

  /** The id to answer a request under: the one it arrived with if that [[isSafe]], a fresh one
    * otherwise. An unsafe id is replaced, never refused: the header is a courtesy from the caller,
    * not a reason to turn the request away.
    */
  private[eezo] def of(arrived: Option[String]): String = arrived.filter(isSafe).getOrElse(fresh())

  /** Whether an incoming id can be kept as it is: 1 to 128 ASCII letters, digits, `.`, `_`, `:` or
    * `-`. The id goes into every log line for the request and into a response header, so anything
    * that could break a line, forge a field or bloat the log is replaced. Every common shape
    * passes: a UUID, a hex string, a Heroku or AWS request id.
    */
  private[eezo] def isSafe(id: String): Boolean =
    id.length >= 1 && id.length <= 128 && id.forall(isSafeChar)

  private def isSafeChar(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
      c == '.' || c == '_' || c == ':' || c == '-'

  private[eezo] def fresh(): String = UUID.randomUUID().toString

  /** Runs `body` with `id` as [[current]], on this thread, for the whole of `body`. */
  private[eezo] def within[A](id: String)(body: => A): A =
    ScopedValue.where(scoped, id).call(() => body)
}
