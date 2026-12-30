package io.eezo.http

import io.eezo.core.{Id, OwnerOf, Store, Version}

class VersionResourceSuite extends munit.FunSuite with ResourceFixtures {

  case class Article(id: Id[Article], version: Version, title: String) derives Form, Resource
  case class Author(id: Id[Author])
  case class Entry(id: Id[Entry], author: Id[Author], version: Version, title: String)
      derives Form,
        Resource
  case class Priced(id: Id[Priced], version: Version, price: Int) derives Form, Resource
  case class Wide(
      id: Id[Wide],
      a01: String,
      a02: String,
      a03: String,
      a04: String,
      a05: String,
      a06: String,
      a07: String,
      a08: String,
      a09: String,
      a10: String,
      a11: String,
      a12: String,
      a13: String,
      a14: String,
      a15: String,
      a16: String,
      a17: String,
      a18: String,
      a19: String,
      a20: String,
      a21: String,
      a22: String,
      a23: String,
      a24: String,
      a25: String,
      a26: String,
      a27: String,
      a28: String,
      a29: String,
      a30: String
  ) derives Form,
        Resource

  test("a wide model derives a form and resource") {
    assertEquals(Form[Wide].fields.size, 30)
    assertEquals(Resource[Wide].routes(InMemoryStore[Wide]()).size, 7)
  }

  test("Form and Resource refuse multiple version fields") {
    val form = scala.compiletime.testing.typeCheckErrors("""
      import io.eezo.core.{Id, Version}
      import io.eezo.http.Form
      case class Bad(id: Id[Bad], a: Version, b: Version) derives Form
    """)
    val resource = scala.compiletime.testing.typeCheckErrors("""
      import io.eezo.core.{Id, Version}
      import io.eezo.http.{Form, Resource}
      case class Bad(id: Id[Bad], a: Version, b: Version) derives Resource
      object Bad { given Form[Bad] = ??? }
    """)
    assert(form.exists(_.message == "A model can have at most one `Version` field."))
    assert(resource.exists(_.message == "A model can have at most one `Version` field."))
  }

  private def makeApp(): (Store[Article], RouteTable) = {
    val store = InMemoryStore.forModel[Article]
    (store, RouteTable(summon[Resource[Article]].routes(store)))
  }

  test("Form omits Version from visible fields and show, and emits hidden input on edit") {
    val form = Form[Article]
    assertEquals(form.fields.map(_.name), Seq("title"))

    val row = Article(Id.gen[Article](), Version(3L), "Hello")
    assertEquals(form.show(row).map(_._1.name), Seq("title"))

    val newHtml = form.render("/articles", Method.POST, None, Csrf.Token.gen()).render
    assert(!newHtml.contains("""name="version""""))

    val editHtml = form.render("/articles/1", Method.PUT, Some(row), token).render
    assertEquals(
      editHtml,
      """<form action="/articles/1" method="post">""" +
        """<input type="hidden" name="_method" value="PUT">""" +
        s"""<input type="hidden" name="_csrf" value="${token.value}">""" +
        """<input type="hidden" name="version" value="3">""" +
        """<div><label for="title">Title</label>""" +
        """<input type="text" id="title" name="title" value="Hello"></div>""" +
        """<button type="submit">Save</button></form>"""
    )
  }

  test("Resource create initializes Version to 1 and update increments it") {
    val (store, rt) = makeApp()

    val created = rt.dispatch(
      request(Method.POST, "/articles", "title" -> "First", "version" -> "9223372036854775807")
    )
    assertEquals(created.status, 303)
    val saved = store.all().head
    assertEquals(saved.version, Version.initial)
    assertEquals(saved.title, "First")

    val updated = rt.dispatch(
      request(Method.PUT, s"/articles/${saved.id.show}", "title" -> "Updated", "version" -> "1")
    )
    assertEquals(updated.status, 303)
    assertEquals(store.find(saved.id).map(_.version), Some(Version(2L)))
    assertEquals(store.find(saved.id).map(_.title), Some("Updated"))
  }

  test("Resource update returns 409 Conflict HTML form with preserved typing and latest version") {
    val (store, rt) = makeApp()
    val id          = Id.gen[Article]()
    store.insert(id, Article(id, Version(2L), "Server Title"))

    val res = rt.dispatch(
      request(Method.PUT, s"/articles/${id.show}", "title" -> "Stale Tab", "version" -> "1")
    )
    assertEquals(res.status, 409)
    val html     = markup(res)
    val messages = """<p class="error">([^<]*)</p>""".r.findAllMatchIn(html).map(_.group(1)).toList
    assertEquals(
      messages,
      List(
        "This record was modified by another user since you opened it. " +
          "Your changes are shown below; save again to overwrite."
      )
    )
    assert(html.contains("""value="Stale Tab""""))
    assert(html.contains("""<input type="hidden" name="version" value="2">"""))
    assertEquals(store.find(id).map(_.title), Some("Server Title"))
  }

  test("Resource update throws NotFound when row does not exist") {
    val (_, rt) = makeApp()
    val missing = Id.gen[Article]()
    intercept[NotFound] {
      rt.dispatch(
        request(Method.PUT, s"/articles/${missing.show}", "title" -> "Ghost", "version" -> "1")
      )
    }: Unit
  }

  test("Resource update throws BadRequest when hidden version is missing") {
    val (store, rt) = makeApp()
    val id          = Id.gen[Article]()
    store.insert(id, Article(id, Version.initial, "Title"))

    val error = intercept[BadRequest] {
      rt.dispatch(request(Method.PUT, s"/articles/${id.show}", "title" -> "No Ver"))
    }
    assertEquals(error.detail, "version is required")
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
    val routes = RouteTable(Resource[Entry].routes(store, guarded))
    val id     = Id.gen[Entry]()
    val latest = Entry(id, owner, Version(2), "Latest")
    store.insert(id, latest)
    val result = routes.dispatch(
      request(Method.PUT, s"/entries/${id.show}", "version" -> "1", "title" -> "Stale")
    )
    assertEquals(result.status, 409)
    assertEquals(store.find(id), Some(latest))
  }

  test("a covered versioned update refuses a foreign row and detects the owner's stale write") {
    val owner                               = Id.gen[Author]()
    val other                               = Id.gen[Author]()
    val ownerOf                             = OwnerOf[Entry, Id[Author]]("author", _.author)
    val store                               = InMemoryStore.scopedForModel(ownerOf)
    def routes(who: Id[Author]): RouteTable = RouteTable(
      Resource[Entry].routes(
        store,
        Owned[Entry, Author](
          ownerOf,
          _ => Some(who),
          Set(Action.Update),
          Guarded(Action.values.toSet, identity, Seq.empty)
        )
      )
    )
    val id      = Id.gen[Entry]()
    val initial = Entry(id, owner, Version.initial, "Initial")
    store.insert(id, initial)
    intercept[Forbidden] {
      routes(other).dispatch(
        request(Method.PUT, s"/entries/${id.show}", "version" -> "1", "title" -> "Foreign")
      )
    }
    assertEquals(store.find(id), Some(initial))
    val saved = routes(owner).dispatch(
      request(Method.PUT, s"/entries/${id.show}", "version" -> "1", "title" -> "Saved")
    )
    assertEquals(saved.status, 303)
    assertEquals(store.find(id), Some(initial.copy(version = Version(2), title = "Saved")))
    val stale = routes(owner).dispatch(
      request(Method.PUT, s"/entries/${id.show}", "version" -> "1", "title" -> "Stale")
    )
    assertEquals(stale.status, 409)
    assertEquals(store.find(id), Some(initial.copy(version = Version(2), title = "Saved")))
  }

  test("a rejected update preserves the submitted hidden version") {
    val store = InMemoryStore.forModel[Priced]
    val id    = Id.gen[Priced]()
    store.insert(id, Priced(id, Version(3), 10))
    val routes = RouteTable(Resource[Priced].routes(store))
    val result = routes.dispatch(
      request(Method.PUT, s"/priceds/${id.show}", "version" -> "3", "price" -> "not a number")
    )
    assertEquals(result.status, 422)
    assert(markup(result).contains("""<input type="hidden" name="version" value="3">"""))
  }
}
