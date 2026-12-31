package io.eezo.auth

import java.time.Duration
import java.util.Locale

import io.eezo.auth.LoginThrottle.Limits

private[auth] final case class LoginVariables(counting: Boolean, limits: Limits)

private[auth] object LoginVariables {

  private val Throttling      = "EEZO_LOGIN_THROTTLING"
  private val Attempts        = "EEZO_LOGIN_ATTEMPTS"
  private val NetworkAttempts = "EEZO_LOGIN_NETWORK_ATTEMPTS"
  private val Window          = "EEZO_LOGIN_WINDOW"
  private val Concurrency     = "EEZO_LOGIN_CONCURRENCY"
  private val Waiting         = "EEZO_LOGIN_WAITING"
  private val Entries         = "EEZO_LOGIN_ENTRIES"

  private val processors = Runtime.getRuntime.availableProcessors()

  lazy val process: LoginVariables = inUse(sys.env)

  def inUse(env: Map[String, String]): LoginVariables =
    read(env).fold(
      lines => throw new IllegalStateException(lines.mkString("\n")),
      identity
    )

  def read(
      env: Map[String, String],
      cores: Int = processors
  ): Either[List[String], LoginVariables] = {
    val throttling  = switch(env)
    val concurrency = number(env, Concurrency, PasswordVerifier.threadsFor(cores))
    val defaults    = Limits.defaults(concurrency.getOrElse(1))
    val attempts    = number(env, Attempts, defaults.pair)
    val network     = number(env, NetworkAttempts, defaults.network)
    val window      = number(env, Window, defaults.window.toSeconds.toInt)
    val waiting     = number(env, Waiting, defaults.waiting)
    val entries     = number(env, Entries, defaults.entries, minimum = 2)
    val compared    = compare(network, concurrency)
    val checks      =
      List(throttling, attempts, network, window, concurrency, waiting, entries, compared)
    val accepted = for {
      counting   <- throttling
      pair       <- attempts
      network    <- network
      seconds    <- window
      inProgress <- concurrency
      waiting    <- waiting
      entries    <- entries
      _          <- compared
    } yield LoginVariables(
      counting,
      Limits(pair, network, Duration.ofSeconds(seconds), inProgress, waiting, entries)
    )
    accepted.left.map(_ => checks.flatMap(_.left.toOption))
  }

  private def switch(env: Map[String, String]): Either[String, Boolean] =
    env.getOrElse(Throttling, "on") match {
      case "on"  => Right(true)
      case "off" => Right(false)
      case other => Left(refusal(Throttling, other, "on or off"))
    }

  private def number(
      env: Map[String, String],
      name: String,
      default: Int,
      minimum: Int = 1
  ): Either[String, Int] =
    env.get(name).fold(Right(default))(whole(name, _, minimum))

  private def whole(name: String, text: String, minimum: Int): Either[String, Int] = {
    def tooSmall = refusal(name, text, s"a whole number of $minimum or more")
    if (text.matches("0*[1-9][0-9]*"))
      text.toIntOption
        .toRight(refusal(name, text, s"${Int.MaxValue} or less"))
        .filterOrElse(_ >= minimum, tooSmall)
    else Left(tooSmall)
  }

  private def compare(
      network: Either[String, Int],
      concurrency: Either[String, Int]
  ): Either[String, Unit] =
    (network, concurrency) match {
      case (Right(limit), Right(inProgress)) if limit <= inProgress =>
        Left(s"$NetworkAttempts ($limit) must be greater than $Concurrency ($inProgress)")
      case _ => Right(())
    }

  private def refusal(name: String, text: String, expected: String): String =
    s"""$name is "${escaped(text)}": it must be $expected"""

  private def escaped(text: String): String =
    text.flatMap(c => if (c.isControl) "\\u%04x".formatLocal(Locale.ROOT, c.toInt) else c.toString)
}
