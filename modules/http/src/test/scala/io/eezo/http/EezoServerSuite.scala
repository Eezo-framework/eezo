package io.eezo.http

import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import io.eezo.core.html.Html
import io.eezo.core.html.Tags.*
import io.eezo.core.support.Captured.captured
import org.eclipse.jetty.util.thread.VirtualThreadPool
import org.eclipse.jetty.websocket.server.WebSocketUpgradeHandler

/** The server, booted for real on an ephemeral port and driven over the loopback.
  *
  * This is the suite that retires the risk `research/http-server.md` section 12 names: four
  * configuration knobs whose Jetty defaults the research calls defects.
  */
class EezoServerSuite extends munit.FunSuite with ServerFixtures {

  private val hello: RouteTable =
    RouteTable(
      Seq(
        Route.Http(
          Method.GET,
          PathPattern.parse("/hello"),
          _ => Response.Ok(html(body(h1("hello, eezo"))))
        )
      )
    )

  test("run blocks until stop brings the server down, then returns and frees the port") {
    // `run` hands back no handle, so it goes on its own thread and `stop` is the way back. That
    // thread ends normally, not by interrupt: the same unwinding a SIGTERM causes through the
    // shutdown hook, which is what lets whatever wrapped `run` reach its `finally`.
    val port     = freePort()
    var returned = false
    val runner   = new Thread(
      () => {
        HttpServer.run(port, hello)
        returned = true
      },
      "eezo-run"
    )
    runner.setDaemon(true)
    runner.start()
    try assertEquals(awaiting(port, "/hello").statusCode(), 200)
    finally {
      HttpServer.stop()
      runner.join(5000)
    }
    assert(returned, "run did not return after stop")
    intercept[java.io.IOException](get(port, "/hello"))
  }

  // Here rather than with the other drain tests: `run` and `stop` share one slot for the whole
  // process, and suites run side by side, so every test that uses them lives in this one suite,
  // where they run one after the other.
  test("stop on a server run is holding goes through the same drain and returns without throwing") {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val held    = RouteTable(
      Seq(
        Route.Http(
          Method.GET,
          PathPattern.parse("/held"),
          _ => {
            entered.countDown()
            release.await()
            Response.Ok(Html.text("finished"))
          }
        )
      )
    )
    val port     = freePort()
    var returned = false
    val runner   = new Thread(
      () => {
        HttpServer.run(port, held, HttpConfig(secret = secret))
        returned = true
      },
      "eezo-drain-run"
    )
    runner.setDaemon(true)
    runner.start()
    try {
      assertEquals(awaiting(port, HttpServer.HealthPath).statusCode(), 200)
      val _ = client.sendAsync(
        HttpRequest.newBuilder(URI.create(s"http://$Loopback:$port/held")).GET().build(),
        HttpResponse.BodyHandlers.ofString()
      )
      assert(entered.await(5, TimeUnit.SECONDS), "the held handler never started")
      val began = System.nanoTime()
      HttpServer.stop()
      val took = Duration.ofNanos(System.nanoTime() - began)
      assert(clue(took).compareTo(HttpServer.StopTimeout) >= 0, "stop did not wait on the drain")
      assert(clue(took).compareTo(HttpServer.StopTimeout.plusSeconds(1)) < 0, "stop overran")
    } finally {
      release.countDown()
      HttpServer.stop()
      runner.join(5000)
    }
    assert(returned, "run did not return after stop")
  }

  // Here for the same reason: `serve` ends in `run`, and `run` owns the one slot.
  test("the layout an application names is the one its server frames content in") {
    val chosen = freePort()
    val app    = new HttpApp {
      override def routes: RouteTable =
        RouteTable(Seq(Route.Http(Method.GET, PathPattern.parse("/"), _ => Response.Ok(p("hi")))))
      override def port: Int      = chosen
      override def layout: Layout = (_, _, content) => html(body(div(content)))
    }
    val runner = new Thread(() => { val _ = app.run(Nil) }, "eezo-layout-run")
    runner.setDaemon(true)
    runner.start()
    try
      assertEquals(
        awaiting(chosen, "/").body(),
        "<!DOCTYPE html><html><body><div><p>hi</p></div></body></html>"
      )
    finally {
      HttpServer.stop()
      runner.join(5000)
    }
  }

  private def bootedWith(
      variables: Map[String, String],
      args: List[String]
  ): (String, List[String]) = {
    val chosen = freePort()
    val app    = new HttpApp {
      override def routes: RouteTable = RouteTable(
        Seq(
          Route.Http(
            Method.GET,
            PathPattern.parse("/client"),
            request =>
              Response(200, Nil, Body.Bytes(request.sourceIps.client.getHostAddress.getBytes))
          )
        )
      )
      override def port: Int                                      = chosen
      override def secret: Secret                                 = Secret.throwaway()
      override private[eezo] def environment: Map[String, String] = variables
    }
    @volatile var printed = ""
    val runner            = new Thread(
      () => printed = captured(app.run(args))._2,
      "eezo-client-ip-run"
    )
    runner.setDaemon(true)
    runner.start()
    val client =
      try {
        val _ = awaiting(chosen, HttpServer.HealthPath)
        send(chosen, "GET", "/client", None, Seq("Fly-Client-IP" -> "198.51.100.4")).body()
      } finally {
        HttpServer.stop()
        runner.join(5000)
      }
    (client, printed.linesIterator.map(_.replace(chosen.toString, "PORT")).toList)
  }

  private val fromTheHeader =
    "[eezo] the Client IP comes from the Fly-Client-IP header, which EEZO_CLIENT_IP_HEADER names"

  test("an application takes the Client IP header from its environment, and says so at boot") {
    val declared = Map("EEZO_CLIENT_IP_HEADER" -> "Fly-Client-IP")
    assertEquals(bootedWith(declared, Nil), ("198.51.100.4", List(fromTheHeader)))
    val (client, printed) = bootedWith(declared, List("dev"))
    assertEquals(client, "198.51.100.4")
    assertEquals(printed.takeRight(2), List(fromTheHeader, "serving on http://localhost:PORT"))
  }

  test("an application whose environment names no Client IP header reads none") {
    assertEquals(
      bootedWith(Map.empty, Nil),
      (Loopback, List("[eezo] the Client IP is the Peer IP: EEZO_CLIENT_IP_HEADER names no header"))
    )
  }

  test("dev prints no routes marker when the environment does not ask for the markers") {
    val (_, printed) = bootedWith(Map.empty, List("dev"))
    assertEquals(printed.filter(_.startsWith("eezo dev: ")), Nil)
    assertEquals(printed.last, "serving on http://localhost:PORT")
  }

  test("stop with nothing running is a no-op") {
    HttpServer.stop()
  }

  test("a handwritten route renders HTML produced by the core DSL") {
    serving(hello) { (_, port) =>
      val response = get(port, "/hello")
      assertEquals(response.statusCode(), 200)
      assertEquals(
        response.headers().firstValue("Content-Type").orElse(""),
        "text/html; charset=utf-8"
      )
      assertEquals(response.body(), "<html><body><h1>hello, eezo</h1></body></html>")
    }
  }

  test("the handler runs on a virtual thread") {
    val routes = RouteTable(
      Seq(
        Route.Http(
          Method.GET,
          PathPattern.parse("/thread"),
          _ => Response.Ok(Html.text(s"virtual=${Thread.currentThread().isVirtual}"))
        )
      )
    )
    serving(routes) { (_, port) =>
      assertEquals(get(port, "/thread").body(), plainly("virtual=true"))
    }
  }

  test("the thread pool is a VirtualThreadPool with no semaphore ceiling") {
    serving(hello) { (server, _) =>
      val pool = server.jetty.getThreadPool match {
        case p: VirtualThreadPool => p
        case other => fail(s"expected a VirtualThreadPool, got ${other.getClass.getName}")
      }
      assertEquals(pool.getMaxConcurrentTasks, 0)
    }
  }

  test("the WebSocket container overrides the three defaults the research calls defects") {
    serving(hello) { (server, _) =>
      val upgrade = Option(server.jetty.getDescendant(classOf[WebSocketUpgradeHandler]))
        .getOrElse(fail("the handler tree has no WebSocketUpgradeHandler"))
      val container = upgrade.getServerWebSocketContainer
      assertEquals(container.getIdleTimeout, Duration.ofMinutes(5))
      assertEquals(container.getMaxTextMessageSize, 1L * 1024 * 1024)
      assertEquals(container.getMaxOutgoingFrames, 64)
    }
  }

  test("an unmatched path is eezo's own 404 page, not Jetty's") {
    serving(hello) { (_, port) =>
      val response = getPage(port, "/nope")
      assertEquals(response.statusCode(), 404)
      assert(clue(response.body()).contains("404 Not Found"))
      assert(clue(response.body()).contains("/nope"))
    }
  }

  test("a matched path with the wrong method is a 405 carrying Allow") {
    serving(hello) { (_, port) =>
      val response = client.send(
        HttpRequest.newBuilder(URI.create(s"http://$Loopback:$port/hello")).DELETE().build(),
        HttpResponse.BodyHandlers.ofString()
      )
      assertEquals(response.statusCode(), 405)
      assertEquals(response.headers().firstValue("Allow").orElse(""), "GET")
    }
  }

  test("a body over the cap is a 413, and the handler never runs") {
    @volatile var ran = false
    val routes        = RouteTable(
      Seq(
        Route.Http(
          Method.POST,
          PathPattern.parse("/upload"),
          _ => { ran = true; Response.Ok(Html.text("ok")) }
        )
      )
    )
    serving(routes, maxBodySize = 16) { (_, port) =>
      val response = client.send(
        HttpRequest
          .newBuilder(URI.create(s"http://$Loopback:$port/upload"))
          .POST(HttpRequest.BodyPublishers.ofString("x" * 64))
          .build(),
        HttpResponse.BodyHandlers.ofString()
      )
      assertEquals(response.statusCode(), 413)
      assert(!ran)
    }
  }

  test("a body of exactly the cap reaches the handler, and one byte more is a 413") {
    val browser = handed()
    val form    = s"${Csrf.Field}=${browser.token.value}"
    val routes  = RouteTable(
      Seq(
        Route.Http(
          Method.POST,
          PathPattern.parse("/upload"),
          request => Response.Ok(Html.text(request.body.length.toString))
        )
      )
    )
    serving(routes, maxBodySize = form.length.toLong) { (_, port) =>
      val atTheCap = send(port, "POST", "/upload", Some(browser.cookie), form = Some(form))
      assertEquals(atTheCap.statusCode(), 200)
      assertEquals(atTheCap.body(), plainly(form.length.toString))
      val over = send(port, "POST", "/upload", Some(browser.cookie), form = Some(form + "&"))
      assertEquals(over.statusCode(), 413)
    }
  }

  test("a body over the cap is a 413 before the rest of it arrives") {
    serving(hello, maxBodySize = 16) { (_, port) =>
      val socket = new java.net.Socket(Loopback, port)
      try {
        socket.setSoTimeout(5000)
        socket.getOutputStream.write(
          ("POST /hello HTTP/1.1\r\nHost: localhost\r\nContent-Length: 1024\r\n\r\n" + "x" * 32)
            .getBytes(StandardCharsets.US_ASCII)
        )
        val reply = new java.io.BufferedReader(
          new java.io.InputStreamReader(socket.getInputStream, StandardCharsets.US_ASCII)
        )
        assertEquals(reply.readLine(), "HTTP/1.1 413 Payload Too Large")
      } finally socket.close()
    }
  }

  test("a handler reads the query string, the form body and the path parameters") {
    val routes = RouteTable(
      Seq(
        Route.Http(
          Method.POST,
          PathPattern.parse("/widgets/:id"),
          req =>
            Response.Ok(
              Html.text(
                s"${req.param[Int]("id")}|${req.queryParam("q").getOrElse("")}|${req.form.getOrElse("name", Nil).mkString}"
              )
            )
        )
      )
    )
    serving(routes) { (_, port) =>
      val response = submit(port, "/widgets/7?q=hi", handed(), "name=Tom+%26+Jerry")
      assertEquals(response.body(), plainly("7|hi|Tom &amp; Jerry"))
    }
  }

  test("a malformed percent escape in the query string or the form body is a 400, not a 500") {
    @volatile var ran = false
    val routes        = RouteTable(
      Seq(
        Route.Http(
          Method.GET,
          PathPattern.parse("/search"),
          _ => { ran = true; Response.Ok(Html.text("ok")) }
        ),
        Route.Http(
          Method.POST,
          PathPattern.parse("/widgets"),
          req => { ran = true; Response.Ok(Html.text(req.form.toString)) }
        )
      )
    )
    serving(routes) { (_, port) =>
      // `%FF` and `%C3` are well formed escapes, but the bytes they name are not UTF-8.
      for (query <- Seq("q=%", "q=%zz", "%=1", "q=%FF", "q=%C3")) {
        val reply = rawGet(port, s"/search?$query", Seq("Accept: text/html"))
        assert(clue(reply).startsWith("HTTP/1.1 400 "), clue(query))
        assert(
          reply.contains("<p>the query string is not valid percent encoded UTF-8</p>"),
          clue(query)
        )
      }
      // The form body is held to the same rule as the query string.
      for (
        body <- Seq("name=%", "name=50%", "%zz=1", "name=%FF", "name=%C3", "name=a%C3b", "%C3%28=1")
      ) {
        val response = submit(port, "/widgets", handed(), body, Seq(NamesHtml))
        assertEquals(response.statusCode(), 400, clue(body))
        assert(
          clue(response.body()).contains(
            "<p>the form body is not valid percent encoded UTF-8</p>"
          ),
          clue(body)
        )
      }
      assert(!ran)
    }
  }

  test("the query string and the form body agree on the edge sequences of UTF-8") {
    val routes = RouteTable(
      Seq(
        Route.Http(Method.GET, PathPattern.parse("/search"), _ => Response.Ok(Html.text("ok"))),
        Route.Http(
          Method.POST,
          PathPattern.parse("/widgets"),
          req => Response.Ok(Html.text(req.form.toString))
        )
      )
    )
    serving(routes) { (_, port) =>
      for (escape <- Seq("%C0%AF", "%ED%A0%80", "%F4%90%80%80", "%EF%BF%BE", "%c3%a9")) {
        val query = rawGet(port, s"/search?q=$escape").startsWith("HTTP/1.1 400 ")
        val form  = submit(port, "/widgets", handed(), s"name=$escape").statusCode() == 400
        assertEquals(form, query, clue(escape))
      }
    }
  }

  test("a byte body is written as it stands, with the headers the handler set") {
    val routes = RouteTable(
      Seq(
        Route.Http(
          Method.GET,
          PathPattern.parse("/bytes"),
          _ =>
            Response(
              200,
              Seq("Content-Type" -> "text/plain; charset=utf-8"),
              Body.Bytes("hi".getBytes("UTF-8"))
            )
        )
      )
    )
    serving(routes) { (_, port) =>
      val response = get(port, "/bytes")
      assertEquals(response.body(), "hi")
      assertEquals(
        response.headers().firstValue("Content-Type").orElse(""),
        "text/plain; charset=utf-8"
      )
    }
  }

  test("an exception a handler throws is a redacted 500 in production and the message in dev") {
    val routes = RouteTable(
      Seq(
        Route.Http(
          Method.GET,
          PathPattern.parse("/boom"),
          _ => throw new IllegalStateException("connection refused")
        )
      )
    )
    serving(routes) { (_, port) =>
      val response = get(port, "/boom")
      assertEquals(response.statusCode(), 500)
      assert(!clue(response.body()).contains("connection refused"))
    }
    serving(routes, dev = true) { (_, port) =>
      assert(clue(get(port, "/boom").body()).contains("connection refused"))
    }
  }

  test("a form POST carrying _method=DELETE is dispatched to the DELETE route") {
    val routes = RouteTable(
      Seq(
        Route.Http(
          Method.POST,
          PathPattern.parse("/widgets/:id"),
          _ => Response.Ok(Html.text("posted"))
        ),
        Route.Http(
          Method.DELETE,
          PathPattern.parse("/widgets/:id"),
          req => Response.Ok(Html.text(s"destroyed ${req.param[String]("id")}"))
        )
      )
    )
    serving(routes) { (_, port) =>
      val response = submit(port, "/widgets/7", handed(), "_method=DELETE")
      assertEquals(response.body(), plainly("destroyed 7"))
    }
  }

  test("the dev server appends the reload client inside body, and production serves none") {
    serving(hello, dev = true) { (_, port) =>
      val page = get(port, "/hello").body()
      assert(clue(page).startsWith("<html><body><h1>hello, eezo</h1><script>"))
      assert(clue(page).endsWith("</script></body></html>"))
    }
    serving(hello) { (_, port) =>
      assertEquals(get(port, "/hello").body(), "<html><body><h1>hello, eezo</h1></body></html>")
    }
  }

  test("the dev server's own 404 page carries the reload client too") {
    serving(hello, dev = true) { (_, port) =>
      val response = getPage(port, "/nope")
      assertEquals(response.statusCode(), 404)
      assert(clue(response.body()).contains("<script>"))
    }
  }

  test("an HTTP GET on the reload path is an ordinary 404 on the dev server") {
    serving(hello, dev = true) { (_, port) =>
      assertEquals(get(port, Reload.path).statusCode(), 404)
    }
  }

  /** The whole reply, status line, headers and body, to a `GET` sent over a bare socket, for a
    * target the JDK's client refuses to send, such as a query string with a malformed percent
    * escape.
    */
  private def rawGet(port: Int, target: String, headers: Seq[String] = Nil): String = {
    val socket = new java.net.Socket(Loopback, port)
    try {
      socket.setSoTimeout(5000)
      socket.getOutputStream.write(
        (s"GET $target HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n" +
          headers.map(_ + "\r\n").mkString + "\r\n")
          .getBytes(StandardCharsets.US_ASCII)
      )
      new String(socket.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
    } finally socket.close()
  }
}
