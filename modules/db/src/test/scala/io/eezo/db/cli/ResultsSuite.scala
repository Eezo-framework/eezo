package io.eezo.db.cli

import io.eezo.db.schema.Change
import munit.FunSuite

class ResultsSuite extends FunSuite {

  private val drift   = List(Change.DropColumn("todo", "notes"))
  private val applied = List(PendingMigration(1, "0001_a.sql", List("create")))

  test("a migrate that opened no database, or left files pending, did not fail") {
    assert(!MigrateResult.Unopened.failed)
    assert(!MigrateResult.Pending(applied).failed)
  }

  test("a tampered migration file fails") {
    assert(MigrateResult.Tampered(List("bad")).failed)
  }

  test("up to date and applied fail only on drift") {
    assert(!MigrateResult.UpToDate(Nil).failed)
    assert(MigrateResult.UpToDate(drift).failed)
    assert(!MigrateResult.Applied(applied, Nil).failed)
    assert(MigrateResult.Applied(applied, drift).failed)
  }
}
