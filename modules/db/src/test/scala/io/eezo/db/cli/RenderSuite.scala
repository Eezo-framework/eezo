package io.eezo.db.cli

import io.eezo.db.schema.Change
import munit.FunSuite

class RenderSuite extends FunSuite {

  private val drop    = Change.DropColumn("todo", "notes")
  private val pending = List(PendingMigration(1, "0001_a.sql", List("create", "alter")))

  test("migrate with nothing to migrate says the database was not opened, and claims no match") {
    val text = Render.migrate(MigrateResult.Unopened)
    assertEquals(
      text,
      "no migrations and no tables in the model: nothing to do, the database was not opened"
    )
    assert(!text.contains("database matches model"))
  }

  test("migrate lists each tampered file and says how to repair") {
    val text = Render.migrate(MigrateResult.Tampered(List("0001_a.sql was edited")))
    assert(text.startsWith("  ✗ 0001_a.sql was edited\n"))
    assert(text.contains("migration integrity check failed."))
    assert(
      text.endsWith(
        "Migrations are generated. Change the model and re-freeze; don't edit the files."
      )
    )
  }

  test("migrate up to date reports the match, or the drift with its count") {
    assertEquals(
      Render.migrate(MigrateResult.UpToDate(Nil)),
      "no pending migrations\ndatabase matches model ✓"
    )
    val drifted = Render.migrate(MigrateResult.UpToDate(List(drop)))
    assert(drifted.startsWith("no pending migrations\n"))
    assert(drifted.endsWith("database does not match model (1 difference(s))"))
  }

  test("migrate puts each tampered file on its own line") {
    val text = Render.migrate(MigrateResult.Tampered(List("a", "b")))
    assert(text.startsWith("  ✗ a\n  ✗ b\nmigration integrity check failed.\n"), text)
  }

  test("migrate without --apply lists the pending files and names the flag") {
    assertEquals(
      Render.migrate(MigrateResult.Pending(pending)),
      "  0001  0001_a.sql  (2 statements)\n\n--apply to execute"
    )
  }

  test("migrate applied lists the files and then verifies") {
    assertEquals(
      Render.migrate(MigrateResult.Applied(pending, Nil)),
      "  0001  0001_a.sql  (2 statements)\n\napplied ✓\ndatabase matches model ✓"
    )
  }
}
