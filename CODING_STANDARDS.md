# Coding standards

Read at review, not while writing: a reviewer holds the diff against these rules and a finding
names the rule it breaks. A review is done when every check below has run on the diff. Each rule
came from a defect that reached a pull request twice or more; the evidence line under it says
where. `CLAUDE.md` carries the rules a writer needs before the first line, among them the
vocabulary of `CONTEXT.md`, and `docs/adr` binds the design. This file is the rest.

## Stale prose

A behaviour change leaves no stale sentence behind it: the scaladoc of the changed public
member, the docs page that names the feature, and the body of the pull request all describe the
new behaviour. An inline comment is not in this list, because the rule Comments below leaves
none to keep true.

Check: for each changed behaviour, open those three places and find each one rewritten or
confirmed still true.

Evidence: both comments on PR 391, the drift docs and the body on PR 382, sbt-plugin.md against
the new digest on PR 397.

## Comments

The code says what it does and why, with its names, its types and its tests. A comment is
allowed in one place only: scaladoc on a member of the public API, in main code. A protected
member of a public type that is not final is public API, because a user who extends the type
sees it. Everything else is refused: a line comment, a block comment, scaladoc on a private or
local member, and every comment in a test source, scaladoc included, because a test has no
public API. A comment that turns a check off, such as a Scalafix suppression, is a comment and
is refused.

Public scaladoc tells a user how to use the member. It does not tell the history of the code,
a rejected alternative or the reason for a design decision: that text is a comment in a
permitted place, and it moves as any other comment does.

A reason that a comment used to carry moves to a place that can be checked, and there are two
such places: a test and an ADR. A rule the code must keep becomes a test whose name states it. A constraint of a
third party, the JDK, sbt, a driver or a library, becomes a test in our suite that pins the
behaviour of that third party, so the test goes red on the day the constraint is gone; a name
that states the constraint is welcome and is not enough alone. A design decision or a rejected
alternative that binds the code becomes an ADR. A better name is welcome at any time, and is never
the only home of a reason. A reason that fits neither place is deleted.

These are not places for a reason: the body of a commit, because a squash merge rewrites it; a
comment in a build file, a script or a workflow; a string literal; a name that is a sentence.

A comment that justifies a workaround is a finding against the workaround, not against the
missing comment. A section marker is deleted. When the marker divided two different things, the
file is split; a flat list of one kind, such as the names of the tags, stays one file.

An ADR that points at a scaladoc keeps a true pointer: the change that removes or rewrites the
scaladoc updates the ADR in the same diff.

Check: for each comment the diff adds outside public scaladoc, refuse it. For each comment the
diff removes, name where its reason went: a test, an ADR, or state that it repeated the code or
was deleted. A removed comment with no such answer is a finding. For each public scaladoc the
diff touches, read it as a user of the member and refuse history and rationale.

Evidence: decided on 2026-11-23, when `dev` held 535 comment lines in the main sources of the
modules, most of them paragraphs that state a design decision or a rule that no test pins. The
two places and the four refused places come from the pilot on 2026-11-24: about 13 decisions
went to commit bodies and two reasons to comments of `build.sbt` on PRs 428, 429 and 431, and
the scaladoc of the protected members of `Dispatch` was removed on PR 431.

## Every documented row has a pin

Every row of a reference table, an event, a flag, a field, a message, is produced by code that a
suite drives, and the suite is its pin: delete the producing line and the suite goes red. A test
that feeds a hand built value into the consumer pins the consumer.

Check: delete the producing line, run the module suite, and see it go red. Name the suite and the
test, or ask for one.

Evidence: `stopped` and `BuildStarted` documented and never emitted, `inSync` promised and absent,
and the `stopped` fix pinned only by a hand built event, all PR 382. `install` never called by a
suite, issue 394.

## Names

A name, for this rule, is a type, a member, a CLI flag, a JSON key or a docs heading. When the
code needs a word the glossary lacks, the same diff adds the entry to `CONTEXT.md`.

Check: list the names the diff introduces and look each one up in `CONTEXT.md`, under the
vocabulary rule of `CLAUDE.md`.

Evidence: `Settings` and `secret` on issue 394, `--no-tui` and the `Action` trait on PR 382.

## Locale

Formatting and case mapping go through `Locale.ROOT`: `String.format(Locale.ROOT, ...)` in place
of the `f` interpolator for decimals, `toUpperCase(Locale.ROOT)` for identifiers. A test that
sets the default locale runs in a project whose tests are forked or serialised, and restores the
default in a `finally`.

Check: grep the diff for `f"`, `.format(`, `toUpperCase`, `toLowerCase` and `Locale.setDefault`,
and for each hit find the locale named or the project's test settings serialising.

Evidence: `0,4s` on an Italian machine and the localised JUL level name, PR 382; two suites racing
on the default locale in the plugin, which inherits no `commonSettings`.

## Code that reads a format enumerates its grammar

When the code reads an external format, HOCON, JSON, a line protocol, a CLI argument list, the
suite walks the format's constructs one by one. For HOCON that list is: a delayed merge, a
reference inside the file, `null`, a list or an object where a value was expected, a quoted key
that holds a dot, an include, a concatenation, and a resolution failure after a successful parse.

Check: name the constructs of the format and find a test per construct, or name the one missing.

Evidence: nineteen findings on issue 394, all in this class, eight of which escaped five review
rounds and were found by a later reviewer.

## Sibling handlers treat queued work alike

When one handler of an event family resumes queued work, every sibling does. Queued work is
data, the paths or the request that were queued.

Check: for each handler the diff touches, read its siblings in the same `match` and find the
same clearing or resuming of the queue.

Evidence: `BuildError` dropped the save its two siblings honoured, and `dirty` lost the paths,
PR 382.

## Child processes and streams

A child's stdout and stderr are each drained on their own thread. `waitFor` with a timeout comes
first, `destroyForcibly` on timeout, then the drains are joined with a bound. A loop that writes
to a `PrintStream` checks `checkError()` after each write and stops when it is true, since
`System.out` swallows a broken pipe. State that a reader on another thread consults is parsed per
stream, one holder for stdout and one for stderr.

Check: for each `ProcessBuilder` and each loop over a `PrintStream` in the diff, find the drain
threads, the ordering and the `checkError()` call.

Evidence: a hung schema command never timed out, `eezoDev --json | head` left the app on its
port, and one held header shared by two pumps, PR 382.

## Exception plumbing

`addSuppressed` is guarded by `r ne e`, because the JDK refuses self suppression and the refusal
replaces the failure the caller needed. A cleanup failure still surfaces when the primary
throwable was built with suppression disabled, as `scala.util.boundary.Break` is: after
`addSuppressed`, confirm it landed, or rethrow the cleanup failure.

Check: for each `addSuppressed` in the diff, find the guard and the test with one shared instance
for both throws.

Evidence: both regressions on PR 391, the second shared by `Scopes.Attempt`.

## Messages

A message a user reads lives in one function, and a suite asserts it whole.

Check: grep the diff for string literals shown to a user and find the test that asserts each
whole line.

Evidence: two unasserted refusal messages, PR 382.

## Shell guards

A shell guard already written in `bin` is reused rather than rewritten: `[ ! -e ] && [ ! -L ]`
for a path that may be a dangling symlink, and a `sed` over a version pin skips comment lines or
takes the last match.

Check: grep the diff for `sed` and `[ ! -e` under `bin`, and find the existing guard beside each.

Evidence: the dangling symlink guard and the commented version line, PR 382.
