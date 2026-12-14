package io.eezo.json.upickle

import java.nio.charset.StandardCharsets

import io.eezo.core.{Id, Store, Version}
import io.eezo.http.*

class VersionApiSuite extends munit.FunSuite {

  case class Task(id: Id[Task], version: Version, title: String) derives Api

  private def makeApp(): (Store[Task], RouteTable) = {
    val store = InMemoryStore[Task]()
    (store, RouteTable(summon[Api[Task]].routes(store)))
  }

  private def jsonReq(
      method: Method,
      path: String,
      body: String = "",
      headers: Map[String, Seq[String]] = Map.empty
  ): Request =
    Request(
      method = method,
      path = path,
      query = Map.empty,
      headers = headers + ("Content-Type" -> Seq("application/json")),
      body = body.getBytes(StandardCharsets.UTF_8),
      pathParams = Map.empty,
      session = Session.empty,
      secure = false,
      currentUser = None
    )

  private def bodyText(r: Response): String = r.body match {
    case Body.Json(s) => s
    case _            => ""
  }

  test("Api create sets Version.initial and returns ETag") {
    val (store, rt) = makeApp()
    val res         = rt.dispatch(jsonReq(Method.POST, "/api/tasks", """{"title":"Buy milk"}"""))
    assertEquals(res.status, 201)
    assertEquals(res.header("ETag"), Some("\"1\""))
    val saved = store.all().head
    assertEquals(saved.version, Version.initial)
    assert(bodyText(res).contains(""""version":1"""))
  }

  test("Api show returns ETag header") {
    val (store, rt) = makeApp()
    val id          = Id.gen[Task]()
    store.insert(id, Task(id, Version(4L), "Read"))

    val res = rt.dispatch(jsonReq(Method.GET, s"/api/tasks/${id.show}"))
    assertEquals(res.status, 200)
    assertEquals(res.header("ETag"), Some("\"4\""))
  }

  test("Api update succeeds with JSON version or If-Match and bumps ETag") {
    val (store, rt) = makeApp()
    val id          = Id.gen[Task]()
    store.insert(id, Task(id, Version.initial, "Initial"))

    val r1 = rt.dispatch(
      jsonReq(Method.PUT, s"/api/tasks/${id.show}", """{"version":1,"title":"V2"}""")
    )
    assertEquals(r1.status, 200)
    assertEquals(r1.header("ETag"), Some("\"2\""))
    assert(bodyText(r1).contains(""""version":2"""))

    val r2 = rt.dispatch(
      jsonReq(
        Method.PUT,
        s"/api/tasks/${id.show}",
        """{"title":"V3"}""",
        Map("If-Match" -> Seq("\"2\""))
      )
    )
    assertEquals(r2.status, 200)
    assertEquals(r2.header("ETag"), Some("\"3\""))
    assertEquals(store.find(id).map(_.version), Some(Version(3L)))
  }

  test("Api update throws Conflict on stale version and NotFound on missing row") {
    val (store, rt) = makeApp()
    val id          = Id.gen[Task]()
    store.insert(id, Task(id, Version(3L), "Latest"))

    val c1 = intercept[Conflict] {
      rt.dispatch(
        jsonReq(Method.PUT, s"/api/tasks/${id.show}", """{"version":1,"title":"Stale"}""")
      )
    }
    assert(c1.detail.contains("modified by another request"))

    val c2 = intercept[Conflict] {
      rt.dispatch(
        jsonReq(
          Method.PUT,
          s"/api/tasks/${id.show}",
          """{"title":"Stale"}""",
          Map("If-Match" -> Seq("\"2\""))
        )
      )
    }
    assert(c2.detail.contains("modified by another request"))

    val missing = Id.gen[Task]()
    intercept[NotFound] {
      rt.dispatch(
        jsonReq(Method.PUT, s"/api/tasks/${missing.show}", """{"version":1,"title":"Ghost"}""")
      )
    }: Unit
  }
}
