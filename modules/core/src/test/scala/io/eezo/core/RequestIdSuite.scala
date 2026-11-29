package io.eezo.core

import java.util.concurrent.atomic.AtomicReference

/** The request id: which ids that arrive are kept, what a fresh one looks like, and where `current`
  * can see one.
  */
class RequestIdSuite extends munit.FunSuite {

  test("an id in a shape proxies and platforms send is kept as it arrived") {
    Seq(
      "9f2c41e0a7b35d18c4e6f0a2b7d93c51",
      "3fa85f64-5717-4562-b3fc-2c963f66afa6",
      "FrN3sXyZ_01-ab",
      "req_01HZX.retry:2"
    ).foreach(id => assertEquals(RequestId.of(Some(id)), id))
  }

  test("an id that could break a line, forge a field or swell the log is replaced") {
    Seq(
      "",
      "two words",
      "line\nbreak",
      "tab\there",
      "quote\"d",
      "key=value",
      "x" * 129
    ).foreach { unsafe =>
      val kept = RequestId.of(Some(unsafe))
      assertNotEquals(kept, unsafe)
      assert(RequestId.isSafe(kept), clue(kept))
    }
  }

  test("128 characters is the longest id kept") {
    val longest = "a" * 128
    assertEquals(RequestId.of(Some(longest)), longest)
  }

  test("a request that arrived without one is given a fresh one: a random UUID") {
    val fresh = RequestId.of(None)
    assertEquals(java.util.UUID.fromString(fresh).version(), 4)
    assertEquals(fresh, fresh.toLowerCase)
  }

  test("fresh ids differ") {
    val ids = Seq.fill(1000)(RequestId.fresh())
    assertEquals(ids.distinct.size, ids.size)
  }

  test("current names the id only inside the request that carries it") {
    assertEquals(RequestId.current, None)
    val inside = RequestId.within("first")(RequestId.current)
    assertEquals(inside, Some("first"))
    assertEquals(RequestId.current, None)
  }

  test("an inner request id hides the outer one and gives it back") {
    val seen = RequestId.within("outer") {
      val inner = RequestId.within("inner")(RequestId.current)
      (inner, RequestId.current)
    }
    assertEquals(seen, (Some("inner"), Some("outer")))
  }

  test("a failure out of the request still leaves no id behind") {
    intercept[IllegalStateException](RequestId.within("doomed")(throw new IllegalStateException))
    assertEquals(RequestId.current, None)
  }

  test("a thread the request did not start carries no id") {
    val seen = new AtomicReference[Option[String]](Some("unset"))
    RequestId.within("here") {
      val other = Thread.ofVirtual().start(() => seen.set(RequestId.current))
      other.join()
    }
    assertEquals(seen.get, None)
  }
}
