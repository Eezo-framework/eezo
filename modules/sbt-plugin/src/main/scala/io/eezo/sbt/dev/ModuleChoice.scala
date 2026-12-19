package io.eezo.sbt
package dev

/** Select the only plugin project from the aggregate, never from a different project. */
private[sbt] object ModuleChoice {
  def forConsole(
      currentId: String,
      rootId: String,
      eezo: Seq[String]
  ): Either[Seq[String], String] =
    if (currentId == rootId && eezo.size == 1) Right(eezo.head)
    else Left(eezo)
}
