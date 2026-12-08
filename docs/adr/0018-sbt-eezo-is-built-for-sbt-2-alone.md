# `sbt-eezo` is built for sbt 2 alone

**Status:** accepted

This ADR supersedes [ADR 0002](0002-sbt-eezo-is-cross-built-for-sbt-1-and-sbt-2.md). On 2026-12-08 the maintainers, Riccardo and Daniel, decided that eezo moves fully to sbt 2. `sbt-eezo` stops its support for sbt 1. The plugin is built one time, with Scala 3.9.0, and its floor is sbt 2.1.0. Its artifact is `sbt-eezo_sbt2_3`. The artifact `sbt-eezo_2.12_1.0` gets no new release.

ADR 0002 rejected "the sbt 2 axis alone" for two reasons: users on sbt 1 would have nothing to resolve, and sbt 1 was the sbt that eezo's own build ran. PR 374 moves eezo's three builds from sbt 1.13.1 to sbt 2.1.2. These facts were measured on the branch of that PR:

- eezo is a framework. `eezo new` creates the build of the application, so eezo chooses the sbt. The scaffold takes its sbt version from the build that eezo itself runs. Thus a new application is on sbt 2.1.2 when PR 374 lands.
- sbt 1 is not the sbt that eezo's own build runs after PR 374.
- After PR 374 the examples and the site use only the sbt 2 axis. No build loads the sbt 1 axis end to end.
- The sbt 1 floor could not be pinned. sbt 1.5.8 with Scala 2.12.14 does not start on JDK 25 or on JDK 26. It stops with `bad constant pool index`. eezo's JDK floor is 25.
- The cross build has a cost. It needs a Scala 2.12 source axis with split `scala-2.12` and `scala-3` directories, and `-Xsource:3`. It needs the cross commands `+compile`, `+testFull` and `+publishLocal` in the gate and in CI. It needs the `++` switch, which leaked session state between gate steps on sbt 2.

## Considered options

**Keep both axes.** This is the decision of ADR 0002. Rejected because no build of eezo loads the sbt 1 axis, its promised floor does not start on eezo's JDK floor, and the gate and CI pay its cost on each run.

**sbt 2 alone, with the floor at 2.0.6.** This option keeps the applications that are on sbt 2.0.x. Rejected because the [sbt 2.1.0 release notes](https://github.com/sbt/sbt/releases/tag/v2.1.0), in the section "Scala 3.9", call Scala 3.9 LTS the new baseline for plugins. A plugin built on sbt 2.1 does not load on sbt 2.0.x. The scaffold already creates applications on sbt 2.1.x, so no new application starts on sbt 2.0.

## Consequences

An application on sbt 1 must move its own build to sbt 2.1 or later when it takes the next eezo release. The two moves are one change, and `eezo upgrade` does it. For a scaffolded application, the change to the build is the `sbt.version` line in `project/build.properties`. An application that has other sbt plugins needs the sbt 2 versions of those plugins. An application on sbt 2.0.x must move to sbt 2.1. eezo 0.4.2 continues to work on sbt 1, and its plugin loads on sbt 2.0.6 or newer, but `eezo build` and `eezo deploy` of eezo 0.4.2 do not work on sbt 2. The steps are in [the sbt plugin reference](../reference/sbt-plugin.md).

A user on sbt 2 gets three behaviours of sbt 2. The `sbt` command is a thin client that leaves a server running unless `--server` is passed, and eezo's command line passes it. `test` reports an unchanged suite as cached, and `testFull` runs every suite. Build output moves under `target/out/jvm/scala-<version>/<project name>/`. The stage directory stays at `target/eezo/stage`, and `clean` empties it.

The plugin has one Scala version and one source tree, so the gate and CI run no cross commands and no `++` switch.
