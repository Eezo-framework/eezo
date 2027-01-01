package io.eezo.auth

import io.eezo.auth.LoginThrottle.Limits
import io.eezo.config.BootCheck

private[auth] object LoginBootCheck extends BootCheck {

  def apply(env: Map[String, String]): Either[List[String], () => Unit] =
    LoginVariables.read(env).map(variables => () => announce(variables))

  private def announce(variables: LoginVariables): Unit =
    if (variables.counting) println(numbers(variables.limits))
    else LoginThrottle.warn(countersOff(variables.limits))

  private def numbers(limits: Limits): String =
    s"[eezo] login throttling: ${limits.pair} per pair, ${limits.network} per network, " +
      s"window ${limits.window.toSeconds}s, ${limits.inProgress} in progress, " +
      s"${limits.waiting} waiting, ${limits.entries} entries"

  private def countersOff(limits: Limits): String =
    "EEZO_LOGIN_THROTTLING is off, so the two counters of the login throttling and their 429 are " +
      s"off, while its queue (logins in progress: ${limits.inProgress}, waiting places: " +
      s"${limits.waiting}) and the 503 stay"
}
