package io.eezo.http

import java.util.Locale

import scala.annotation.tailrec

import io.eezo.core.html.*
import io.eezo.core.internal.Json

private[http] object Boundary {

  /** What a 500 says to the world when `dev` is false. */
  private val Redacted = "The server encountered an unexpected error."

  /** Everything the boundary decides about a failure, in one pass over it: the `Problem` it becomes
    * and any headers earned along the way. `Allow` on a 405 and the challenge on a 401 are the only
    * headers eezo decides itself, and they are decided here rather than on a second match, because
    * `Problem` (RFC 9457's data model) has no room for a header that is not part of that model.
    */
  private[http] final case class Resolution(
      problem: Problem,
      headers: Seq[(String, String)] = Seq.empty
  )

  /** The single exhaustive match. `errorResponse` is read off one call to this, so a failure is
    * matched once rather than once per question asked about it.
    *
    * The `case other` arm is what makes `InternalServerError` reachable: a throwable outside eezo's
    * set and outside the `problems` hook is wrapped in it and re-matched, so the boundary carries
    * the one 500 case rather than two.
    */
  def resolve(failure: Throwable, path: String, config: HttpConfig): Resolution = failure match {
    case e: EezoException =>
      e match {
        case BadRequest(detail)   => Resolution(Problem(400, detail, path))
        case Unauthorized(detail) =>
          Resolution(Problem(401, detail, path), Seq("WWW-Authenticate" -> "Bearer"))
        case Forbidden(detail)         => Resolution(Problem(403, detail, path))
        case NotFound(_)               => Resolution(Problem(404, e.getMessage, path))
        case MethodNotAllowed(allowed) =>
          Resolution(Problem(405, e.getMessage, path), Seq("Allow" -> allowed.mkString(", ")))
        case PayloadTooLarge(_)           => Resolution(Problem(413, e.getMessage, path))
        case Conflict(detail)             => Resolution(Problem(409, detail, path))
        case UnprocessableContent(detail) => Resolution(Problem(422, detail, path))
        case NotImplemented(_)            => Resolution(Problem(501, e.getMessage, path))
        case InternalServerError(cause)   =>
          Resolution(Problem(500, if (config.dev) messageOf(cause) else Redacted, path))
      }

    case other =>
      config.problems.lift(other) match {
        case Some(problem) => Resolution(problem)
        case None          => resolve(InternalServerError(other), path, config)
      }
  }

  def toResponse(resolution: Resolution): Response =
    withHeaders(
      Response(
        resolution.problem.status,
        Seq(Response.HtmlContentType),
        Body.Html(render(resolution.problem))
      ),
      resolution
    )

  def toProblemJson(resolution: Resolution): Response = {
    val problem = resolution.problem
    val members = Json.Obj(
      List(
        "type"     -> Json.Str(problem.tpe),
        "title"    -> Json.Str(problem.title),
        "status"   -> Json.Num(problem.status.toLong),
        "detail"   -> Json.Str(problem.detail),
        "instance" -> Json.Str(problem.instance)
      )
    )
    withHeaders(
      Response(
        problem.status,
        Seq(Response.ProblemJsonContentType),
        Body.Json(Json.render(members))
      ),
      resolution
    )
  }

  private def withHeaders(response: Response, resolution: Resolution): Response =
    resolution.headers.foldLeft(response) { case (built, (name, value)) =>
      built.withHeader(name, value)
    }

  def errorResponse(failure: Throwable, path: String, config: HttpConfig): Response =
    toResponse(resolve(failure, path, config))

  def isBrowser(accept: Seq[String]): Boolean =
    accept.flatMap(splitOutsideQuotes(_, ',')).exists { item =>
      splitOutsideQuotes(item.toLowerCase(Locale.ROOT), ';').map(_.trim) match {
        case "text/html" :: parameters => !parameters.exists(refusesRange)
        case _                         => false
      }
    }

  private def splitOutsideQuotes(text: String, separator: Char): List[String] = {
    @tailrec def go(at: Int, start: Int, quoted: Boolean, parts: List[String]): List[String] =
      if (at >= text.length) (text.substring(start) :: parts).reverse
      else if (quoted) go(at + quotedStep(text.charAt(at)), start, text.charAt(at) != '"', parts)
      else if (text.charAt(at) == separator)
        go(at + 1, at + 1, quoted, text.substring(start, at) :: parts)
      else go(at + 1, start, text.charAt(at) == '"', parts)
    go(0, 0, quoted = false, Nil)
  }

  private def quotedStep(char: Char): Int = if (char == '\\') 2 else 1

  private def refusesRange(parameter: String): Boolean =
    parameter.split("=", 2) match {
      case Array(name, value) if name.trim == "q" => value.trim.toDoubleOption.contains(0.0)
      case _                                      => false
    }

  /** A stack trace is worth a log at ERROR when the server is at fault. A 4xx is a client mistake,
    * and logging it at ERROR is how log noise starts.
    */
  def logsStackTrace(status: Int): Boolean = status >= 500

  /** eezo's own error page, as content with its title beside it, so that it comes back in the
    * application's layout like any other page.
    */
  private def render(problem: Problem): Html =
    title(s"${problem.status} ${problem.title}") ++
      h1(s"${problem.status} ${problem.title}") ++
      p(problem.detail) ++
      p(small(problem.instance))

  private def messageOf(cause: Throwable): String =
    Option(cause.getMessage).getOrElse(cause.toString)
}
