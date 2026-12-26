package io.eezo.json.upickle

import java.nio.charset.StandardCharsets

import io.eezo.core.{Id, OwnerOf, Store, Version}
import io.eezo.http.*

class VersionApiSuite extends munit.FunSuite {

  case class Task(id: Id[Task], version: Version, title: String) derives Api
  case class Plain(id: Id[Plain], title: String) derives Api
  case class Author(id: Id[Author])
  case class Entry(id: Id[Entry], author: Id[Author], version: Version, title: String) derives Api
  case class Defaulted(id: Id[Defaulted], title: String, version: Version = Version.initial)
      derives Api

  test("Api refuses multiple version fields") {
    val errors = scala.compiletime.testing.typeCheckErrors("""
      import io.eezo.core.{Id, Version}
      import io.eezo.http.Api
      import io.eezo.json.upickle.given
      case class Bad(id: Id[Bad], a: Version, b: Version) derives Api
    """)
    assert(errors.exists(_.message == "A model can have at most one `Version` field."))
  }

  private def makeApp(): (Store[Task], RouteTable) = {
    val store = InMemoryStore.forModel[Task]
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
    assertEquals(c1.detail, "Task was modified by another request")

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
    assertEquals(c2.detail, "Task was modified by another request")

    val missing = Id.gen[Task]()
    intercept[NotFound] {
      rt.dispatch(
        jsonReq(Method.PUT, s"/api/tasks/${missing.show}", """{"version":1,"title":"Ghost"}""")
      )
    }: Unit
  }

  test("an uncovered update on an owned model still checks its version") {
    val owner   = Id.gen[Author]()
    val ownerOf = OwnerOf[Entry, Id[Author]]("author", _.author)
    val store   = InMemoryStore.scopedForModel(ownerOf)
    val guarded = Owned[Entry, Author](
      ownerOf,
      _ => Some(owner),
      Set(Action.Destroy),
      Guarded(Action.values.toSet, identity, Seq.empty)
    )
    val routes = RouteTable(Api[Entry].routes(store, guarded))
    val id     = Id.gen[Entry]()
    val latest = Entry(id, owner, Version(2), "Latest")
    store.insert(id, latest)
    val error = intercept[Conflict] {
      routes.dispatch(
        jsonReq(Method.PUT, s"/api/entries/${id.show}", """{"version":1,"title":"Stale"}""")
      )
    }
    assertEquals(error.detail, "Entry was modified by another request")
    assertEquals(store.find(id), Some(latest))
  }

  test("If-Match accepts a complete quoted tag, weak tag, or number and refuses malformed values") {
    val (store, routes) = makeApp()
    val id              = Id.gen[Task]()
    for (tag <- Seq("\"1\"", "W/\"1\"", "1")) {
      store.insert(id, Task(id, Version.initial, "Initial"))
      val response = routes.dispatch(
        jsonReq(
          Method.PUT,
          s"/api/tasks/${id.show}",
          """{"title":"Updated"}""",
          Map("If-Match" -> Seq(tag))
        )
      )
      assertEquals(response.status, 200)
    }
    for (
      (tag, message) <- Seq(
        "*"            -> "If-Match is not a number",
        "\"1\", \"2\"" -> "If-Match is not a valid tag",
        ""             -> "If-Match is not a number",
        "\"2"          -> "If-Match is not a valid tag",
        "\"abc\""      -> "If-Match is not a number"
      )
    ) {
      val error = intercept[BadRequest] {
        routes.dispatch(
          jsonReq(
            Method.PUT,
            s"/api/tasks/${id.show}",
            """{"title":"Updated"}""",
            Map("If-Match" -> Seq(tag))
          )
        )
      }
      assertEquals(error.detail, message)
    }
  }

  test("If-Match is ignored on an unversioned model") {
    val store = InMemoryStore[Plain]()
    val id    = Id.gen[Plain]()
    store.insert(id, Plain(id, "Initial"))
    val routes = RouteTable(Api[Plain].routes(store))
    for (tag <- Seq("*", "\"abc\"")) {
      val response = routes.dispatch(
        jsonReq(
          Method.PUT,
          s"/api/plains/${id.show}",
          """{"title":"Updated"}""",
          Map("If-Match" -> Seq(tag))
        )
      )
      assertEquals(response.status, 200)
    }
  }

  test("a nonpositive JSON version is refused as unfit") {
    val (store, routes) = makeApp()
    val id              = Id.gen[Task]()
    store.insert(id, Task(id, Version.initial, "Initial"))
    for (version <- Seq(0, -1)) {
      val error = intercept[UnprocessableContent] {
        routes.dispatch(
          jsonReq(
            Method.PUT,
            s"/api/tasks/${id.show}",
            s"""{"version":$version,"title":"Updated"}"""
          )
        )
      }
      assertEquals(error.detail, "is not a valid version at $['version']")
    }
  }

  test("a body version must agree with If-Match") {
    val (store, routes) = makeApp()
    val id              = Id.gen[Task]()
    val latest          = Task(id, Version(3), "Latest")
    store.insert(id, latest)
    val error = intercept[BadRequest] {
      routes.dispatch(
        jsonReq(
          Method.PUT,
          s"/api/tasks/${id.show}",
          """{"version":1,"title":"Stale"}""",
          Map("If-Match" -> Seq("\"3\""))
        )
      )
    }
    assertEquals(error.detail, "If-Match does not match version")
    assertEquals(store.find(id), Some(latest))
    val response = routes.dispatch(
      jsonReq(
        Method.PUT,
        s"/api/tasks/${id.show}",
        """{"version":3,"title":"Updated"}""",
        Map("If-Match" -> Seq("\"3\""))
      )
    )
    assertEquals(response.status, 200)
    assertEquals(store.find(id).map(_.version), Some(Version(4)))
  }

  test("a default version is written and is required on update without If-Match") {
    val store   = InMemoryStore.forModel[Defaulted]
    val routes  = RouteTable(Api[Defaulted].routes(store))
    val created =
      routes.dispatch(jsonReq(Method.POST, "/api/defaulteds", """{"title":"First"}"""))
    val id = store.all().head.id
    assertEquals(created.status, 201)
    assert(bodyText(created).contains(""""version":1"""))
    assert(
      bodyText(routes.dispatch(jsonReq(Method.GET, s"/api/defaulteds/${id.show}")))
        .contains(""""version":1""")
    )
    assert(
      bodyText(routes.dispatch(jsonReq(Method.GET, "/api/defaulteds")))
        .contains(""""version":1""")
    )
    val error = intercept[UnprocessableContent] {
      routes.dispatch(
        jsonReq(Method.PUT, s"/api/defaulteds/${id.show}", """{"title":"Missing"}""")
      )
    }
    assertEquals(error.detail, "version is required")
    assertEquals(store.find(id).map(_.title), Some("First"))
    val updated = routes.dispatch(
      jsonReq(
        Method.PUT,
        s"/api/defaulteds/${id.show}",
        """{"title":"Next"}""",
        Map("If-Match" -> Seq("\"1\""))
      )
    )
    assertEquals(updated.status, 200)
    assert(bodyText(updated).contains(""""version":2"""))
  }
}
