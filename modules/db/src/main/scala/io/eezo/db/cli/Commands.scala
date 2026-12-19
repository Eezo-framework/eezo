package io.eezo.db.cli

import io.eezo.db.{DB, Schema, Tx}
import io.eezo.db.migrate.{Decision, DeployCheck, Freeze, Migrator, Resolution}
import io.eezo.db.schema.{
  Change,
  CheckSpelling,
  ColumnSnap,
  Ddl,
  Differ,
  Introspect,
  SchemaSnap,
  TableSnap
}

import java.nio.file.Path

/** The database layer's commands, as library functions. Ported from `example/Cli.scala`, which was
  * their specification (design/cli.md §3); the two rules of layer 1 apply to every entry point
  * here: return values, never print; take capabilities, not connections. The http layer's are in
  * `io.eezo.http.cli.Commands`, in the same shape.
  *
  * `dbSchema` is the Postgres schema commands introspect, defaulting to `public` the way
  * `Introspect.snapshot` does. It is a parameter for the same reason `Freeze.defaultDbDir` is: with
  * it baked in, nothing here could be exercised outside the real database of whatever process is
  * running; the suites isolate by Postgres schema, and pass their own.
  *
  * `freeze` takes no capability: it diffs the committed snapshot against the code and writes files,
  * and the live database is deliberately not consulted (that is `sync`'s job). Front ends must not
  * install a `Database` to run it.
  */
object Commands {

  /** The live database against the model, as a diff. */
  def status(schema: Schema, dbSchema: String = "public")(using DB): StatusResult =
    StatusResult(CheckSpelling.drift(Conn.connection, schema.snapshot, dbSchema))

  /** The same diff, executed directly when `apply`: dev only, migrations are the reviewed path.
    *
    * A destructive or risky change refuses an unforced apply, exactly as `example/Cli.scala` did;
    * `force` applies everything, including what was blocked.
    *
    * The diff is reported in Postgres's spelling but run in the model's: Postgres does not always
    * spell its own spelling back the same way (an `in` on a varchar gains a cast per element), so a
    * check created from it would differ again on the next status, while one created from the
    * model's text is exactly the one the comparison probed, as a frozen migration's is.
    */
  def sync(schema: Schema, apply: Boolean, force: Boolean, dbSchema: String = "public")(using
      Tx
  ): SyncResult = {
    val model   = schema.snapshot
    val changes = CheckSpelling.drift(Conn.connection, model, dbSchema)
    val blocked = changes.filter(c => c.destructive || c.risky)
    val run     = apply && changes.nonEmpty && (blocked.isEmpty || force)
    if (run) execute(Ddl.render(changes.map(inModelSpelling(model))))
    SyncResult(changes, blocked, applied = run)
  }

  private def inModelSpelling(model: SchemaSnap)(change: Change)(using Tx): Change = {
    def column(table: String, name: String): Option[ColumnSnap] =
      model.tables.find(_.name == table).flatMap(_.columns.find(_.name == name))
    def own(table: String, col: ColumnSnap): ColumnSnap =
      column(table, col.name).fold(col)(m => col.copy(checks = m.checks))
    def spelled(table: String, col: ColumnSnap, check: String): List[String] =
      CheckSpelling
        .postgres(
          Conn.connection,
          SchemaSnap(List(TableSnap(table, List(col.copy(checks = List(check))), Nil)))
        )
        .tables
        .flatMap(_.columns.flatMap(_.checks))
    change match {
      case Change.CreateTable(t) =>
        Change.CreateTable(t.copy(columns = t.columns.map(own(t.name, _))))
      case Change.AddColumn(t, c)   => Change.AddColumn(t, own(t, c))
      case Change.AddCheck(t, c, e) =>
        // Postgres hands a column's checks back as a set, so the model check this one was spelled
        // from is the one that, spelled alone, comes back as it.
        val source = column(t, c).flatMap(m => m.checks.find(ck => spelled(t, m, ck) == List(e)))
        Change.AddCheck(t, c, source.getOrElse(e))
      case other => other
    }
  }

  /** Drift since the last freeze, written as a numbered, fingerprinted migration.
    *
    * `decide` is asked about **every** change, not only destructive ones: policy belongs to the
    * front end (the interactive one accepts what is safe on its own and prompts on the rest, an
    * agent passes its own), and a mechanism that filtered in advance would leave policies shaped
    * like `--skip-destructive` nowhere to live.
    */
  def freeze(
      schema: Schema,
      name: String,
      decide: Change => Decision,
      dir: Path = Freeze.defaultDbDir
  ): FreezeResult = {
    val to      = schema.snapshot
    val changes = Differ.diff(Freeze.committedSnapshot(dir), to)
    if (changes.isEmpty) FreezeResult(None, Nil)
    else {
      val resolutions = changes.map(c => Resolution(c, decide(c)))
      FreezeResult(Some(Freeze.write(name, resolutions, to, dir)), resolutions)
    }
  }

  /** Whether `migrate` has nothing to do before any database is asked: no migration file in `dir`
    * and no table in the model. When it holds, `MigrateResult.Unopened` is the answer.
    */
  def nothingToMigrate(schema: Schema, dir: Path): Boolean =
    Freeze.existing(dir).isEmpty && schema.snapshot.tables.isEmpty

  /** Pending migrations listed, applied when `apply`, and the database verified against the model
    * once the ledger is settled.
    */
  def migrate(
      schema: Schema,
      apply: Boolean,
      dir: Path = Freeze.defaultDbDir,
      dbSchema: String = "public"
  )(using Tx): MigrateResult =
    Migrator.status(dir) match {
      case Migrator.Status.Tampered(problems) => MigrateResult.Tampered(problems)
      case Migrator.Status.Ok(Nil)            => MigrateResult.UpToDate(verify(schema, dbSchema))
      case Migrator.Status.Ok(pending)        =>
        val listed = pending.map { case (n, file, stmts) => PendingMigration(n, file, stmts) }
        if (!apply) MigrateResult.Pending(listed)
        else {
          Migrator.apply(pending)
          MigrateResult.Applied(listed, verify(schema, dbSchema))
        }
    }

  /** Every table in the live schema dropped, and the migration ledger with them. */
  def drop(dbSchema: String = "public")(using Tx): DropResult = {
    val tables = Introspect.snapshot(Conn.connection, dbSchema).tables.map(_.name)
    execute(
      tables.map(t => s"""drop table if exists "$t" cascade""") :+
        """drop table if exists "eezo_migrations""""
    )
    DropResult(tables)
  }

  /** [[drop]], then the model's full DDL, the same code path migrations take. */
  def reset(schema: Schema, dbSchema: String = "public")(using Tx): ResetResult = {
    val dropped = drop(dbSchema)
    execute(schema.ddl)
    ResetResult(dropped.tables, schema.ddl)
  }

  def ddl(schema: Schema): List[String] = schema.ddl

  def dump(schema: Schema): String = schema.snapshot.render

  private def verify(schema: Schema, dbSchema: String)(using Tx): List[Change] =
    DeployCheck.verify(Conn.connection, schema.snapshot, dbSchema).fold(identity, _ => Nil)

  private def execute(statements: List[String])(using Tx): Unit = {
    val st = Conn.connection.createStatement()
    try statements.foreach(s => st.execute(s))
    finally st.close()
  }
}
