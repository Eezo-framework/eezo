package io.eezo.config

import io.eezo.config.support.ConfigFileLoader

class BootCheckSuite extends munit.FunSuite {

  private def named(cls: Class[?]): Option[BootCheck] = BootCheck.named(cls.getName)

  test("a class that nobody wrote is no check, and with no eezo-auth the login has none") {
    assertEquals(BootCheck.named("io.eezo.config.NobodyWroteThis$"), None)
    assert(BootCheck.ofLogin eq BootCheck.none)
    assert(BootCheck.none(Map("EEZO_LOGIN_ATTEMPTS" -> "0")).isRight)
  }

  test("the object of a class is found by the name of the class") {
    assertEquals(named(classOf[Refusing.type]), Some(Refusing))
  }

  test("an object of the wrong type, or a class with no object, is an error and not an absence") {
    val _ = intercept[ClassCastException](named(classOf[SomethingElse.type]))
    val _ = intercept[NoSuchFieldException](named(classOf[NoObject]))
  }

  test("the check is found through the context class loader") {
    val refusing = new ClassLoader(getClass.getClassLoader) {
      override protected def loadClass(name: String, resolve: Boolean): Class[?] =
        if (name == "io.eezo.auth.LoginBootCheck$") classOf[Refusing.type]
        else super.loadClass(name, resolve)
    }
    ConfigFileLoader.within(refusing)(assertEquals(BootCheck.ofLogin, Refusing))
  }
}

private object Refusing extends BootCheck {
  def apply(env: Map[String, String]): Either[List[String], () => Unit] = Left(List("refused"))
}

private object SomethingElse

private final class NoObject
