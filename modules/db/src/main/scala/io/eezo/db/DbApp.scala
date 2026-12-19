package io.eezo.db

import io.eezo.config.ConfigApp
import io.eezo.core.Dispatch.Usage
import io.eezo.db.Scopes.{read, transact}
import io.eezo.db.cli.{Commands, MigrateResult, Render, RenderJson}
import io.eezo.db.engine.Installed
import io.eezo.db.migrate.{Decision, Freeze}
import io.eezo.db.schema.Change

import java.nio.file.Path
import scala.annotation.retainsCap
import scala.caps.unsafe.unsafeAssumePure
import scala.io.StdIn

/** The database layer's entry trait: the one an application on `eezo-db` alone extends.
  *
  * {{{
  * object Main extends DbApp {
  *   override def schema: Schema = AppSchema
  *   override def boot(): Unit   = transact { /* a job over rows */ }
  * }
  * }}}
  *
  * The layer is declarative. The application names its [[schema]] and says what [[boot]] does; the
  * framework builds the `Database` from `DbInit`'s overrides, installs it around the program, and
  * closes it after. `main` is inherited from `Dispatch`: `sbt run` runs the program once with a
  * database installed, and `eezo db status|sync|freeze|migrate|reset|drop|dump|ddl` are the schema
  * commands (design/cli.md §4), one namespace so that `help` reads as the application's commands
  * and then the database's. `db` alone, or `db help`, lists that namespace by itself. The bare
  * spellings (`migrate --apply` without `db`) are still answered, silently: a deploy's release
  * command written before the namespace existed must keep running in the image that carries this
  * code. `dev` and `routes` are the http layer's and do not exist here: `eezoDev` on a database
  * only application prints the unknown command line on every save, and a rerun on save loop for a
  * job is sbt's own `~run`.
  *
  * A `Database` is installed only around what needs one. `ddl`, `dump`, `freeze` and `help` never
  * touch it, so they work with the database down. `migrate` does not touch it either when there is
  * nothing to migrate, no migration file and no table in the model: it exits 0 and says the
  * database was not opened. The program and the other commands get one for their whole duration.
  * Installing never waits on the network: the pool starts empty (`initializationFailTimeout`
  * negative), so `Database.connect` returns at once and the pool fills in the background. It is
  * deliberately not eager, as Phoenix is not: with Postgres down, `dev` keeps serving every page
  * that needs no database, and `sbt run` fails on the first query that needs Postgres, after the
  * acquire timeout, rather than refusing to start.
  *
  * The program is the one exception to starting regardless: when the build names a Config class,
  * `ConfigApp` reads it before [[withDatabase]], and a refused read exits 1 with no `Database`
  * built, because a value the application needs is missing and no pool would bring it.
  */
trait DbApp extends ConfigApp with DbInit {

  /** The application's schema, `object AppSchema extends Schema` named here. Abstract: a database
    * layer is its schema, and an application without one is a mistake.
    */
  def schema: Schema

  /** The program: what `sbt run` does, once, with a `Database` installed. Abstract, because a
    * database only application is its program. The umbrella supplies the http layer's default,
    * which is to serve.
    */
  def boot(): Unit

  private[db] def dbDir: Path = Freeze.defaultDbDir

  /** The lifecycle, scoped to one command: built, installed, closed. Final, and protected rather
    * than private so the umbrella can wrap the dev server in it.
    */
  protected final def withDatabase[A](f: => A): A = {
    val db = database
    Installed.install(db)
    try f
    finally {
      Installed.uninstall()
      db.close()
    }
  }

  /** What `sbt run` does on this layer: [[boot]] with a `Database` installed around it. Concrete
    * here and in the http layer both, so a trait that stacks the two inherits two and must say
    * which one it means; the umbrella says this one. No `override` here, deliberately: see
    * `Dispatch.program`.
    */
  protected def program(): Unit = withDatabase(boot())

  override protected def commands: PartialFunction[List[String], Int] = guarded.unsafeAssumePure

  /** This layer's arms: the `db` namespace over [[schemaArms]], its own `help`, its own unknown
    * command answer, and the bare spellings as an alias (see the trait's note). The capture
    * annotation is `^` spelled the way scalafmt can parse: the literal closes over `this`, and
    * [[guarded]] is where that is asserted away.
    */
  private def arms: PartialFunction[List[String], Int] @retainsCap = {
    val bare = schemaArms

    {
      case "db" :: Nil                            => println(dbHelp); 0
      case "db" :: "help" :: _                    => println(dbHelp); 0
      case "db" :: rest if bare.isDefinedAt(rest) => bare(rest)
      case "db" :: rest                           =>
        fail(rest, s"unknown db command: ${rest.mkString(" ")}. Run `db help` for the list.")
        2
      case rest if bare.isDefinedAt(rest) => bare(rest)
    }
  }

  private def schemaArms: PartialFunction[List[String], Int] @retainsCap =
    diffArms.orElse(wholeArms)

  private def diffArms: PartialFunction[List[String], Int] @retainsCap = {
    val model = schema
    val live  = databaseSchema
    val dir   = dbDir

    {
      case "status" :: flags  => statusCommand(flags, model, live)
      case "sync" :: flags    => syncCommand(flags, model, live)
      case "freeze" :: rest   => freezeCommand(rest, model, dir)
      case "migrate" :: flags => migrateCommand(flags, model, live, dir)
    }
  }

  private def wholeArms: PartialFunction[List[String], Int] @retainsCap = {
    val model = schema
    val live  = databaseSchema

    {
      case "reset" :: flags =>
        val result = withDatabase(transact { Commands.reset(model, live) })
        emit(flags)(RenderJson.reset(result), "reset ✓")
        0

      case "drop" :: flags =>
        val result = withDatabase(transact { Commands.drop(live) })
        emit(flags)(RenderJson.drop(result), "dropped ✓")
        0

      case "dump" :: flags =>
        emit(flags)(RenderJson.dump(model.snapshot), Commands.dump(model))
        0

      case "ddl" :: flags => ddlCommand(flags, model)
    }
  }

  private def statusCommand(flags: List[String], model: Schema, live: String): Int = {
    val result = withDatabase(read { Commands.status(model, live) })
    emit(flags)(RenderJson.status(result), Render.status(result))
    if (result.inSync) 0 else 1
  }

  private def syncCommand(flags: List[String], model: Schema, live: String): Int = {
    val apply  = flags.contains("--apply")
    val force  = flags.contains("--force")
    val result = withDatabase(transact { Commands.sync(model, apply, force, live) })
    emit(flags)(
      RenderJson.sync(result, applyRequested = apply),
      Render.sync(result, applyRequested = apply)
    )
    if (apply && !result.applied && result.changes.nonEmpty) 1 else 0
  }

  private def freezeCommand(rest: List[String], model: Schema, dir: Path): Int = {
    val name = rest.filterNot(_.startsWith("--")).mkString(" ")
    if (name.isEmpty) throw SchemaError("freeze needs a name: eezo db freeze add isbn to book")
    val result = Commands.freeze(model, name, freezePolicy(rest), dir)
    emit(rest)(RenderJson.freeze(result), Render.freeze(result))
    0
  }

  private def migrateCommand(flags: List[String], model: Schema, live: String, dir: Path): Int = {
    val apply  = flags.contains("--apply")
    val result =
      if (Commands.nothingToMigrate(model, dir)) MigrateResult.Unopened
      else withDatabase(transact { Commands.migrate(model, apply, dir, live) })
    emit(flags)(RenderJson.migrate(result), Render.migrate(result))
    if (result.failed) 1 else 0
  }

  private def ddlCommand(flags: List[String], model: Schema): Int = {
    val statements = Commands.ddl(model)
    if (json(flags)) println(RenderJson.ddl(statements))
    else statements.foreach(s => println(s + ";"))
    0
  }

  /** The namespace's rows, spelled as `db help` prints them; [[usage]] prefixes each with `db` for
    * the application's own table.
    */
  private val schemaUsage: List[Usage] = List(
    Usage("status", "code vs live database"),
    Usage("sync [--apply] [--force]", "apply the code/db diff directly (dev only)"),
    Usage("freeze <name>", "write a migration from schema.json -> code"),
    Usage("migrate [--apply]", "apply pending migrations, then verify"),
    Usage("reset", "drop everything and recreate from the model"),
    Usage("drop", "drop everything"),
    Usage("dump", "print the derived snapshot"),
    Usage("ddl", "print full DDL")
  )

  private val schemaNotes: List[String] = List(
    "db freeze takes --accept-all / --skip-destructive in place of the prompt",
    "(bare --json implies --skip-destructive)"
  )

  /** What `db` and `db help` print: the namespace's own table and its notes. */
  private def dbHelp: String =
    (("eezo db <command>" :: usageTable(schemaUsage)) ++ ("" :: schemaNotes)).mkString("\n")

  override protected def usage: List[Usage] =
    schemaUsage.map(row => row.copy(command = s"db ${row.command}")) ++ super.usage

  override protected def notes: List[String] = schemaNotes ++ super.notes

  /** [[arms]], and the rest of the chain after them, behind the `SchemaError` catch. The catch is
    * here and not in `core`, which cannot see the type; the http layer has nothing that throws it,
    * but the program does run under this layer's `Database` and may, so the catch covers
    * `super.commands` too rather than this layer's arms alone. Exit 1, through `Dispatch.fail` so
    * the line is JSON under `--json`.
    *
    * The type is inferred and then asserted pure at the `commands` site, deliberately.
    * `Dispatch.commands` is typed in `core`, outside capture checking, so there it reads as a pure
    * function, while this object closes over `this`, which the checker counts as a capability
    * (DESIGN §8.8, research/capture-checking.md §3). The assertion holds because the application
    * carries no capability: `DbInit`'s hook is a `->`, and every other member is a value.
    */
  private def guarded = new PartialFunction[List[String], Int] {
    private def chain = arms orElse DbApp.super.commands

    def isDefinedAt(args: List[String]): Boolean = chain.isDefinedAt(args)

    def apply(args: List[String]): Int =
      try chain(args)
      catch {
        case e: SchemaError =>
          fail(args, e.getMessage)
          1
      }
  }

  /** How `freeze` decides without a terminal. `--accept-all` and `--skip-destructive` are the two
    * canned policies an agent or a script names explicitly; bare `--json` implies
    * `--skip-destructive`, because a machine caller must never hang on a prompt and skip is the
    * choice that loses nothing.
    */
  private def freezePolicy(flags: List[String]): Change => Decision =
    if (flags.contains("--accept-all")) _ => Decision.Accept
    else if (flags.contains("--skip-destructive") || json(flags))
      change => if (change.destructive) Decision.Skip else Decision.Accept
    else decide

  /** The interactive freeze policy: safe changes pass, destructive ones prompt. An agent or a
    * script gets its own policy through flags; the mechanism (`Commands.freeze`'s `decide`) is the
    * same either way.
    */
  private def decide(change: Change): Decision =
    if (!change.destructive) Decision.Accept
    else {
      println(s"\n  ⚠ ${change.describe}")
      print("    [d] drop (data lost)   [k] keep, skip\n  > ")
      if (StdIn.readLine().trim.toLowerCase == "k") Decision.Skip else Decision.Accept
    }
}
