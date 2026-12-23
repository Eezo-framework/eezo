package sbt.internal.eezo

import sbt.State
import sbt.internal.util.AttributeKey
import sbt.internal.util.Terminal
import sbt.util.LoggerContext

/** The access of the dev console to the terminal of sbt, to its task progress and to its global
  * logger. Take the terminal from [[current]]. Run the tasks of the console on a state from
  * [[withoutProgress]], inside [[withQuietGlobalLog]].
  */
object TerminalAccess {

  /** The terminal of the channel running the current command: the console, or a network client such
    * as a thin client, whose terminal is what the user is looking at.
    */
  def current: Terminal = Terminal.get

  /** Whether the current command's terminal is sbt's own console, as opposed to a client's relayed
    * over a socket. `Terminal.get` is a proxy for whichever channel runs the command, and the
    * console's streams are the one object each, so identity is the test.
    */
  def isConsole: Boolean = Terminal.get.outputStream eq Terminal.console.outputStream

  /** `f` with the terminal's input in raw mode: no line buffering, no echo, no `^C` to signal
    * translation once [[withoutSignals]] has run as well.
    */
  def withRawInput[T](terminal: Terminal)(f: => T): T = terminal.withRawInput(f)

  /** The terminal's attribute flags as sbt reads them: `iflag`, `oflag`, `cflag`, `lflag` and
    * `cchars`, each a space separated list of lowercase names.
    */
  def attributes(terminal: Terminal): Map[String, String] = terminal.getAttributes

  def setAttributes(terminal: Terminal, attributes: Map[String, String]): Unit =
    terminal.setAttributes(attributes)

  /** `f` with `isig` cleared from the local flags, restored afterwards whatever `f` does. sbt's raw
    * mode leaves it set, so that `^C` still cancels a running task; the console wants `^C` as a key
    * it answers itself, which is byte 3 on a terminal with `isig` off.
    */
  def withoutSignals[T](terminal: Terminal)(f: => T): T = {
    val before  = attributes(terminal)
    val lflag   = before.getOrElse("lflag", "")
    val cleared = lflag.split(" ").filterNot(_ == "isig").mkString(" ")
    try {
      setAttributes(terminal, before.updated("lflag", cleared))
      f
    } finally setAttributes(terminal, before)
  }

  /** `state` without sbt's super shell: the task progress object sbt made at boot when the property
    * allowed it, which the task engine finds under a state attribute and lets redraw its
    * `| => project / task 1s` lines under whatever else is on the screen. Each redraw is a newline
    * and a few erase sequences, and under the console, with the cursor parked on the last cell,
    * every newline scrolls the whole frame up a row. The `useSuperShell` setting is read once at
    * boot to make the object, so a session setting is too late; removing the attributes from the
    * state the console runs its tasks under is not. Two attributes: the object itself, and the per
    * command copy sbt's main loop stores while a command runs, which is where the engine looks
    * first.
    */
  def withoutProgress(state: State): State =
    progressKeys(state.attributes.keys).foldLeft(state)((without, key) => without.remove(key))

  /** `f` with `state` under a global logger that writes nowhere: what sbt logs outside the streams
    * of a task, the errors of a failed compile that it repeats from its cache for one, reaches
    * neither the terminal nor sbt's global log file. Run in `f` every task whose output must not
    * reach the terminal, and wait there for each thread that runs one. Go on with `state`
    * afterwards, and not with a state that `f` was given or made, which stays silent.
    */
  def withQuietGlobalLog[T](state: State)(f: State => T): T = {
    val quiet = LoggerContext.globalContext.logger(QuietLogger, None, None)
    try f(state.copy(globalLogging = state.globalLogging.copy(full = quiet)))
    finally LoggerContext.globalContext.remove(QuietLogger)
  }

  private val QuietLogger = "eezo-dev-quiet"

  val ProgressLabels: Set[String] = Set("activeTaskProgress", "currentCommandProgress")

  def progressKeys(keys: Iterable[AttributeKey[?]]): Iterable[AttributeKey[?]] =
    keys.filter(key => ProgressLabels(key.label))
}
