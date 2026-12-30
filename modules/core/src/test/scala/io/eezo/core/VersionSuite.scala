package io.eezo.core

import munit.FunSuite

class VersionSuite extends FunSuite {

  test("initial starts at 1 and next increments") {
    assertEquals(Version.initial.value, 1L)
    assertEquals(Version.initial.next.value, 2L)
    assertEquals(Version(41L).next.show, "42")
  }

  test("Parser[Version] accepts positive longs and rejects non-positive or non-numeric") {
    val p = summon[Parser[Version]]
    assertEquals(p.read("1"), Right(Version.initial))
    assertEquals(p.read(" 42 "), Right(Version(42L)))
    assert(p.read("0").isLeft)
    assert(p.read("-3").isLeft)
    assert(p.read("abc").isLeft)
    assertEquals(p.absent, None)
  }
}
