package io.eezo.http

import io.eezo.core.html.Url

/** A response body.
  *
  * `Stream` is deliberately absent and reserved: `Html.renderTo` already writes into a builder, so
  * the case can arrive without reshaping anything here.
  */
enum Body {

  /** Bytes, already encoded. What anything that is not a page comes back as. */
  case Bytes(value: Array[Byte])

  case Html(value: io.eezo.core.html.Html)

  /** JSON, already serialized. A case of its own rather than `Bytes` with a header beside it,
    * because what a body is decides how it goes out: the server encodes it as UTF-8, the only
    * encoding RFC 8259 allows between systems, and names it JSON unless the response already names
    * a type of its own, and nothing that frames a page reaches into it. Text rather than a value,
    * because eezo serializes nothing an application owns: the serializer is the application's.
    */
  case Json(text: String)

  case Empty

  /** The page rewritten by `f` when this is one, and this body untouched otherwise: `Bytes` is user
    * encoded and opaque even with an HTML content type, and `Json` is no page at all. The one shape
    * a mount's rewrite and the dev server's reload injection share.
    */
  private[http] def mapHtml(f: io.eezo.core.html.Html => io.eezo.core.html.Html): Body =
    this match {
      case Html(page) => Html(f(page))
      case other      => other
    }
}

/** A response, as a value.
  *
  * The status is a plain `Int`, reached through the named constructors below, because a framework
  * that cannot return 418 is a framework people work around. Headers are an ordered `Seq` that
  * permits duplicates, deliberately asymmetric with the request's `Map`: writing wants order and
  * repetition, `Set-Cookie` being both, while reading wants keyed lookup. The session is carried as
  * a value beside them rather than pre-rendered into one, because signing needs the secret and the
  * handler does not have it.
  */
final case class Response(
    status: Int,
    headers: Seq[(String, Url | String)],
    body: Body,
    session: Option[Session] = None
) {

  /** Appends a header, keeping any header of the same name that is already there.
    *
    * The value is the same `Url | String` the header list carries, so a `Location` that still
    * travels with its mount can be added to a response that already exists. Widened rather than
    * overloaded, because `String` conforms to the union and every call site that passes one keeps
    * compiling and keeps meaning a finished value.
    */
  def withHeader(name: String, value: Url | String): Response =
    copy(headers = headers :+ (name -> value))

  /** Sets a cookie: one more `Set-Cookie` header, rendered by the cookie itself. The session cookie
    * never goes through here from user code; it is written once, from [[session]], after dispatch.
    */
  def withCookie(cookie: Cookie): Response = withHeader("Set-Cookie", cookie.render)

  /** The session this response keeps: usually the request's, amended. `None`, the default, keeps
    * the request's session exactly as the handler saw it, so a handler that only reads costs
    * nothing. The cookie itself is written once, after dispatch, and only when the session changed.
    */
  def withSession(session: Session): Response = copy(session = Some(session))

  /** The first value carried under this name, as it goes on the wire.
    *
    * A header value is a [[Url]] or a `String`, and every reader wants the one spelling, so the
    * flattening lives here rather than at each site that has to ask what a `Location` says.
    */
  def header(name: String): Option[String] =
    headers.collectFirst {
      case (key, value) if key.equalsIgnoreCase(name) => Response.renderUrl(value)
    }

  /** This response as served from under `prefix`: the mounted URLs in its page and in its headers
    * take the prefix, and everything else is left as its author wrote it.
    *
    * `Route.under` is the only caller. It walks the response rather than telling the handler where
    * it is mounted, because a handler that had to be told would be a handler every user has to
    * remember to ask.
    */
  private[http] def under(prefix: String): Response =
    copy(
      headers = headers.map {
        case (name, url: Url) => name -> url.under(prefix)
        case header           => header
      },
      body = body.mapHtml(_.under(prefix))
    )
}

/** Named constructors stop at `Ok`, `Created` and `Redirect` because those are the only responses
  * that carry structure beyond a bare code: a page or a model for the first, a model for the
  * second, a Location for the third. A `NotFound` constructor is deliberately absent even though it
  * would round out the set: eezo's own failure statuses are reached by throwing the sealed set in
  * `Errors.scala`, which `Boundary` catches and renders as a full RFC 9457 problem, a page or an
  * `application/problem+json` document. A `Response.NotFound` would read as the way to say 404
  * while returning an empty body, skipping that answer entirely, and it would sit one letter from
  * the `NotFound` exception that does produce it. Every status eezo does not give a name to,
  * including 404 when it is reached outside that thrown path, goes through `status` instead.
  */
object Response {

  /** The one HTML content type in the package, with the charset every HTML body is encoded in.
    * `private[http]` rather than `private`, because `Boundary` renders error pages at their own
    * statuses and must name the same header; a second copy of the literal would drift silently,
    * since each copy is pinned by its own suite.
    */
  private[http] val HtmlContentType = "Content-Type" -> "text/html; charset=utf-8"

  /** What a [[Body.Json]] goes out as when its response names no type of its own. Beside the HTML
    * one so that the content types the package writes itself are spelled in one place.
    */
  private[http] val JsonContentType = "Content-Type" -> "application/json; charset=utf-8"

  /** RFC 9457 section 6.1's media type, which `Boundary` writes for a failure on an API route. With
    * no charset, because JSON has one encoding only.
    */
  private[http] val ProblemJsonContentType = "Content-Type" -> "application/problem+json"

  /** A 200 carrying a page. */
  def Ok(html: io.eezo.core.html.Html): Response =
    Response(200, Seq(HtmlContentType), Body.Html(html))

  /** A 200 carrying a model as JSON, written by its [[api.Serde]].
    *
    * An overload of `Ok` rather than a constructor named after JSON: the status is in the name and
    * the format in the body's type, as it is for a page. A page still picks the overload above,
    * because a parameter of type `Html` is more specific than a type parameter, so a catch all
    * adapter in scope cannot send a page out as JSON. It does make any other value, a `String`
    * included, a model with a Serde once the adapter is imported. No content type is set here: the
    * server names a [[Body.Json]] when the response names none.
    */
  def Ok[A](value: A)(using serde: api.Serde[A]): Response =
    Response(200, Seq.empty, Body.Json(serde.serialize(value)))

  /** A 201 carrying the model an API route just made, written by its [[api.Serde]]. The `Location`
    * of the new row is the handler's to add, since only the handler knows where the row lives.
    */
  def Created[A](value: A)(using serde: api.Serde[A]): Response =
    Response(201, Seq.empty, Body.Json(serde.serialize(value)))

  /** A 303, which is the redirect a form POST wants: the follow-up is a GET. */
  def Redirect(location: String): Response =
    Response(303, Seq("Location" -> location), Body.Empty)

  /** The same 303 for an address that still travels with its mount, which is what a derived write
    * redirects to. Overloaded rather than widened, so that a `String` location keeps meaning a
    * finished address and reads as one at the call site.
    */
  def Redirect(location: Url): Response =
    Response(303, Seq("Location" -> location), Body.Empty)

  /** Any status at all, including the ones eezo does not model. */
  def status(code: Int): Response = Response(code, Seq.empty, Body.Empty)

  /** The one place in the package that asks which of the two spellings an address is written in.
    *
    * A `String` in a `Location` or a form's `action` is a finished address, which is exactly what
    * [[Url.Absolute]] means, so lifting one loses nothing: a mount leaves both alone and both
    * render verbatim. Only rendering goes through here. `Response.under` still matches on [[Url]]
    * itself, because a header value that was never an address, `Allow` among them, is not eezo's to
    * call one.
    */
  private[http] def asUrl(value: Url | String): Url = value match {
    case url: Url      => url
    case plain: String => Url.Absolute(plain)
  }

  /** An address as it goes on the wire, whichever way it was written. An unresolved [[Url.Mounted]]
    * flattens to its bare payload, matching what the HTML renderer does with one: a response served
    * outside any mount is a response at no prefix.
    */
  private[http] def renderUrl(value: Url | String): String = asUrl(value).path
}

/** What a route runs.
  *
  * Flat, with no capability in its type: capabilities live in the *user's* signature, as `using`
  * parameters, and are closed over when the generated table is built. That keeps `RouteTable` from
  * being generic over a union of every capability any route in the application needs.
  */
type Handler = Request => Response
