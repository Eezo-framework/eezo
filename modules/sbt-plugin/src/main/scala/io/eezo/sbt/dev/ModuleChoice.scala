package io.eezo.sbt
package dev

private[sbt] object ModuleChoice {
  def forConsole(
      currentId: String,
      rootId: String,
      eezo: Seq[String]
  ): Either[Seq[String], String] =
    if (currentId == rootId && eezo.size == 1) Right(eezo.head)
    else Left(eezo)
}
