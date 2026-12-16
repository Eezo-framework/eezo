package io.eezo.http

/** A failure, as RFC 9457 section 3's data model.
  *
  * One value, two renderings: eezo's error page and `application/problem+json`. An API route always
  * answers it as JSON. Anywhere else a caller that names `text/html` in `Accept`, which every
  * browser does, gets the page, and any other caller gets the JSON.
  *
  * `tpe` is RFC 9457's `type` member. It is `about:blank`, and `title` is the status phrase.
  */
final case class Problem(
    tpe: String,
    title: String,
    status: Int,
    detail: String,
    instance: String
)

object Problem {

  /** The usual way to build one: the title follows from the status. */
  def apply(status: Int, detail: String, instance: String): Problem =
    Problem("about:blank", phrase(status), status, detail, instance)

  /** The status phrases eezo can produce itself, plus the ones a `problems` hook is most likely to
    * reach for. Anything else is titled by its code, which is honest rather than invented.
    */
  private[http] def phrase(status: Int): String = status match {
    case 400   => "Bad Request"
    case 401   => "Unauthorized"
    case 403   => "Forbidden"
    case 404   => "Not Found"
    case 405   => "Method Not Allowed"
    case 409   => "Conflict"
    case 413   => "Content Too Large"
    case 422   => "Unprocessable Content"
    case 500   => "Internal Server Error"
    case 501   => "Not Implemented"
    case 503   => "Service Unavailable"
    case other => s"HTTP $other"
  }
}
