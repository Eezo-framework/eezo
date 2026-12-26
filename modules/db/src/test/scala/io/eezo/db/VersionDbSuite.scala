package io.eezo.db

import munit.FunSuite
import io.eezo.core.{Id, Version}
import io.eezo.db.schema.{Change, Ddl, Differ, Snapshot}

class VersionDbSuite extends FunSuite {

  case class Article(id: Id[Article], rev: Version, title: String) derives Table
  case class Plain(id: Id[Plain], title: String) derives Table

  test("TableMacro derives versionColumn, versionOf, withVersion, and versioned updateByIdSql") {
    val t = Table[Article]
    assertEquals(t.versionColumn.map(_.name), Some("rev"))
    assertEquals(t.versionColumn.flatMap(_.default), Some("1"))
    assertEquals(
      t.updateByIdSql,
      """update "article" set "id" = ?, "rev" = ?, "title" = ? where "id" = ? and "rev" = ?"""
    )

    val row = Article(Id.gen[Article](), Version.initial, "Hello")
    assertEquals(t.versionOf(row), Some(Version.initial))
    assertEquals(t.withVersion(row, Version(5L)).rev, Version(5L))
  }

  test("Plain table without Version has no versionColumn and unchanged updateByIdSql") {
    val t = Table[Plain]
    assertEquals(t.versionColumn, None)
    assertEquals(
      t.updateByIdSql,
      """update "plain" set "id" = ?, "title" = ? where "id" = ?"""
    )
  }

  test("TableDef.updateByIdOwnedBy appends owner after version") {
    val t     = Table[Article]
    val owner = t.columns.find(_.name == "title").get
    assertEquals(
      t.tableDef.updateByIdOwnedBy(owner),
      """update "article" set "id" = ?, "rev" = ?, "title" = ? where "id" = ? and "rev" = ? and "title" = ?"""
    )
  }

  test("Ddl emits default 1 for Version column on CreateTable and AddColumn") {
    val t      = Table[Article]
    val col    = Snapshot.column(t.versionColumn.get)
    val addSql = Ddl.render(Change.AddColumn("article", col))
    assertEquals(
      addSql,
      """alter table "article" add column "rev" bigint not null default 1"""
    )

    val createSql = Ddl.render(
      Differ.diff(
        io.eezo.db.schema.SchemaSnap(Nil),
        new Schema {
          val _ = table[Article]
        }.snapshot
      )
    )
    assert(createSql.exists(_.contains(""""rev" bigint not null default 1""")))
  }

  test("deriving Table with two Version fields fails to compile") {
    val errors = scala.compiletime.testing.typeCheckErrors(
      """
      import io.eezo.core.{Id, Version}
      import io.eezo.db.Table
      case class Bad(id: Id[Bad], v1: Version, v2: Version) derives Table
      """
    )
    assert(errors.nonEmpty)
    assert(errors.exists(_.message == "A model can have at most one `Version` field."))
  }
}
