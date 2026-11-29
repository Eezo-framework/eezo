package io.eezo.core

import java.util.UUID

/** The label of the request being answered on this thread, if any.
  *
  * The server names every request as it arrives and answers it under that name: the one the caller
  * sent in [[Header]] when it is safe to keep, a fresh one otherwise. The response hands it back in
  * the same header, the access log line names it, and so can any line the application writes while
  * the request is answered, which is what lets one request's lines be found among everyone's.
  *
  * It lives in `core` because the code that logs during a request is spread over layers that cannot
  * see each other: `http` answers the request, `db` runs its queries, and a line from either names
  * the same request. It is held in a `ScopedValue` rather than on `Request`, because a query
  * several calls below a handler has no `Request` in hand, and a `ScopedValue` reaches it on the
  * virtual thread the request runs on without anything passing it down. A thread the request did
  * not start, such as a live page's own, carries none.
  */
object RequestId {

  /** The header a request id arrives in and leaves in. The name proxies and platforms already use
    * for it, so an id a load balancer assigned carries on through eezo's log unchanged.
    */
  val Header: String = "X-Request-Id"

  private val scoped: ScopedValue[String] = ScopedValue.newInstance()

  /** The id of the request this thread is answering, or `None` outside one. */
  def current: Option[String] = if (scoped.isBound) Some(scoped.get) else None

  /** The id a request is answered under: the one it arrived with when that one [[isSafe]], and a
    * fresh one otherwise. An unsafe id is replaced rather than refused, because the header is a
    * convenience the caller offers and never a reason to turn a request away.
    */
  private[eezo] def of(arrived: Option[String]): String = arrived.filter(isSafe).getOrElse(fresh())

  /** Whether an id that arrived from outside can be kept as it is: one to 128 characters, each a
    * letter, a digit or one of `.`, `_`, `:` and `-`. The id is written into every log line of the
    * request and into a response header, so anything that could break a line, forge a field or
    * swell a log is replaced, and every shape in common use passes: a UUID, a hex string, a Heroku
    * or AWS request id.
    */
  private[eezo] def isSafe(id: String): Boolean =
    id.length >= 1 && id.length <= 128 && id.forall(isSafeChar)

  private def isSafeChar(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
      c == '.' || c == '_' || c == ':' || c == '-'

  /** A random UUID, `3fa85f64-5717-4562-b3fc-2c963f66afa6`: the shape people and log tools
    * recognise as an id at a glance, the shape `Id` already uses, and one that passes [[isSafe]] as
    * it is. Its text is built from ASCII hex digits whatever the JVM's locale.
    */
  private[eezo] def fresh(): String = UUID.randomUUID().toString

  /** Runs `body` with `id` as [[current]], on this thread and for the whole of `body`. */
  private[eezo] def within[A](id: String)(body: => A): A =
    ScopedValue.where(scoped, id).call(() => body)
}
