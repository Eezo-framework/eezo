# Architecture decision records

One file per decision, `NNNN-slug.md`, with the number taken in the order the decisions were
recorded. A number is claimed on the branch that drafts the record and is not visible elsewhere
until that branch merges, so take the next one from `bin/adr-next`, which counts the records on
every remote branch as well as the local ones.

A new record adds its line to this list:

- 0001: [eezo's error exceptions live in `modules/http` and carry no HTTP status](0001-http-errors-live-in-http-and-carry-no-status.md)
- 0002: [`sbt-eezo` is cross built for sbt 1 and sbt 2 from one source](0002-sbt-eezo-is-cross-built-for-sbt-1-and-sbt-2.md)
- 0003: [Skeleton one landed the http surface its later tickets had already decided](0003-skeleton-one-landed-the-http-surface-later-tickets-had-already-decided.md)
- 0004: [An emitted URL is a value, and a plain `String` means absolute](0004-an-emitted-url-is-a-value-and-a-string-is-absolute.md)
- 0005: [The entry traits landed five things their decision tickets had settled otherwise](0005-the-entry-traits-landed-five-things-their-decision-tickets-had-settled-otherwise.md)
- 0006: [A failure travels to the nearest boundary that owns it](0006-a-failure-travels-to-the-nearest-boundary-that-owns-it.md)
- 0007: [derives Api touched Ownership and the guard, which its ticket said were untouched](0007-derives-api-touched-ownership-and-the-guard-the-ticket-said-were-untouched.md)
- 0008: [The stylesheet is built by the build](0008-the-stylesheet-is-built-by-the-build.md)
- 0009: [ConfigApp answers `Nil` ahead of Dispatch](0009-configapp-answers-nil-ahead-of-dispatch.md)
- 0010: [An Instant field reads and shows in UTC](0010-an-instant-field-reads-and-shows-in-utc.md)
- 0011: [eezo-upickle derives a ReadWriter only for a case class and reaches through a container to it](0011-eezo-upickle-derives-a-readwriter-only-for-a-case-class.md)
- 0012: [Core holds what two modules would write twice](0012-core-holds-what-two-modules-would-write-twice.md)
- 0013: [A tag gives an element the children the browser parses](0013-a-tag-gives-an-element-the-children-the-browser-parses.md)
- 0014: [Store is the five operations the derived routes use](0014-store-is-the-five-operations-the-derived-routes-use.md)
- 0015: [One escape for text and attribute values](0015-one-escape-for-text-and-attribute-values.md)
- 0016: [A tag takes a union of argument types, not a Modifier trait](0016-a-tag-takes-a-union-of-argument-types-not-a-modifier-trait.md)
- 0017: [eezo-upickle reads a body in two passes over its bytes](0017-eezo-upickle-reads-a-body-in-two-passes-over-its-bytes.md)
- 0018: [`sbt-eezo` is built for sbt 2 alone](0018-sbt-eezo-is-built-for-sbt-2-alone.md)
- 0019: [The request boundary answers a browser with a page and a program with a problem document](0019-the-request-boundary-answers-a-browser-with-a-page-and-a-program-with-a-problem-document.md)
- 0020: [The dev console calls the `private[sbt]` members of sbt from one file](0020-the-dev-console-calls-private-sbt-members-from-one-file.md)
- 0021: [The guard limits failed logins in the memory of the process](0021-the-guard-limits-failed-logins-in-the-memory-of-the-process.md)
