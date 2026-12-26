package io.eezo.live

import munit.FunSuite
import io.eezo.core.{Id, Store, Version}
import io.eezo.core.html.{Attrs, Html, Tags}
import io.eezo.http.InMemoryStore

class LiveVersionSuite extends FunSuite {

  case class Doc(id: Id[Doc], version: Version, title: String)

  case class EditorState(
      id: Id[Doc],
      version: Version,
      draftTitle: String,
      conflict: Option[Doc] = None,
      savedCount: Int = 0
  )

  private class DocEditor(id: Id[Doc], store: Store[Doc]) extends Component[EditorState] {

    def init(ctx: Init[EditorState]): EditorState = {
      val doc = store.find(id).get
      EditorState(doc.id, doc.version, doc.title)
    }

    def handle(event: Event, s: EditorState): EditorState = event.name match {
      case "title-changed" =>
        s.copy(draftTitle = event.payload.getOrElse("value", s.draftTitle))

      case "save" =>
        val candidate = Doc(s.id, s.version, s.draftTitle)
        if (store.update(s.id, candidate)) {
          val updated = store.find(s.id).get
          s.copy(version = updated.version, conflict = None, savedCount = s.savedCount + 1)
        } else {
          s.copy(conflict = store.find(s.id))
        }

      case "reload" =>
        store.find(s.id) match {
          case Some(latest) =>
            s.copy(version = latest.version, draftTitle = latest.title, conflict = None)
          case None => s
        }

      case "overwrite" =>
        s.conflict match {
          case Some(latest) =>
            val candidate = Doc(s.id, latest.version, s.draftTitle)
            if (store.update(s.id, candidate)) {
              val updated = store.find(s.id).get
              s.copy(version = updated.version, conflict = None, savedCount = s.savedCount + 1)
            } else {
              s.copy(conflict = store.find(s.id))
            }
          case None => s
        }

      case _ => s
    }

    def render(s: EditorState): Html =
      Tags.div(
        s.conflict.toSeq.map(latest =>
          Live.conflictBanner(
            s"Stale edit: server is at version ${latest.version.show}",
            reloadEvent = "reload",
            overwriteEvent = Some("overwrite")
          )
        ),
        Tags.form(
          Live.onSubmit("save"),
          Tags.input(Attrs.tpe  := "text", Attrs.name := "title", Attrs.value := s.draftTitle),
          Tags.button(Attrs.tpe := "submit", "Save")
        )
      )
  }

  test("two live tabs editing the same record detect stale version and recover cleanly") {
    val store = InMemoryStore[Doc](_.version, (doc, version) => doc.copy(version = version))
    val id    = Id.gen[Doc]()
    store.insert(id, Doc(id, Version.initial, "Initial"))

    val tab1 = new DocEditor(id, store)
    val tab2 = new DocEditor(id, store)

    var s1 = tab1.init(null)
    var s2 = tab2.init(null)

    s1 = tab1.handle(Event("title-changed", Map("value" -> "Tab 1 Edit")), s1)
    s1 = tab1.handle(Event("save"), s1)
    assertEquals(s1.version, Version(2L))
    assertEquals(s1.conflict, None)

    s2 = tab2.handle(Event("title-changed", Map("value" -> "Tab 2 Draft")), s2)
    s2 = tab2.handle(Event("save"), s2)
    assertEquals(s2.conflict.map(_.version), Some(Version(2L)))
    assertEquals(s2.draftTitle, "Tab 2 Draft")

    val html = tab2.render(s2).render
    assert(html.contains("eezo-conflict"))
    assert(html.contains("Stale edit: server is at version 2"))
    assert(html.contains("Reload latest"))
    assert(html.contains("Overwrite"))

    s2 = tab2.handle(Event("overwrite"), s2)
    assertEquals(s2.conflict, None)
    assertEquals(s2.version, Version(3L))
    assertEquals(store.find(id).map(_.title), Some("Tab 2 Draft"))
  }

  test("conflict banner binds reload and optional overwrite events") {
    assertEquals(
      Live.conflictBanner("Stale", "reload", Some("overwrite")).render,
      """<div class="eezo-conflict" role="alert"><p>Stale</p><button type="button" data-eezo-click="reload">Reload latest</button><button type="button" data-eezo-click="overwrite">Overwrite</button></div>"""
    )
    assertEquals(
      Live.conflictBanner("Stale", "reload").render,
      """<div class="eezo-conflict" role="alert"><p>Stale</p><button type="button" data-eezo-click="reload">Reload latest</button></div>"""
    )
  }
}
