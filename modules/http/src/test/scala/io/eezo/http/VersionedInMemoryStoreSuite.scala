package io.eezo.http

import io.eezo.core.{Id, OwnerOf, Store, Version}
import io.eezo.core.support.VersionedStoreContract

class VersionedInMemoryStoreSuite
    extends munit.FunSuite
    with VersionedStoreContract[VersionedInMemoryStoreSuite.Entry, String] {
  import VersionedInMemoryStoreSuite.Entry

  def emptyVersionedWorld(): (Store[Entry], String => Store[Entry]) = {
    val store = InMemoryStore.scopedForModel(OwnerOf[Entry, String]("owner", _.owner))
    (store, owner => store.by(owner))
  }

  def versionedRow(id: Id[Entry], owner: String, version: Version, label: String): Entry =
    Entry(id, owner, version, label)
  def versionedOwner: String = "ada"
  def versionedOther: String = "grace"
}

object VersionedInMemoryStoreSuite {
  case class Entry(id: Id[Entry], owner: String, version: Version, label: String)
}
