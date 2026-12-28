package elsewhere

class LoginThrottleVisibilitySuite extends munit.FunSuite {

  private def refused(errors: String): Unit =
    assert(clue(errors).contains("can only be accessed from package io.eezo.auth"), errors)

  test("an application cannot name the class, its companion or its results") {
    refused(compileErrors("val login: io.eezo.auth.LoginThrottle = null"))
    refused(compileErrors("io.eezo.auth.LoginThrottle.process"))
    refused(compileErrors("io.eezo.auth.LoginThrottle.Result.Busy"))
    refused(compileErrors("io.eezo.auth.LoginThrottle.Limits.defaults(1)"))
  }

  test("an application cannot name the variables of the login throttling") {
    refused(compileErrors("io.eezo.auth.LoginVariables.process"))
  }
}
