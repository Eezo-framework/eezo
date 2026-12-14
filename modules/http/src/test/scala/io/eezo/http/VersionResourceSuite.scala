package io.eezo.http

import io.eezo.core.{Id, Store, Version}

class VersionResourceSuite extends munit.FunSuite with ResourceFixtures {

  case class Article(id: Id[Article], version: Version, title: String) derives Form, Resource

  private def makeApp(): (Store[Article], RouteTable) = {
    val store = InMemoryStore[Article]()
    (store, RouteTable(summon[Resource[Article]].routes(store)))
  }

  test("Form omits Version from visible fields and show, and emits hidden input on edit") {
    val form = Form[Article]
    assertEquals(form.fields.map(_.name), Seq("title"))

    val row = Article(Id.gen[Article](), Version(3L), "Hello")
    assertEquals(form.show(row).map(_._1.name), Seq("title"))

    val newHtml = form.render("/articles", Method.POST, None, Csrf.Token.gen()).render
    assert(!newHtml.contains("""name="version""""))

    val editHtml = form.render("/articles/1", Method.PUT, Some(row), Csrf.Token.gen()).render
    assert(editHtml.contains("""<input type="hidden" name="version" value="3">"""))
  }

  test("Resource create initializes Version to 1 and update increments it") {
    val (store, rt) = makeApp()

    val created = rt.dispatch(request(Method.POST, "/articles", "title" -> "First"))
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
    val html = markup(res)
    assert(html.contains("modified by another user"))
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

    intercept[BadRequest] {
      rt.dispatch(request(Method.PUT, s"/articles/${id.show}", "title" -> "No Ver"))
    }: Unit
  }
}
