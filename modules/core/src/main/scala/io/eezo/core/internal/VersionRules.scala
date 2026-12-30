package io.eezo.core.internal

private[eezo] object VersionRules {
  def index(indices: List[Int]): Either[String, Option[Int]] =
    if (indices.size > 1) Left("A model can have at most one `Version` field.")
    else Right(indices.headOption)
}
