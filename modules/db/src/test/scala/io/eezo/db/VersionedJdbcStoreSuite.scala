package io.eezo.db

import io.eezo.core.{Id, OwnerOf, Store, Version}
import io.eezo.core.support.VersionedStoreContract
import io.eezo.db.Scopes.*
import io.eezo.db.schema.{Change, ColumnSnap, Ddl, Differ}
import io.eezo.db.support.DbSuite

class VersionedJdbcStoreSuite
    extends DbSuite
    with VersionedStoreContract[VersionedJdbcStoreSuite.Entry, String] {
  import VersionedJdbcStoreSuite.*

  override def beforeEach(context: BeforeEach): Unit = {
    super.beforeEach(context)
    create(Entries)
  }

  def emptyVersionedWorld(): (Store[Entry], String => Store[Entry]) = {
    val owned = JdbcStore.owned(OwnerOf[Entry, String]("owner", _.owner))
    (JdbcStore[Entry](), owner => owned.by(owner))
  }
  def versionedRow(id: Id[Entry], owner: String, version: Version, label: String): Entry =
    Entry(id, owner, version, label)
  def versionedOwner: String = "ada"
  def versionedOther: String = "grace"

  test("Table update and updateById check the version and advance it") {
    val row = Entry(Id.gen[Entry](), "ada", Version.initial, "initial")
    transact { Table[Entry].insert(row) }
    assertEquals(transact { Table[Entry].update(row.copy(label = "first")) }, 1)
    assertEquals(transact { Table[Entry].update(row) }, 0)
    val latest = row.copy(version = Version(2), label = "first")
    assertEquals(read { Table[Entry].findById(row.id) }, Some(latest))
    assertEquals(transact { Table[Entry].updateById(row.id, latest.copy(label = "second")) }, 1)
    assertEquals(transact { Table[Entry].updateById(row.id, latest) }, 0)
    assertEquals(
      read { Table[Entry].findById(row.id) },
      Some(latest.copy(version = Version(3), label = "second"))
    )
  }

  test("unscoped Table and JDBC updates do not restrict the owner") {
    val tableRow = Entry(Id.gen[Entry](), "ada", Version.initial, "table")
    val storeRow = Entry(Id.gen[Entry](), "ada", Version.initial, "store")
    transact {
      Table[Entry].insert(tableRow)
      Table[Entry].insert(storeRow)
    }

    assertEquals(transact { Table[Entry].update(tableRow.copy(owner = "grace")) }, 1)
    assert(JdbcStore[Entry]().update(storeRow.id, storeRow.copy(owner = "grace")))
    assertEquals(
      read { Table[Entry].findById(tableRow.id) },
      Some(tableRow.copy(owner = "grace", version = Version(2)))
    )
    assertEquals(
      JdbcStore[Entry]().find(storeRow.id),
      Some(storeRow.copy(owner = "grace", version = Version(2)))
    )
  }

  test("adding a version to a nonempty table backfills rows and leaves no schema drift") {
    exec("""alter table "entry" drop column "version"""")
    val id = Id.gen[Entry]()
    exec(
      s"""insert into "entry" ("id", "owner", "label") values ('${id.show}', 'ada', 'existing')"""
    )
    val changes = Differ.diff(live(), Entries.snapshot)
    assertEquals(
      changes,
      List(
        Change.AddColumn(
          "entry",
          ColumnSnap("version", "bigint", false, false, Nil, None, Some("1"))
        )
      )
    )
    assertEquals(
      Ddl.render(changes),
      List("""alter table "entry" add column "version" bigint not null default 1""")
    )
    exec(Ddl.render(changes)*)
    assertEquals(JdbcStore[Entry]().find(id), Some(Entry(id, "ada", Version.initial, "existing")))
    assertEquals(Differ.diff(live(), Entries.snapshot), Nil)
  }
}

object VersionedJdbcStoreSuite {
  case class Entry(id: Id[Entry], owner: String, version: Version, label: String) derives Table
  object Entries extends Schema {
    val entries = table[Entry]
  }
}
