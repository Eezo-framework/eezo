package io.eezo.http

import java.net.http.HttpResponse
import java.util.logging.Handler as LogHandler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

import scala.jdk.CollectionConverters.*

import io.eezo.core.RequestId
import io.eezo.core.html.*
import io.eezo.core.internal.Json

class BrowserOrProgramSuite extends munit.FunSuite with ServerFixtures {

  private final class Locked extends RuntimeException("the post is locked")

  private def routes(failure: => Throwable = NotFound("/x")): RouteTable =
    RouteTable(
      Seq(
        Route.Http(Method.GET, PathPattern.parse("/page/:id"), _ => throw failure),
        Route.handwritten(Method.GET, "/api/:id", (_: api.Request) => throw failure),
        Route.Http(Method.GET, PathPattern.parse("/ok"), _ => Response.Ok(p("fine"))),
        Route.Http(
          Method.POST,
          PathPattern.parse("/form"),
          req => Response.Ok(p(req.form.toString))
        )
      )
    )

  private def asking(
      port: Int,
      path: String,
      accept: Seq[String],
      method: String = "GET",
      form: Option[String] = None,
      id: String = "anonymous"
  ): HttpResponse[String] =
    send(port, method, path, None, (RequestId.Header -> id) +: accept.map("Accept" -> _), form)

  private def contentType(response: HttpResponse[String]): Seq[String] =
    response.headers().allValues("Content-Type").asScala.toSeq

  private def vary(response: HttpResponse[String]): Seq[String] =
    response.headers().allValues("Vary").asScala.toSeq

  private def assertPage(response: HttpResponse[String]): Unit = {
    assertEquals(contentType(response), Seq("text/html; charset=utf-8"), response.body())
    assertEquals(vary(response), Seq("Accept"))
  }

  private def assertProblemDocument(response: HttpResponse[String]): Unit = {
    assertEquals(contentType(response), Seq("application/problem+json"), response.body())
    assertEquals(vary(response), Seq("Accept"))
    assert(Json.parse(response.body()).isRight, response.body())
  }

  private def inEitherShape(status: Int)(
      ask: Seq[String] => HttpResponse[String]
  ): (HttpResponse[String], HttpResponse[String]) = {
    val program = ask(Nil)
    assertEquals(program.statusCode(), status)
    assertProblemDocument(program)
    val browser = ask(Seq("text/html"))
    assertEquals(browser.statusCode(), status)
    assertPage(browser)
    (program, browser)
  }

  private def member(response: HttpResponse[String], name: String): Json =
    Json.parse(response.body()) match {
      case Right(Json.Obj(fields)) =>
        fields.toMap.getOrElse(name, fail(s"no $name in ${response.body()}"))
      case other => fail(s"not a JSON object: $other in ${response.body()}")
    }

  private val table: Seq[(Option[String], Boolean)] = Seq(
    Some("text/html,application/xhtml+xml,*/*;q=0.8") -> true,
    Some("text/html")                                 -> true,
    Some("application/json, text/html")               -> true,
    Some("*/*")                                       -> false,
    None                                              -> false,
    Some("text/*")                                    -> false,
    Some("text/html;q=0")                             -> false,
    Some("application/json")                          -> false,
    Some("application/xml")                           -> false
  )

  table.foreach { (accept, page) =>
    val shape = if (page) "the page" else "a problem document"
    test(s"a 404 from matching answers Accept ${accept.getOrElse("absent")} with $shape") {
      serving(routes()) { (_, port) =>
        val response = asking(port, "/nowhere", accept.toSeq)
        assertEquals(response.statusCode(), 404)
        if (page) assertPage(response) else assertProblemDocument(response)
      }
    }
  }

  test("text/html is named whatever the case and the spaces around its parts") {
    serving(routes()) { (_, port) =>
      assertPage(asking(port, "/nowhere", Seq("TEXT/HTML")))
      assertPage(asking(port, "/nowhere", Seq("application/json ,  text/html ; q=0.5")))
      assertProblemDocument(asking(port, "/nowhere", Seq("text/html; Q = 0")))
    }
  }

  test("a method no route has on a routed path is a 405 with Allow in either shape") {
    serving(routes()) { (_, port) =>
      val (program, browser) = inEitherShape(405)(asking(port, "/ok", _, method = "DELETE"))
      assertEquals(program.headers().allValues("Allow").asScala.toSeq, Seq("GET"))
      assertEquals(browser.headers().allValues("Allow").asScala.toSeq, Seq("GET"))
    }
  }

  test("an unknown method is a 501 in either shape") {
    serving(routes()) { (_, port) =>
      val _ = inEitherShape(501)(asking(port, "/ok", _, method = "BREW"))
    }
  }

  test("a body over the cap is a 413 in either shape, refused before any route is matched") {
    serving(routes(), maxBodySize = 4) { (_, port) =>
      val big = Some("far more than four bytes")
      val _   = inEitherShape(413)(asking(port, "/nowhere", _, method = "POST", form = big))
    }
  }

  test("a query string that is not percent encoded UTF-8 is a 400 in either shape") {
    serving(routes()) { (_, port) =>
      val (program, browser) = inEitherShape(400)(asking(port, "/ok?q=%FF", _))
      assert(program.body().contains("the query string is not valid percent encoded UTF-8"))
      assert(browser.body().contains("<p>the query string is not valid percent encoded UTF-8</p>"))
    }
  }

  test("a form body that is not percent encoded UTF-8 is a 400 in either shape") {
    serving(routes()) { (_, port) =>
      val bad                = Some("name=%FF")
      val (program, browser) =
        inEitherShape(400)(asking(port, "/form", _, method = "POST", form = bad))
      assert(program.body().contains("the form body is not valid percent encoded UTF-8"))
      assert(browser.body().contains("<p>the form body is not valid percent encoded UTF-8</p>"))
    }
  }

  test("a refusal from a browser route's handler follows Accept, and the page keeps the layout") {
    serving(routes(NotFound("/page/7")), layout = marked) { (_, port) =>
      val (_, browser) = inEitherShape(404)(asking(port, "/page/7", _))
      assert(clue(browser.body()).contains("""<body class="framed"><h1>404 Not Found</h1>"""))
    }
  }

  test("a failure on an API route is a problem document whatever Accept says, with no Vary") {
    serving(routes(NotFound("/api/7"))) { (_, port) =>
      for (accept <- Seq(Nil, Seq("text/html"), Seq("*/*"))) {
        val response = asking(port, "/api/7", accept)
        assertEquals(response.statusCode(), 404)
        assertEquals(contentType(response), Seq("application/problem+json"))
        assertEquals(vary(response), Nil)
      }
    }
  }

  test("Accept sent on more than one field line is read as one list") {
    serving(routes()) { (_, port) =>
      assertPage(asking(port, "/nowhere", Seq("application/json", "text/html")))
      assertProblemDocument(asking(port, "/nowhere", Seq("application/json", "text/*")))
    }
  }

  test("a response that is not a failure carries no Vary and is the bytes it always was") {
    val redirecting = RouteTable(
      Seq(Route.Http(Method.GET, PathPattern.parse("/go"), _ => Response.Redirect("/ok")))
    )
    serving(routes()) { (_, port) =>
      for (accept <- Seq(Nil, Seq("text/html"), Seq("application/json"))) {
        val page = asking(port, "/ok", accept)
        assertEquals(page.statusCode(), 200)
        assertEquals(page.body(), plainly("<p>fine</p>"))
        assertEquals(vary(page), Nil)
        val health = asking(port, HttpServer.HealthPath, accept)
        assertEquals(health.statusCode(), 200)
        assertEquals(health.body(), "ok")
        assertEquals(vary(health), Nil)
      }
    }
    serving(redirecting) { (_, port) =>
      for (accept <- Seq(Nil, Seq("text/html"))) {
        val moved = asking(port, "/go", accept)
        assertEquals(moved.statusCode(), 303)
        assertEquals(vary(moved), Nil)
      }
    }
  }

  test("a problem document in dev and under a layout is the JSON and nothing else") {
    serving(routes(NotFound("/page/7")), dev = true, layout = marked) { (_, port) =>
      for (path <- Seq("/page/7", "/nowhere")) {
        val response = asking(port, path, Nil)
        assertProblemDocument(response)
        assertEquals(
          response.body(),
          Boundary.toProblemJson(Boundary.resolve(NotFound(path), path, HttpConfig())).body match {
            case Body.Json(text) => text
            case other           => fail(s"not a JSON body: $other")
          }
        )
      }
    }
  }

  test("a layout that throws answers a program with a problem document, a 500") {
    val broken: Layout = (_, _, _) => throw new IllegalStateException("the layout broke")
    serving(routes(), layout = broken) { (_, port) =>
      val (program, _) = inEitherShape(500)(asking(port, "/ok", _))
      assert(clue(program.body()).contains("The server encountered an unexpected error."))
    }
  }

  test("the page and the problem document of one failure carry the same status and detail") {
    val hook: PartialFunction[Throwable, Problem] = { case _: Locked =>
      Problem(status = 409, detail = "the post is locked", instance = "/page/1")
    }
    val cases: Seq[(Throwable, Boolean, String)] = Seq(
      (new Locked, false, "the post is locked"),
      (
        new IllegalStateException("password=hunter2"),
        false,
        "The server encountered an unexpected error."
      ),
      (new IllegalStateException("password=hunter2"), true, "password=hunter2"),
      (BadRequest("id is not a number"), false, "id is not a number")
    )
    for ((failure, dev, detail) <- cases)
      serving(routes(failure), dev = dev, problems = hook) { (_, port) =>
        val expected = Boundary.resolve(failure, "/page/1", HttpConfig(dev = dev, problems = hook))
        val program  = asking(port, "/page/1", Nil)
        val browser  = asking(port, "/page/1", Seq("text/html"))
        assertEquals(program.statusCode(), expected.problem.status)
        assertEquals(browser.statusCode(), expected.problem.status)
        assertEquals(expected.problem.detail, detail)
        assertEquals(member(program, "detail"), Json.Str(detail))
        assertEquals(member(program, "status"), Json.Num(expected.problem.status.toLong))
        assert(clue(browser.body()).contains(s"<p>$detail</p>"))
        if (!dev) assert(!program.body().contains("hunter2") && !browser.body().contains("hunter2"))
      }
  }

  test("a 401 challenges with Bearer on the page and on the problem document alike") {
    serving(routes(Unauthorized("who are you"))) { (_, port) =>
      for (accept <- Seq(Nil, Seq("text/html"))) {
        val response = asking(port, "/page/1", accept)
        assertEquals(response.statusCode(), 401)
        assertEquals(response.headers().allValues("WWW-Authenticate").asScala.toSeq, Seq("Bearer"))
      }
    }
  }

  test("a 500 is logged once with its request id, whichever shape answers it") {
    val failure = new IllegalStateException("boom")
    val logged  = errors("/page/9") {
      serving(routes(failure)) { (_, port) =>
        assertEquals(asking(port, "/page/9", Nil, id = "as-program").statusCode(), 500)
        assertEquals(asking(port, "/page/9", Seq("text/html"), id = "as-browser").statusCode(), 500)
      }
    }
    assertEquals(
      logged.sorted,
      Vector("500 on /page/9 request_id=as-browser", "500 on /page/9 request_id=as-program")
    )
  }

  test("no failure answer writes a session cookie, page or problem document") {
    serving(routes(NotFound("/page/1"))) { (_, port) =>
      for (path <- Seq("/page/1", "/nowhere"); accept <- Seq(Nil, Seq("text/html"))) {
        val response = asking(port, path, accept)
        assertEquals(response.statusCode(), 404)
        assertEquals(response.headers().allValues("Set-Cookie").asScala.toSeq, Nil)
      }
    }
  }

  private def errors(path: String)(body: => Unit): Vector[String] = {
    val logger  = Logger.getLogger("io.eezo.http")
    var lines   = Vector.empty[String]
    val handler = new LogHandler {
      override def publish(record: LogRecord): Unit =
        if (record.getLevel == Level.SEVERE && record.getMessage.split(' ').contains(path))
          synchronized { lines :+= record.getMessage }
      override def flush(): Unit = ()
      override def close(): Unit = ()
    }
    logger.addHandler(handler)
    try body
    finally logger.removeHandler(handler)
    handler.synchronized(lines)
  }
}
