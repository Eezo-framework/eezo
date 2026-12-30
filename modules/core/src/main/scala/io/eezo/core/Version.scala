package io.eezo.core

/** A model with one field of this type checks its version on update. A new row starts at
  * [[Version.initial]]. A model may have at most one `Version` field.
  */
opaque type Version = Long

object Version {
  val initial: Version = 1L

  def apply(value: Long): Version = value

  extension (v: Version) {
    def value: Long   = v
    def next: Version = v + 1L
    def show: String  = v.toString
  }
}
