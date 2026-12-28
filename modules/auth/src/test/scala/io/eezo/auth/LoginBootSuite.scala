package io.eezo.auth

import java.util.logging.Level

import io.eezo.core.html.Tags.p
import io.eezo.core.support.Captured.captured
import io.eezo.http.*

class LoginBootSuite extends LoginThrottleFixtures {

  private final class Application(env: Map[String, String]) extends HttpApp {
    var started = List.empty[String]

    override private[eezo] def environment: Map[String, String] = env

    override def routes: RouteTable =
      RouteTable(Seq(Route.Http(Method.GET, PathPattern.parse("/"), _ => Response.Ok(p("ok")))))

    override def boot(): Unit = started = started :+ "run"

    override protected def devServer(): Unit = started = started :+ "dev"
  }

  private final case class Booted(
      code: Int,
      out: List[String],
      err: List[String],
      warnings: List[(Level, String)],
      started: List[String]
  )

  private def booted(args: String*)(env: (String, String)*): Booted = {
    val app      = new Application(env.toMap)
    var result   = (0, "", "")
    val warnings = logged { result = captured(app.run(args.toList)) }
    val lines    = (text: String) => text.linesIterator.toList
    Booted(result._1, lines(result._2), lines(result._3), warnings, app.started)
  }

  private val starts = List(Nil -> "run", List("dev") -> "dev")

  test("a wrong value stops run and dev before they start: exit 1 and one line on stderr") {
    starts.foreach { case (args, _) =>
      assertEquals(
        booted(args*)("EEZO_LOGIN_NETWORK_ATTEMPTS" -> "2OO"),
        Booted(
          code = 1,
          out = Nil,
          err = List(
            """[eezo] EEZO_LOGIN_NETWORK_ATTEMPTS is "2OO": """ +
              "it must be a whole number of 1 or more"
          ),
          warnings = Nil,
          started = Nil
        )
      )
    }
  }

  test("every wrong value has its line in the one refusal, and off writes no warning beside it") {
    val refused = booted()(
      "EEZO_LOGIN_THROTTLING"       -> "off",
      "EEZO_LOGIN_WINDOW"           -> "0",
      "EEZO_LOGIN_NETWORK_ATTEMPTS" -> "4",
      "EEZO_LOGIN_CONCURRENCY"      -> "8"
    )
    assertEquals(
      refused,
      Booted(
        code = 1,
        out = Nil,
        err = List(
          """[eezo] EEZO_LOGIN_WINDOW is "0": it must be a whole number of 1 or more""",
          "[eezo] EEZO_LOGIN_NETWORK_ATTEMPTS (4) must be greater than EEZO_LOGIN_CONCURRENCY (8)"
        ),
        warnings = Nil,
        started = Nil
      )
    )
  }

  test("a good boot writes one line with the six defaults, and starts") {
    val inProgress = PasswordVerifier.threadsFor(Runtime.getRuntime.availableProcessors())
    starts.foreach { case (args, hook) =>
      assertEquals(
        booted(args*)(),
        Booted(
          code = 0,
          out = List(
            "[eezo] login throttling: 5 per pair, 25 per network, window 60s, " +
              s"$inProgress in progress, ${16 * inProgress} waiting, 100000 entries"
          ),
          err = Nil,
          warnings = Nil,
          started = List(hook)
        )
      )
    }
  }

  test("the line of a good boot has the six numbers the variables give") {
    assertEquals(
      booted()(
        "EEZO_LOGIN_THROTTLING"       -> "on",
        "EEZO_LOGIN_ATTEMPTS"         -> "2",
        "EEZO_LOGIN_NETWORK_ATTEMPTS" -> "30",
        "EEZO_LOGIN_WINDOW"           -> "90",
        "EEZO_LOGIN_CONCURRENCY"      -> "3",
        "EEZO_LOGIN_WAITING"          -> "7",
        "EEZO_LOGIN_ENTRIES"          -> "500"
      ),
      Booted(
        code = 0,
        out = List(
          "[eezo] login throttling: 2 per pair, 30 per network, window 90s, 3 in progress, " +
            "7 waiting, 500 entries"
        ),
        err = Nil,
        warnings = Nil,
        started = List("run")
      )
    )
  }

  test("each boot with the counters off writes one warning in place of the line, and starts") {
    starts.foreach { case (args, hook) =>
      assertEquals(
        booted(args*)("EEZO_LOGIN_THROTTLING" -> "off", "EEZO_LOGIN_CONCURRENCY" -> "3"),
        Booted(
          code = 0,
          out = Nil,
          err = Nil,
          warnings = List(
            Level.WARNING ->
              ("EEZO_LOGIN_THROTTLING is off, so the two counters of the login throttling and " +
                "their 429 are off, while its queue (logins in progress: 3, waiting places: 48) " +
                "and the 503 stay")
          ),
          started = List(hook)
        )
      )
    }
  }

  test("the commands that start nothing work with a wrong value, and say nothing about it") {
    List("routes", "config", "help").foreach { command =>
      val answered = booted(command)("EEZO_LOGIN_ATTEMPTS" -> "0")
      assertEquals(answered.code, 0, clue(command))
      assertEquals(answered.err, Nil)
      assert(!clue(answered.out).exists(_.contains("login throttling")))
      assertEquals(answered.started, Nil)
    }
  }
}
