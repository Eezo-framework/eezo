package io.eezo.core

/** A row's optimistic concurrency version, incremented on every update.
  *
  * It lives in `core` because both `db` and `http` need it and neither sees the other: `db` stores
  * it as a `bigint` and checks it on `update`, while `http` carries it across forms, API payloads,
  * and ETags.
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
