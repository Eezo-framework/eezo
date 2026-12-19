package io.eezo.db.cli

import io.eezo.db.migrate.Resolution
import io.eezo.db.schema.Change

import java.nio.file.Path

/** What the database layer's commands return. Layer 1's whole contract is here (design/cli.md §4):
  * a command computes one of these values and never prints, so a front end can render it as text,
  * as JSON, or as a page; the machine readable requirement of `design/objective.md` is satisfied by
  * these types or nowhere. The http layer's results are its own, in `io.eezo.http.cli`.
  */

/** The model/database diff. Empty means in sync. */
final case class StatusResult(changes: List[Change]) {
  def inSync: Boolean = changes.isEmpty
}

/** The diff, what part of it blocks an unforced apply, and whether it was executed.
  *
  * `applied` is false both when apply was never requested and when it was refused over `blocked`;
  * the caller knows which flags it passed, so the distinction is the front end's to render rather
  * than a field's to carry.
  */
final case class SyncResult(changes: List[Change], blocked: List[Change], applied: Boolean)

/** The migration written, if there was drift to write. `resolutions` records what `decide` answered
  * per change, so a front end can echo what was accepted, skipped, or hand written.
  */
final case class FreezeResult(migration: Option[Path], resolutions: List[Resolution])

/** One on disk migration the ledger has not seen, as `Migrator.status` reports it. */
final case class PendingMigration(number: Int, file: String, statements: List[String])

/** The five ways `migrate` ends. `drift` is `DeployCheck`'s answer after the ledger is settled:
  * empty means the database matches the model. `Unopened` means there was nothing to migrate, no
  * migration file and no table in the model, so the database was never opened and nothing was
  * compared.
  */
enum MigrateResult {
  case Unopened
  case Tampered(problems: List[String])
  case UpToDate(drift: List[Change])
  case Pending(pending: List[PendingMigration])
  case Applied(applied: List[PendingMigration], drift: List[Change])

  /** True when the command must exit 1: the migration files were tampered with, or the database
    * does not match the model after the ledger is settled.
    */
  def failed: Boolean = this match {
    case Tampered(_)       => true
    case UpToDate(drift)   => drift.nonEmpty
    case Applied(_, drift) => drift.nonEmpty
    case _                 => false
  }
}

/** What `drop` removed, by table name. The ledger is dropped too but not listed: `Introspect` hides
  * it from every snapshot, so listing it here would name a table no other command admits exists.
  */
final case class DropResult(tables: List[String])

final case class ResetResult(dropped: List[String], ddl: List[String])
