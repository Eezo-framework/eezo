package io.eezo.http

import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Handler as LogHandler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

import scala.jdk.CollectionConverters.*

import io.eezo.core.RequestId
import org.eclipse.jetty.client.Request as HandshakeRequest
import org.eclipse.jetty.client.Response as HandshakeResponse
import org.eclipse.jetty.websocket.api.Session
import org.eclipse.jetty.websocket.client.ClientUpgradeRequest
import org.eclipse.jetty.websocket.client.JettyUpgradeListener
import org.eclipse.jetty.websocket.client.WebSocketClient

/** The request id on every response and the access log line for every answered request, tested
  * through a booted server, since both are written where every response passes.
  *
  * Suites run side by side in one JVM and all their servers log to the same logger, so a test never
  * takes "the next line". It gives its request an id of its own and waits for the line with that
  * id.
  */
class AccessLogSuite extends munit.FunSuite with ServerFixtures {

  // The line itself, with no server.

  private val entry =
    AccessLog.Entry("GET", "/posts/42", Some("/posts/:id"), 200, Some(1834L), "9f2c41e0")

  test("a line is its fields as key=value pairs, in a fixed order") {
    assertEquals(
      AccessLog.line(entry, 12_031_000L, None),
      "method=GET path=/posts/42 route=/posts/:id status=200 bytes=1834 duration_ms=12.031 " +
        "request_id=9f2c41e0"
    )
  }

  test("no route answered, no route field; a write that failed has no size and names its failure") {
    assertEquals(
      AccessLog
        .line(entry.copy(route = None, status = 404, bytes = None), 0L, Some("EofException")),
      "method=GET path=/posts/42 status=404 duration_ms=0.000 request_id=9f2c41e0 " +
        "failure=EofException"
    )
  }

  test("the duration is in milliseconds to the microsecond") {
    def duration(nanos: Long) = fieldsOf(AccessLog.line(entry, nanos, None))("duration_ms")
    assertEquals(duration(999L), "0.000")
    assertEquals(duration(1_000L), "0.001")
    assertEquals(duration(250_400L), "0.250")
    assertEquals(duration(3_000_000_000L), "3000.000")
  }

  test("a value that would split a field or a line is quoted and escaped") {
    assertEquals(AccessLog.quoted("/plain/path-1_2.3~"), "/plain/path-1_2.3~")
    assertEquals(AccessLog.quoted("/two words"), "\"/two words\"")
    assertEquals(AccessLog.quoted("/say \"hi\""), "\"/say \\\"hi\\\"\"")
    assertEquals(AccessLog.quoted("/a=b"), "\"/a=b\"")
    assertEquals(AccessLog.quoted("/back\\slash"), "\"/back\\\\slash\"")
    assertEquals(AccessLog.quoted("/forged\nmethod=GET"), "\"/forged\\u000amethod=GET\"")
    assertEquals(AccessLog.quoted("/forged\r"), "\"/forged\\u000d\"")
    // The two Unicode separators and the accented letter are built from their code points, so this
    // file holds no character an editor reads as a line break.
    val lineSeparator      = 0x2028.toChar
    val paragraphSeparator = 0x2029.toChar
    val eAcute             = 0xe9.toChar
    assertEquals(AccessLog.quoted(s"/sep${lineSeparator}arated"), "\"/sep\\u2028arated\"")
    assertEquals(AccessLog.quoted(s"/para${paragraphSeparator}graph"), "\"/para\\u2029graph\"")
    assertEquals(AccessLog.quoted(s"/caf$eAcute"), s"\"/caf$eAcute\"")
    assertEquals(AccessLog.quoted(""), "\"\"")
  }

  test("DEL and the C1 control characters are escaped, NEL among them") {
    // Built from code points, like the separators above. NEL (U+0085) is a line end to some log
    // readers; the rest are as invisible on a terminal as the C0 controls.
    val del   = 0x7f.toChar
    val first = 0x80.toChar
    val nel   = 0x85.toChar
    val last  = 0x9f.toChar
    val nbsp  = 0xa0.toChar
    assertEquals(AccessLog.quoted(s"/del$del"), "\"/del\\u007f\"")
    assertEquals(AccessLog.quoted(s"/next${nel}line"), "\"/next\\u0085line\"")
    assertEquals(AccessLog.quoted(s"/c1$first$last"), "\"/c1\\u0080\\u009f\"")
    // The first character past the block is printable: quoted, since it is not ASCII, but kept.
    assertEquals(AccessLog.quoted(s"/no${nbsp}break"), s"\"/no${nbsp}break\"")
  }

  // Through a booted server.

  private def text(content: String): Response =
    Response(200, Seq("Content-Type" -> "text/plain; charset=utf-8"), Body.Bytes(content.getBytes))

  private val echo: RouteTable = RouteTable(
    Seq(
      Route.Http(
        Method.GET,
        PathPattern.parse("/posts/:id"),
        request => text(s"post ${request.param[String]("id")}")
      ),
      Route.Http(
        Method.GET,
        PathPattern.parse("/whoami"),
        _ => text(RequestId.current.getOrElse("none"))
      ),
      Route.Http(
        Method.GET,
        PathPattern.parse("/missing/:id"),
        request => throw NotFound(request.path)
      ),
      Route.Http(
        Method.HEAD,
        PathPattern.parse("/posts/:id"),
        request => text(s"post ${request.param[String]("id")}")
      ),
      Route.Http(
        Method.GET,
        PathPattern.parse("/own-id"),
        _ => text("mine").withHeader(RequestId.Header, "set-by-the-handler")
      ),
      Route.Http(
        Method.GET,
        PathPattern.parse("/broken"),
        _ => throw new IllegalStateException("broken on purpose")
      )
    )
  )

  test("a matched request logs its method, path, route, status, size and id") {
    logging { log =>
      serving(echo) { (_, port) =>
        val response = send(port, "GET", "/posts/42?token=secret", None, ids("matched"))
        assertEquals(response.statusCode(), 200)
        assertEquals(header(response), Some("matched"))

        val line = log.await("matched")
        assertEquals(line("method"), "GET")
        assertEquals(line("path"), "/posts/42")
        assertEquals(line("route"), "/posts/:id")
        assertEquals(line("status"), "200")
        assertEquals(line("bytes"), response.body().getBytes("UTF-8").length.toString)
        assert(line("duration_ms").matches("\\d+\\.\\d{3}"), clue(line))
        assertEquals(line.get("failure"), None)
      }
    }
  }

  test("the query string, which is where credentials ride, never reaches the line") {
    logging { log =>
      serving(echo) { (_, port) =>
        send(port, "GET", "/posts/42?token=secret", None, ids("queried"))
        assert(!log.raw("queried").contains("secret"), clue(log.raw("queried")))
      }
    }
  }

  test("a request that arrived without an id is given one, and the line and response agree") {
    logging { log =>
      serving(echo) { (_, port) =>
        val response = get(port, "/posts/1")
        val id       = header(response).getOrElse(fail("the response carries no request id"))
        assertEquals(java.util.UUID.fromString(id).toString, id)
        assertEquals(log.await(id)("path"), "/posts/1")
      }
    }
  }

  test("an id that is unsafe to log is replaced, and the replacement is what goes back") {
    logging { log =>
      serving(echo) { (_, port) =>
        val response = send(port, "GET", "/posts/1", None, Seq(RequestId.Header -> "a b"))
        val id       = header(response).getOrElse(fail("the response carries no request id"))
        assertNotEquals(id, "a b")
        assertEquals(log.await(id)("status"), "200")
      }
    }
  }

  test("the handler sees the id the request is answered under") {
    serving(echo) { (_, port) =>
      assertEquals(send(port, "GET", "/whoami", None, ids("seen")).body(), "seen")
    }
  }

  test("a request no route matched logs its status and no route") {
    logging { log =>
      serving(echo) { (_, port) =>
        val response = send(port, "GET", "/nowhere", None, ids("unmatched"))
        assertEquals(response.statusCode(), 404)
        assertEquals(header(response), Some("unmatched"))
        val line = log.await("unmatched")
        assertEquals(line("status"), "404")
        assertEquals(line.get("route"), None)
      }
    }
  }

  test("a route whose handler refuses still logs the route that matched") {
    logging { log =>
      serving(echo) { (_, port) =>
        val response = send(port, "GET", "/missing/7", None, ids("refused"))
        assertEquals(response.statusCode(), 404)
        assertEquals(header(response), Some("refused"))
        val line = log.await("refused")
        assertEquals(line("status"), "404")
        assertEquals(line("route"), "/missing/:id")
      }
    }
  }

  test("a form that overrides its method logs the method the route matched with") {
    val edits = RouteTable(
      Seq(Route.Http(Method.PUT, PathPattern.parse("/posts/:id"), _ => text("updated")))
    )
    logging { log =>
      serving(edits) { (_, port) =>
        val response = submit(port, "/posts/42", handed(), "_method=PUT", ids("overridden"))
        assertEquals(response.statusCode(), 200)
        val line = log.await("overridden")
        assertEquals(line("method"), "PUT")
        assertEquals(line("route"), "/posts/:id")
      }
    }
  }

  test("a handler's own request id is overruled: the response carries one id, the request's") {
    logging { log =>
      serving(echo) { (_, port) =>
        val response = send(port, "GET", "/own-id", None, ids("arrived"))
        assertEquals(response.headers().allValues(RequestId.Header).asScala.toList, List("arrived"))
        assertEquals(log.await("arrived")("status"), "200")
      }
    }
  }

  test("a handler's own request id is overruled whatever the case of its name") {
    val lower = RouteTable(
      Seq(
        Route.Http(
          Method.GET,
          PathPattern.parse("/own-id"),
          _ => text("mine").withHeader("x-request-id", "set-by-the-handler")
        )
      )
    )
    serving(lower) { (_, port) =>
      val response = send(port, "GET", "/own-id", None, ids("arrived-lower"))
      assertEquals(
        response.headers().allValues(RequestId.Header).asScala.toList,
        List("arrived-lower")
      )
    }
  }

  test("bytes counts what reached the connection, so a HEAD response logs none") {
    logging { log =>
      serving(echo) { (_, port) =>
        val response = send(port, "HEAD", "/posts/1", None, ids("headed"))
        assertEquals(response.statusCode(), 200)
        assertEquals(response.body(), "")
        assertEquals(log.await("headed")("bytes"), "0")
      }
    }
  }

  test("a status that never carries a body logs no bytes, whatever the handler wrote") {
    def bodied(status: Int): Response =
      Response(status, Nil, Body.Bytes("dropped".getBytes("US-ASCII")))
    val bodiless = RouteTable(
      Seq(
        Route.Http(Method.GET, PathPattern.parse("/no-content"), _ => bodied(204)),
        Route.Http(Method.GET, PathPattern.parse("/not-modified"), _ => bodied(304))
      )
    )
    logging { log =>
      serving(bodiless) { (_, port) =>
        assertEquals(send(port, "GET", "/no-content", None, ids("no-content")).statusCode(), 204)
        assertEquals(
          send(port, "GET", "/not-modified", None, ids("not-modified")).statusCode(),
          304
        )
        assertEquals(log.await("no-content")("bytes"), "0")
        assertEquals(log.await("not-modified")("bytes"), "0")
      }
    }
  }

  /** A handler that names a length its body does not have: Jetty fails the write and answers with
    * an error page of its own instead of eezo's response.
    */
  private def mislabelled: Response =
    Response(200, Seq("Content-Length" -> "1"), Body.Bytes("abc".getBytes("US-ASCII")))

  private val lying: RouteTable =
    RouteTable(Seq(Route.Http(Method.GET, PathPattern.parse("/lying"), _ => mislabelled)))

  test("a response Jetty refuses to send is replaced by Jetty's 500, which keeps the id") {
    logging { log =>
      serving(lying) { (_, port) =>
        val response = send(port, "GET", "/lying", None, ids("replaced"))
        assertEquals(response.statusCode(), 500)
        assertEquals(header(response), Some("replaced"))
        val line = log.await("replaced")
        assertEquals(line("status"), "500")
        // The size is that of Jetty's page, which is what went out, not of eezo's response.
        val sent = response.headers().firstValueAsLong("Content-Length").orElseThrow()
        assert(sent > 0, clue(sent))
        assertEquals(line.get("bytes"), Some(sent.toString))
        assertEquals(line.get("failure"), None)
      }
    }
  }

  test("Jetty's 500 for a client that accepts no page it writes is empty, and logged as sent") {
    // Jetty writes its page only in a type the request accepts. For `image/png` it writes none and
    // sends the 500 with an empty body on its own.
    logging { log =>
      serving(lying) { (_, port) =>
        val response =
          send(port, "GET", "/lying", None, ids("empty-page") :+ ("Accept" -> "image/png"))
        assertEquals(response.statusCode(), 500)
        assertEquals(response.body(), "")
        val line = log.await("empty-page")
        assertEquals(line("status"), "500")
        assertEquals(line.get("bytes"), Some("0"))
        assertEquals(line.get("failure"), None)
      }
    }
  }

  /** A handler whose header Jetty can't fit in its header buffer: the write fails after Jetty has
    * counted the body.
    */
  private val bloated: RouteTable =
    RouteTable(
      Seq(
        Route.Http(
          Method.GET,
          PathPattern.parse("/bloated"),
          _ => Response(200, Seq("X-Bloat" -> "x" * 20000), Body.Bytes("abc".getBytes("US-ASCII")))
        )
      )
    )

  test("a header too large to send is replaced by Jetty's page, and its size is the page's") {
    logging { log =>
      serving(bloated) { (_, port) =>
        val response = send(port, "GET", "/bloated", None, ids("bloated-page"))
        assertEquals(response.statusCode(), 500)
        val line = log.await("bloated-page")
        val sent = response.headers().firstValueAsLong("Content-Length").orElseThrow()
        assertEquals(line.get("bytes"), Some(sent.toString))
        assertEquals(line.get("failure"), None)
      }
    }
  }

  test("a header too large to send, for a client that accepts no page, logs the empty 500") {
    logging { log =>
      serving(bloated) { (_, port) =>
        val response =
          send(port, "GET", "/bloated", None, ids("bloated-empty") :+ ("Accept" -> "image/png"))
        assertEquals(response.statusCode(), 500)
        assertEquals(response.body(), "")
        val line = log.await("bloated-empty")
        assertEquals(line("status"), "500")
        assertEquals(line.get("bytes"), Some("0"))
        assertEquals(line.get("failure"), None)
      }
    }
  }

  /** The line for a `/lying` request whose client resets the connection before the handler returns,
    * so Jetty's replacement 500 goes to a dead connection. `accept` picks the replacement: a page
    * Jetty writes, or the empty 500 it sends on its own.
    *
    * The handler is released only after the reset, and in a `finally`, so a failing test never
    * leaves the server's thread stuck through the drain.
    */
  private def replacedOnADeadConnection(id: String, accept: String): Map[String, String] = {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val slow    = RouteTable(
      Seq(
        Route.Http(
          Method.GET,
          PathPattern.parse("/lying"),
          _ => {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            mislabelled
          }
        )
      )
    )
    var line = Map.empty[String, String]
    logging { log =>
      serving(slow) { (_, port) =>
        try
          resetting(port) { socket =>
            socket.getOutputStream.write(
              (s"GET /lying HTTP/1.1\r\nHost: $Loopback:$port\r\nAccept: $accept\r\n" +
                s"${RequestId.Header}: $id\r\n\r\n").getBytes("US-ASCII")
            )
            socket.getOutputStream.flush()
            assert(entered.await(10, TimeUnit.SECONDS), "the request never reached its handler")
          }
        finally release.countDown()
        line = log.await(id)
      }
    }
    line
  }

  test("Jetty's empty 500 that never reaches the client logs the failure") {
    val line = replacedOnADeadConnection("empty-page-lost", accept = "image/png")
    assertEquals(line("status"), "500")
    assertEquals(line.get("bytes"), None)
    assert(line.contains("failure"), clue(line))
  }

  test("Jetty's page that never reaches the client logs the page's failure, not its size") {
    // eezo's write fails first, on its length; then Jetty's page meets the reset. The line names the
    // reset, since the page is what the client was meant to get.
    val line = replacedOnADeadConnection("page-lost", accept = "text/html")
    assertEquals(line("status"), "500")
    assertEquals(line.get("bytes"), None)
    assertEquals(line.get("failure"), Some("EofException"))
  }

  private val uploads: RouteTable = RouteTable(
    Seq(Route.Http(Method.POST, PathPattern.parse("/upload"), _ => text("stored")))
  )

  test("a body over the cap is answered 413 and logged as sent, with its size") {
    // Jetty drains what the handler left unread once the response is out. A body far over the cap
    // is more than it will drain, so it fails the stream after the 413 has gone out whole.
    logging { log =>
      serving(uploads) { (_, port) =>
        val response =
          send(port, "POST", "/upload", None, ids("too-large"), form = Some("a" * 2_000_000))
        assertEquals(response.statusCode(), 413)
        val line = log.await("too-large")
        assertEquals(line("status"), "413")
        assertEquals(line.get("bytes"), Some(response.body().getBytes("UTF-8").length.toString))
        assertEquals(line.get("failure"), None)
      }
    }
  }

  test("a request refused before it is read logs the method it arrived with, and no route") {
    logging { log =>
      serving(uploads) { (_, port) =>
        assertEquals(send(port, "BREW", "/upload", None, ids("unknown-method")).statusCode(), 501)
        val tooLarge = Some("a" * 1_100_000)
        assertEquals(
          send(port, "POST", "/upload", None, ids("unread"), form = tooLarge).statusCode(),
          413
        )
        val brewed = log.await("unknown-method")
        assertEquals(brewed("method"), "BREW")
        assertEquals(brewed("status"), "501")
        assertEquals(brewed.get("route"), None)
        val unread = log.await("unread")
        assertEquals(unread("method"), "POST")
        assertEquals(unread("status"), "413")
        assertEquals(unread.get("route"), None)
      }
    }
  }

  test("the id a 500 hands back finds both its access line and its stack trace") {
    val faults  = new java.util.concurrent.ConcurrentLinkedQueue[LogRecord]()
    val handler = new LogHandler {
      override def publish(record: LogRecord): Unit =
        if (record.getLevel == Level.SEVERE) faults.add(record): Unit
      override def flush(): Unit = ()
      override def close(): Unit = ()
    }
    AccessLogSuite.server.addHandler(handler)
    try
      logging { log =>
        serving(echo) { (_, port) =>
          val response = get(port, "/broken")
          assertEquals(response.statusCode(), 500)
          val id = header(response).getOrElse(fail("the 500 carries no request id"))

          val line = log.await(id)
          assertEquals(line("status"), "500")
          assertEquals(line("route"), "/broken")

          // The fault is logged before the response is written, so it is already here.
          val fault = faults.asScala
            .find(_.getMessage == s"500 on /broken request_id=$id")
            .getOrElse(fail(s"no fault line names request_id=$id"))
          assertEquals(fault.getThrown.getMessage, "broken on purpose")
        }
      }
    finally AccessLogSuite.server.removeHandler(handler)
  }

  test("the health check carries an id and is logged like any other request") {
    logging { log =>
      serving(RouteTable.empty) { (_, port) =>
        val response = send(port, "GET", HttpServer.HealthPath, None, ids("probe"))
        assertEquals(response.statusCode(), 200)
        assertEquals(header(response), Some("probe"))
        val line = log.await("probe")
        assertEquals(line("path"), HttpServer.HealthPath)
        assertEquals(line("status"), "200")
        assertEquals(line("bytes"), "2")
      }
    }
  }

  test("the dev server carries an id and is logged like the production one") {
    logging { log =>
      serving(echo, dev = true) { (_, port) =>
        val response = send(port, "GET", "/posts/1", None, ids("developing"))
        assertEquals(response.statusCode(), 200)
        assertEquals(header(response), Some("developing"))
        val line = log.await("developing")
        assertEquals(line("route"), "/posts/:id")
        assertEquals(line("status"), "200")
      }
    }
  }

  test("the logger's level turns the log off and back on, and the id goes back either way") {
    val before = AccessLogSuite.logger.getLevel
    // Off before the server boots, so a level read once at boot would never turn back on.
    AccessLogSuite.logger.setLevel(Level.OFF)
    try
      logging { log =>
        serving(echo) { (_, port) =>
          val answered = followedUp(port, "/posts/1", "silenced")
          assert(answered.startsWith("HTTP/1.1 200 "), clue(answered))
          assert(carriesId(answered, "silenced"), clue(answered))
          log.absent("silenced")

          AccessLogSuite.logger.setLevel(before)
          send(port, "GET", "/posts/1", None, ids("restored"))
          assertEquals(log.await("restored")("status"), "200")
        }
      }
    finally AccessLogSuite.logger.setLevel(before)
  }

  test("a request that arrived with the log off logs no line, though the log turns on meanwhile") {
    val before  = AccessLogSuite.logger.getLevel
    val turnsOn = RouteTable(
      Seq(
        Route.Http(
          Method.GET,
          PathPattern.parse("/late"),
          _ => {
            AccessLogSuite.logger.setLevel(before)
            text("late")
          }
        )
      )
    )
    AccessLogSuite.logger.setLevel(Level.OFF)
    try
      logging { log =>
        serving(turnsOn) { (_, port) =>
          val answered = followedUp(port, "/late", "arrived-silenced")
          assert(answered.startsWith("HTTP/1.1 200 "), clue(answered))
          assertEquals(AccessLogSuite.logger.getLevel, before)
          log.absent("arrived-silenced")
        }
      }
    finally AccessLogSuite.logger.setLevel(before)
  }

  test("the duration runs from the request's arrival, so headers that come in slowly count") {
    logging { log =>
      serving(echo) { (_, port) =>
        connected(port) { socket =>
          val out = socket.getOutputStream
          out.write(s"GET /posts/1 HTTP/1.1\r\nHost: $Loopback:$port\r\n".getBytes("US-ASCII"))
          out.flush()
          // The request has arrived but is not complete, so no handler has it yet.
          Thread.sleep(300)
          out.write(
            s"${RequestId.Header}: unhurried\r\nConnection: close\r\n\r\n".getBytes("US-ASCII")
          )
          out.flush()
          socket.getInputStream.readAllBytes(): Unit
        }
        val duration = log.await("unhurried")("duration_ms")
        assert(duration.toDouble >= 250, clue(duration))
      }
    }
  }

  // The WebSocket upgrade, which Jetty answers itself once eezo accepts it.

  private val sockets: RouteTable =
    RouteTable(Seq(Route.Ws(PathPattern.parse("/rooms/:room"), _ => new WsListener {})))

  /** A client socket that only shakes hands. A refused handshake and the close after an accepted
    * one both arrive as errors, which the tests expect; without this override Jetty logs a warning
    * for each.
    */
  private class Handshaking extends Session.Listener.AbstractAutoDemanding {
    override def onWebSocketError(cause: Throwable): Unit = ()
  }

  /** Opens a socket at `path` with request id `id`, runs `whileOpen`, closes it, and returns the
    * handshake's status and the id it came back with.
    */
  private def handshake(port: Int, path: String, id: String)(
      whileOpen: => Unit = ()
  ): (Int, Option[String]) = {
    val client   = new WebSocketClient()
    val answered = new AtomicReference[(Int, Option[String])](null)
    val reading  = new JettyUpgradeListener {
      override def onHandshakeResponse(
          request: HandshakeRequest,
          response: HandshakeResponse
      ): Unit =
        answered.set((response.getStatus, Option(response.getHeaders.get(RequestId.Header))))
    }
    val upgrade = new ClientUpgradeRequest(URI.create(s"ws://$Loopback:$port$path"))
    upgrade.setHeader(RequestId.Header, id)
    client.start()
    try {
      // A refused handshake fails the connect; its status was read off the response all the same.
      try {
        val session = client.connect(new Handshaking, upgrade, reading).get()
        try whileOpen
        finally session.close()
      } catch { case _: java.util.concurrent.ExecutionException => () }
    } finally client.stop()
    answered.get
  }

  test("an accepted upgrade logs a 101 with the route that took it, while the socket is open") {
    logging { log =>
      serving(sockets) { (_, port) =>
        // The line is awaited before the socket closes: it is the handshake's line, and a socket
        // can stay open for hours.
        var line = Map.empty[String, String]
        assertEquals(
          handshake(port, "/rooms/lobby", "upgraded") { line = log.await("upgraded") },
          (101, Some("upgraded"))
        )
        assertEquals(line("method"), "GET")
        assertEquals(line("path"), "/rooms/lobby")
        assertEquals(line("route"), "/rooms/:room")
        assertEquals(line("status"), "101")
        assertEquals(line("bytes"), "0")
        assertEquals(line.get("failure"), None)
      }
    }
  }

  test("an upgrade that arrived with the log off logs no line, though the log turns on meanwhile") {
    val before  = AccessLogSuite.logger.getLevel
    val turnsOn = RouteTable(
      Seq(
        Route.Ws(
          PathPattern.parse("/rooms/:room"),
          _ => {
            AccessLogSuite.logger.setLevel(before)
            new WsListener {}
          }
        )
      )
    )
    AccessLogSuite.logger.setLevel(Level.OFF)
    try
      logging { log =>
        serving(turnsOn) { (_, port) =>
          assertEquals(
            handshake(port, "/rooms/lobby", "upgraded-silenced")(),
            (101, Some("upgraded-silenced"))
          )
          assertEquals(AccessLogSuite.logger.getLevel, before)
          assertEquals(
            handshake(port, "/rooms/lobby", "upgraded-after") {
              val _ = log.await("upgraded-after")
            },
            (101, Some("upgraded-after"))
          )
          log.absent("upgraded-silenced")
        }
      }
    finally AccessLogSuite.logger.setLevel(before)
  }

  test("the endpoint an upgrade builds sees the id the handshake is answered under") {
    val seen      = new AtomicReference[Option[String]](Some("never built"))
    val recording = RouteTable(
      Seq(
        Route.Ws(
          PathPattern.parse("/rooms/:room"),
          _ => {
            seen.set(RequestId.current)
            new WsListener {}
          }
        )
      )
    )
    serving(recording) { (_, port) =>
      assertEquals(handshake(port, "/rooms/lobby", "shaking")(), (101, Some("shaking")))
      assertEquals(seen.get, Some("shaking"))
    }
  }

  test("an upgrade the client abandons before its 101 is written logs the failure") {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val slow    = RouteTable(
      Seq(
        Route.Ws(
          PathPattern.parse("/slow"),
          _ => {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            new WsListener {}
          }
        )
      )
    )
    logging { log =>
      serving(slow) { (_, port) =>
        // The endpoint is released only after the connection is reset, so the server writes its
        // 101 to a dead connection. It is released in a `finally`, so a failing test never leaves
        // the server's thread stuck through the drain.
        try
          resetting(port) { socket =>
            socket.getOutputStream.write(
              (s"GET /slow HTTP/1.1\r\nHost: $Loopback:$port\r\nUpgrade: websocket\r\n" +
                "Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
                s"Sec-WebSocket-Version: 13\r\n${RequestId.Header}: abandoned\r\n\r\n")
                .getBytes("US-ASCII")
            )
            socket.getOutputStream.flush()
            assert(entered.await(10, TimeUnit.SECONDS), "the upgrade never reached its endpoint")
          }
        finally release.countDown()

        val line = log.await("abandoned")
        assertEquals(line("route"), "/slow")
        assert(line.contains("failure"), clue(line))
      }
    }
  }

  test("a refused upgrade logs its refusal") {
    logging { log =>
      serving(sockets) { (_, port) =>
        assertEquals(handshake(port, "/nowhere", "turned-away")(), (404, Some("turned-away")))
        val line = log.await("turned-away")
        assertEquals(line("status"), "404")
        assertEquals(line.get("route"), None)
      }
    }
  }

  // What the line says when the facts are Jetty's to settle.

  test("a response the client abandons mid body names the failure and no byte count") {
    val large = RouteTable(
      Seq(
        Route.Http(
          Method.GET,
          PathPattern.parse("/large"),
          _ => Response(200, Seq.empty, Body.Bytes(new Array[Byte](32 * 1024 * 1024)))
        )
      )
    )
    logging { log =>
      serving(large) { (_, port) =>
        resetting(port) { socket =>
          socket.getOutputStream.write(
            s"GET /large HTTP/1.1\r\nHost: $Loopback:$port\r\n${RequestId.Header}: cut-short\r\n\r\n"
              .getBytes("US-ASCII")
          )
          socket.getOutputStream.flush()
          // The status line has arrived, so the write is under way; the rest of the 32 MiB has not.
          assert(socket.getInputStream.read() >= 0, "the response never began")
        }

        val line = log.await("cut-short")
        assertEquals(line("status"), "200")
        assert(line.contains("failure"), clue(line))
        // Jetty counts the whole body it was handed, not what reached the client, so a count here
        // would claim 32 MiB went out.
        assertEquals(line.get("bytes"), None)
      }
    }
  }

  test("the path is Jetty's canonical one: an escaped unreserved character is decoded") {
    logging { log =>
      serving(echo) { (_, port) =>
        assertEquals(send(port, "GET", "/posts/%34%32", None, ids("canonical")).statusCode(), 200)
        val line = log.await("canonical")
        assertEquals(line("path"), "/posts/42")
        assertEquals(line("route"), "/posts/:id")
      }
    }
  }

  test("the path keeps the escapes that stand for characters a path cannot hold bare") {
    logging { log =>
      serving(echo) { (_, port) =>
        assertEquals(send(port, "GET", "/two%20words", None, ids("escaped")).statusCode(), 404)
        assertEquals(log.await("escaped")("path"), "/two%20words")
      }
    }
  }

  // Helpers.

  /** A raw connection to the suite's server for `talk`, closed afterwards.
    *
    * Reads time out after ten seconds, so a server that never answers fails the test instead of
    * hanging the run, and the close is in a `finally`. With `reset`, the close resets the
    * connection, so the server's next write to it fails at once.
    */
  private def connected(port: Int, reset: Boolean = false)(talk: Socket => Unit): Unit = {
    val socket = new Socket()
    socket.connect(new InetSocketAddress(Loopback, port), connectTimeout.toMillis.toInt)
    socket.setSoTimeout(10_000)
    try talk(socket)
    finally {
      if (reset) socket.setSoLinger(true, 0)
      socket.close()
    }
  }

  /** A raw connection for `talk`, then reset, for a write the client abandons. */
  private def resetting(port: Int)(talk: Socket => Unit): Unit = connected(port, reset = true)(talk)

  /** Sends `GET path` with request id `id`, then a second request on the same connection, and
    * returns both responses as the server wrote them.
    *
    * Jetty answers a connection's requests in turn and runs a request's completion listeners, where
    * its line is written, before starting the next. So once the second response is read, the first
    * request's line is written if it ever will be, and a test can check for none without a timer.
    */
  private def followedUp(port: Int, path: String, id: String): String = {
    var answered = ""
    connected(port) { socket =>
      socket.getOutputStream.write(
        (s"GET $path HTTP/1.1\r\nHost: $Loopback:$port\r\n${RequestId.Header}: $id\r\n\r\n" +
          s"GET $path HTTP/1.1\r\nHost: $Loopback:$port\r\nConnection: close\r\n\r\n")
          .getBytes("US-ASCII")
      )
      socket.getOutputStream.flush()
      answered = new String(socket.getInputStream.readAllBytes(), "US-ASCII")
    }
    answered
  }

  /** Whether a raw response carries the request id `id`. */
  private def carriesId(raw: String, id: String): Boolean =
    raw.split("\r\n").exists(_.equalsIgnoreCase(s"${RequestId.Header}: $id"))

  private def ids(id: String): Seq[(String, String)] = Seq(RequestId.Header -> id)

  private def header(response: java.net.http.HttpResponse[String]): Option[String] =
    response.headers().firstValue(RequestId.Header).map(Option(_)).orElse(None)

  /** The fields of a line, values unquoted. */
  private def fieldsOf(line: String): Map[String, String] =
    """(\w+)=("(?:[^"\\]|\\.)*"|\S+)""".r
      .findAllMatchIn(line)
      .map(m => m.group(1) -> m.group(2).stripPrefix("\"").stripSuffix("\""))
      .toMap

  /** Every line the access log writes while `body` runs, kept for `body` to wait on. */
  private final class Lines {
    private var seen = Vector.empty[String]

    def add(line: String): Unit = synchronized { seen :+= line; notifyAll() }

    /** The raw line carrying `id`, waited for, since it can be written after the client has read
      * the response.
      */
    def raw(id: String): String = synchronized {
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
      def found    = seen.find(line => fieldsOf(line).get("request_id").contains(id))
      while (found.isEmpty && System.nanoTime() < deadline)
        wait(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())))
      found.getOrElse(fail(s"no access log line carries the request id $id"))
    }

    def await(id: String): Map[String, String] = fieldsOf(raw(id))

    /** That no line carries `id`. Only sound once the request has been [[followedUp]]. */
    def absent(id: String): Unit = synchronized {
      val stray = seen.filter(line => fieldsOf(line).get("request_id").contains(id))
      assertEquals(stray, Vector.empty)
    }
  }

  private def logging(body: Lines => Unit): Unit = {
    val lines   = new Lines
    val handler = new LogHandler {
      override def publish(record: LogRecord): Unit =
        if (record.getLevel == Level.INFO) lines.add(record.getMessage)
      override def flush(): Unit = ()
      override def close(): Unit = ()
    }
    AccessLogSuite.logger.addHandler(handler)
    try body(lines)
    finally AccessLogSuite.logger.removeHandler(handler)
  }
}

object AccessLogSuite {

  /** Held in a field because `LogManager` keeps loggers only weakly: a handler added to a logger
    * nobody holds disappears at the next garbage collection.
    */
  private val logger: Logger = Logger.getLogger("io.eezo.http.access")

  /** The logger a server fault goes to, held for the same reason. */
  private val server: Logger = Logger.getLogger("io.eezo.http")
}
