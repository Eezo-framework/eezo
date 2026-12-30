package io.eezo.core.support

import java.util.concurrent.{Callable, CountDownLatch, Executors, TimeUnit}

import io.eezo.core.{Id, Store, Version}

trait VersionedStoreContract[A, V] { self: munit.FunSuite =>
  def emptyVersionedWorld(): (Store[A], V => Store[A])
  def versionedRow(id: Id[A], owner: V, version: Version, label: String): A
  def versionedOwner: V
  def versionedOther: V

  test("a versioned store updates once and refuses the stale version") {
    val (store, _) = emptyVersionedWorld()
    val id         = Id.gen[A]()
    val original   = versionedRow(id, versionedOwner, Version.initial, "original")
    val updated    = versionedRow(id, versionedOwner, Version.initial, "updated")
    store.insert(id, original)
    assert(store.update(id, updated))
    val latest = versionedRow(id, versionedOwner, Version(2), "updated")
    assertEquals(store.find(id), Some(latest))
    assert(!store.update(id, original))
    assertEquals(store.find(id), Some(latest))
    assert(!store.update(Id.gen[A](), updated))
  }

  test("a versioned owned store refuses a foreign row and an owner's stale update") {
    val (store, by) = emptyVersionedWorld()
    val id          = Id.gen[A]()
    val original    = versionedRow(id, versionedOwner, Version.initial, "original")
    store.insert(id, original)
    assert(
      !by(versionedOther).update(
        id,
        versionedRow(id, versionedOther, Version.initial, "foreign")
      )
    )
    assertEquals(store.find(id), Some(original))
    assert(
      by(versionedOwner).update(
        id,
        versionedRow(id, versionedOwner, Version.initial, "updated")
      )
    )
    val latest = versionedRow(id, versionedOwner, Version(2), "updated")
    assertEquals(store.find(id), Some(latest))
    assert(
      !by(versionedOther).update(
        id,
        versionedRow(id, versionedOther, Version(2), "foreign")
      )
    )
    assertEquals(store.find(id), Some(latest))
    assert(!by(versionedOwner).update(id, original))
    assertEquals(store.find(id), Some(latest))
    assert(!by(versionedOwner).update(Id.gen[A](), latest))
  }

  test("two concurrent updates with the same version have one winner") {
    val (store, _) = emptyVersionedWorld()
    val id         = Id.gen[A]()
    store.insert(id, versionedRow(id, versionedOwner, Version.initial, "original"))
    val ready = new CountDownLatch(2)
    val start = new CountDownLatch(1)
    val pool  = Executors.newFixedThreadPool(2)
    try {
      def write(label: String) = pool.submit(new Callable[Boolean] {
        def call(): Boolean = {
          ready.countDown()
          start.await()
          store.update(id, versionedRow(id, versionedOwner, Version.initial, label))
        }
      })
      val first  = write("first")
      val second = write("second")
      assert(ready.await(1, TimeUnit.SECONDS))
      start.countDown()
      val answers = Seq(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS))
      assertEquals(answers.count(identity), 1)
      val winner = if (answers.head) "first" else "second"
      assertEquals(store.find(id), Some(versionedRow(id, versionedOwner, Version(2), winner)))
    } finally {
      pool.shutdownNow()
      pool.awaitTermination(15, TimeUnit.SECONDS): Unit
    }
  }
}
