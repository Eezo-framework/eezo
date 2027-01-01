package io.eezo.auth

import java.time.Duration

class LoginVariablesSuite extends munit.FunSuite {

  import LoginThrottle.Limits

  private val defaults = Limits(
    pair = 5,
    network = 25,
    window = Duration.ofSeconds(60),
    inProgress = 1,
    waiting = 16,
    entries = 100_000
  )

  private val numbers = List(
    "EEZO_LOGIN_ATTEMPTS",
    "EEZO_LOGIN_NETWORK_ATTEMPTS",
    "EEZO_LOGIN_WINDOW",
    "EEZO_LOGIN_CONCURRENCY",
    "EEZO_LOGIN_WAITING",
    "EEZO_LOGIN_ENTRIES"
  )

  private def minimum(name: String): Int = if (name == "EEZO_LOGIN_ENTRIES") 2 else 1

  private def read(variables: (String, String)*): Either[List[String], LoginVariables] =
    LoginVariables.read(variables.toMap, cores = 1)

  private def limits(variables: (String, String)*): Either[List[String], Limits] =
    read(variables*).map(_.limits)

  test("with no variable the counters are on, with the six defaults of the processors") {
    assertEquals(read(), Right(LoginVariables(counting = true, defaults)))
    assertEquals(
      LoginVariables.read(Map.empty, cores = 64),
      Right(LoginVariables(counting = true, defaults.copy(inProgress = 8, waiting = 128)))
    )
  }

  test("each number changes its own limit, and the logins in progress the waiting places too") {
    val changed = Map(
      "EEZO_LOGIN_ATTEMPTS"         -> defaults.copy(pair = 7),
      "EEZO_LOGIN_NETWORK_ATTEMPTS" -> defaults.copy(network = 7),
      "EEZO_LOGIN_WINDOW"           -> defaults.copy(window = Duration.ofSeconds(7)),
      "EEZO_LOGIN_CONCURRENCY"      -> defaults.copy(inProgress = 7, waiting = 112),
      "EEZO_LOGIN_WAITING"          -> defaults.copy(waiting = 7),
      "EEZO_LOGIN_ENTRIES"          -> defaults.copy(entries = 7)
    )
    numbers.foreach(name => assertEquals(limits(name -> "7"), Right(changed(name)), clue(name)))
  }

  test("a number of waiting places wins over the default the logins in progress give") {
    assertEquals(
      limits("EEZO_LOGIN_CONCURRENCY" -> "3", "EEZO_LOGIN_WAITING" -> "2"),
      Right(defaults.copy(inProgress = 3, waiting = 2))
    )
  }

  test("a value that is not a whole number of its minimum or more is refused, for each number") {
    val wrong = List("2OO", "0", "000", "-1", "-99999999999", "1.5", "+5", " 5", "5 ", "", "٥")
    for {
      name  <- numbers
      value <- wrong
    } assertEquals(
      read(name -> value),
      Left(List(s"""$name is "$value": it must be a whole number of ${minimum(name)} or more"""))
    )
  }

  test("1 and a number with zeros in front are accepted, for each number no other rule refuses") {
    val refused = Set("EEZO_LOGIN_NETWORK_ATTEMPTS", "EEZO_LOGIN_ENTRIES")
    numbers.filterNot(refused).foreach { name =>
      assert(read(name -> "1").isRight, clue(name))
    }
    assertEquals(limits("EEZO_LOGIN_ATTEMPTS" -> "00000000000010"), Right(defaults.copy(pair = 10)))
  }

  test("the entries are 2 or more with the switch at on and at off, as one attempt counts on two") {
    List("on" -> true, "off" -> false).foreach { case (switch, counting) =>
      def entries(value: String) =
        read("EEZO_LOGIN_THROTTLING" -> switch, "EEZO_LOGIN_ENTRIES" -> value)
      List("1", "01").foreach { value =>
        assertEquals(
          entries(value),
          Left(List(s"""EEZO_LOGIN_ENTRIES is "$value": it must be a whole number of 2 or more"""))
        )
      }
      assertEquals(entries("2"), Right(LoginVariables(counting, defaults.copy(entries = 2))))
    }
  }

  test("the maximum of a number is 2147483647, and the next one is refused with the maximum") {
    val others = numbers.filterNot(_ == "EEZO_LOGIN_CONCURRENCY")
    others.foreach(name => assert(read(name -> "2147483647").isRight, clue(name)))
    numbers.foreach { name =>
      assertEquals(
        read(name -> "2147483648"),
        Left(List(s"""$name is "2147483648": it must be 2147483647 or less"""))
      )
    }
  }

  test("the switch is on or off, in lower case and with no space, and changes no number") {
    assertEquals(
      read("EEZO_LOGIN_THROTTLING" -> "off"),
      Right(LoginVariables(counting = false, defaults))
    )
    assertEquals(
      read("EEZO_LOGIN_THROTTLING" -> "on"),
      Right(LoginVariables(counting = true, defaults))
    )
    List("of", "", "OFF", "On", " off", "false", "0").foreach { value =>
      assertEquals(
        read("EEZO_LOGIN_THROTTLING" -> value),
        Left(List(s"""EEZO_LOGIN_THROTTLING is "$value": it must be on or off"""))
      )
    }
  }

  private def comparison(network: Int, inProgress: Int): String =
    s"EEZO_LOGIN_NETWORK_ATTEMPTS ($network) must be greater than " +
      s"EEZO_LOGIN_CONCURRENCY ($inProgress)"

  test("the limit of the network key is greater than the logins in progress, a default included") {
    def compared(network: Int, inProgress: Int) = limits(
      "EEZO_LOGIN_NETWORK_ATTEMPTS" -> network.toString,
      "EEZO_LOGIN_CONCURRENCY"      -> inProgress.toString
    )
    assertEquals(compared(4, 8), Left(List(comparison(4, 8))))
    assertEquals(compared(8, 8), Left(List(comparison(8, 8))))
    assertEquals(
      compared(9, 8),
      Right(defaults.copy(network = 9, inProgress = 8, waiting = 128))
    )
    assertEquals(limits("EEZO_LOGIN_NETWORK_ATTEMPTS" -> "1"), Left(List(comparison(1, 1))))
    assertEquals(limits("EEZO_LOGIN_CONCURRENCY" -> "25"), Left(List(comparison(25, 25))))
  }

  test("off does not turn the comparison off") {
    assertEquals(
      read("EEZO_LOGIN_THROTTLING" -> "off", "EEZO_LOGIN_NETWORK_ATTEMPTS" -> "1"),
      Left(List(comparison(1, 1)))
    )
  }

  test("a limit of the network key below the limit of the pair key is accepted") {
    assertEquals(
      limits("EEZO_LOGIN_ATTEMPTS" -> "10", "EEZO_LOGIN_NETWORK_ATTEMPTS" -> "2"),
      Right(defaults.copy(pair = 10, network = 2))
    )
  }

  test("every wrong variable has its line, in one order, and a wrong value is not compared") {
    val wrong = ("EEZO_LOGIN_THROTTLING" :: numbers).map(_ -> "x")
    assertEquals(
      read(wrong*),
      Left(
        """EEZO_LOGIN_THROTTLING is "x": it must be on or off""" ::
          numbers.map { name =>
            s"""$name is "x": it must be a whole number of ${minimum(name)} or more"""
          }
      )
    )
    assertEquals(
      read("EEZO_LOGIN_CONCURRENCY" -> "x", "EEZO_LOGIN_NETWORK_ATTEMPTS" -> "1"),
      Left(List("""EEZO_LOGIN_CONCURRENCY is "x": it must be a whole number of 1 or more"""))
    )
    assertEquals(
      read("EEZO_LOGIN_ENTRIES" -> "x", "EEZO_LOGIN_NETWORK_ATTEMPTS" -> "1"),
      Left(
        List(
          """EEZO_LOGIN_ENTRIES is "x": it must be a whole number of 2 or more""",
          comparison(1, 1)
        )
      )
    )
  }

  test("a control character of a wrong value is escaped, so an error stays one line") {
    assertEquals(
      read("EEZO_LOGIN_WINDOW" -> "6\r\n0\u0085"),
      Left(
        List(
          """EEZO_LOGIN_WINDOW is "6\u000d\u000a0\u0085": it must be a whole number of 1 or more"""
        )
      )
    )
  }

  test("the default of the waiting places stops at the maximum of a number") {
    assertEquals(
      limits(
        "EEZO_LOGIN_CONCURRENCY"      -> "2147483646",
        "EEZO_LOGIN_NETWORK_ATTEMPTS" -> "2147483647"
      ).map(_.waiting),
      Right(2147483647)
    )
  }

  test("a process with a wrong value throws the lines of boot at each use, never a default") {
    val wrong = Map("EEZO_LOGIN_ATTEMPTS" -> "0", "EEZO_LOGIN_WINDOW" -> "x")
    val lines = LoginVariables.read(wrong, cores = 1).left.getOrElse(Nil)
    assertEquals(lines.size, 2)
    val thrown = intercept[IllegalStateException](LoginVariables.inUse(wrong))
    assertEquals(thrown.getMessage, lines.mkString("\n"))
    assertEquals(LoginVariables.inUse(Map("EEZO_LOGIN_ATTEMPTS" -> "7")).limits.pair, 7)
  }
}
