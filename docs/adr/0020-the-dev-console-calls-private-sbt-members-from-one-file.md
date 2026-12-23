# The dev console calls the `private[sbt]` members of sbt from one file

**Status:** accepted

The dev console of `sbt-eezo` needs members of sbt that sbt marks `private[sbt]`, among them members of its terminal and of its logger context. Scala admits these calls only from a package under `sbt`. The bytecode of the members is public in sbt 2.1, and a plugin classloader seals no packages, so the calls also work at runtime.

## Decision

The calls to the `private[sbt]` members that the dev console needs are in one file of the plugin, `TerminalAccess.scala`, in the package `sbt.internal.eezo`. The other files of the plugin stay in `io.eezo.sbt` and reach these members through `TerminalAccess`.

## Considered options

**A jline terminal of our own.** Rejected. sbt owns the system terminal and the thread that pumps its input. A second `TerminalBuilder.terminal()` in the same JVM races that thread for each byte. The `~` watch of sbt reads its keys through the `Terminal` of sbt, and that reader cooperates with the shell of sbt when the console starts from inside it.

**A `private[sbt]` object.** Rejected. This qualifier admits the root package `sbt` and refuses `io.eezo.sbt`, the package of each caller.

## Consequences

When an sbt release renames one of these members, one file of the plugin breaks. A new `private[sbt]` member that the console needs goes into the same file.

`TerminalAccess` is public. Nothing outside the jar of the plugin has a reason to use it.
