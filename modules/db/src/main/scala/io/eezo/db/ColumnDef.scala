package io.eezo.db

/** The runtime description of one column, produced by the `Table` macro.
  *
  * This type deliberately renders no DDL. Every `create table`, `alter table`, and `create index`
  * in the framework comes out of `schema.Ddl`, driven by a `Change`, the fresh database path
  * included, via `Differ.diff(SchemaSnap(Nil), _)`. One renderer means the migration path and the
  * reset path cannot drift apart (BACKLOG §4).
  */
final case class ColumnDef(
    name: String,
    pgType: PgType,
    nullable: Boolean,
    primaryKey: Boolean,
    checks: List[Check],
    references: Option[String] = None,
    default: Option[String] = None
) {
  def quoted: String = "\"" + name + "\""
}

object ColumnDef {
  def of[A](
      name: String,
      primaryKey: Boolean = false,
      references: Option[String] = None
  )(using c: Column[A]): ColumnDef =
    ColumnDef(name, c.pgType, c.nullable, primaryKey, c.checks, references, c.default)
}

/** A table's columns, for the statements that address rows rather than shape. */
final case class TableDef(
    name: String,
    columns: List[ColumnDef],
    versionColumn: Option[ColumnDef] = None
) {
  def quoted: String = "\"" + name + "\""

  def insert: String = {
    val names = columns.map(_.quoted).mkString(", ")
    val holes = columns.map(_ => "?").mkString(", ")
    s"insert into $quoted ($names) values ($holes)"
  }

  def selectAll: String = s"select ${columns.map(_.quoted).mkString(", ")} from $quoted"

  /** The primary key column. The `Table` macro refuses a model without an `id`, so this is total in
    * practice; the throw is for a `TableDef` assembled by hand.
    */
  def idColumn: ColumnDef =
    columns
      .find(_.primaryKey)
      .getOrElse(throw new IllegalStateException(s"table $name has no primary key column"))

  def selectById: String = s"$selectAll where ${idColumn.quoted} = ?"

  /** Every row in primary-key order, which is what `core`'s `Store[A]` promises `all()` returns.
    * Not `selectAll`'s job: a query with no `order by` is what db's own API hands the query DSL,
    * and the DSL's caller says its own order.
    */
  def selectAllOrderedById: String = s"$selectAll order by ${idColumn.quoted}"

  /** Sets **every** column, including the key, and binds them in declaration order.
    *
    * Setting the key to the value it already has is a no-op, and it buys the one thing that
    * matters: `encode` can be reused exactly as it is. A `set` clause that skipped the key would
    * need its own column ordering, and that is a second ordering decision to keep in step with
    * `decode`, the same trap DESIGN §9.4 avoids for the select list. The key is bound once more
    * after the columns, for the `where`. A version column is bound after the key.
    */
  def updateById: String = {
    val sets = columns.map(c => s"${c.quoted} = ?").mkString(", ")
    val ver  = versionColumn.map(v => s" and ${v.quoted} = ?").getOrElse("")
    s"update $quoted set $sets where ${idColumn.quoted} = ?$ver"
  }

  def deleteById: String = s"delete from $quoted where ${idColumn.quoted} = ?"

  /** The four statements above, narrowed to the rows one owner has.
    *
    * They are rendered here rather than assembled where they are used, for the reason every other
    * statement on this type is: a `where` composed at the call site is the one that is written four
    * times and forgotten on the fourth, and a narrowed `delete` that forgot its owner deletes
    * somebody else's row. Reading these five lines is how that is checked.
    *
    * The owner arrives as the `ColumnDef` the caller already resolved rather than as a name,
    * because a name would have to be quoted here and looked up somewhere else, and the lookup is
    * what turns a wrong owner field into a failure at boot instead of a wrong query at runtime.
    *
    * The owner comes **after** the key in the three keyed statements, so a caller binds the key
    * where it always bound it and the owner last. For the update that means after every column the
    * `set` clause writes, the key, the version if present, and then the owner.
    */
  def selectAllOrderedByIdOwnedBy(owner: ColumnDef): String =
    s"${selectWhere(s"${owner.quoted} = ?")} order by ${idColumn.quoted}"

  def selectByIdOwnedBy(owner: ColumnDef): String =
    selectWhere(s"${idColumn.quoted} = ? and ${owner.quoted} = ?")

  def updateByIdOwnedBy(owner: ColumnDef): String =
    s"$updateById and ${owner.quoted} = ?"

  def deleteByIdOwnedBy(owner: ColumnDef): String =
    s"$deleteById and ${owner.quoted} = ?"

  /** Built on `selectAll`, deliberately: the column list is rendered in exactly one place, so the
    * select list and `decode`'s offsets cannot drift apart (BACKLOG §4, DESIGN §9.4).
    */
  def selectWhere(where: String): String = s"$selectAll where $where"

  def countWhere(where: String): String = s"select count(*) from $quoted where $where"

  def deleteWhere(where: String): String = s"delete from $quoted where $where"

  def deleteAll: String = s"delete from $quoted"
}
