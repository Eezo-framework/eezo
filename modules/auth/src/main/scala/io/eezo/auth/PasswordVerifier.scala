package io.eezo.auth

import java.util.concurrent.{CompletableFuture, CompletionException, Executors}

private[auth] final class PasswordVerifier(
    val threads: Int,
    check: (Option[Password], Password.Plain) => Boolean
) {

  private val pool = Executors.newFixedThreadPool(
    threads,
    Thread
      .ofPlatform()
      .daemon()
      .name("eezo-password-", 0)
      .inheritInheritableThreadLocals(false)
      .factory()
  )

  def matches(stored: Option[Password], plain: Password.Plain): Boolean =
    try CompletableFuture.supplyAsync(() => check(stored, plain), pool).join()
    catch { case wrapped: CompletionException => throw wrapped.getCause }
}

private[auth] object PasswordVerifier {

  val process: PasswordVerifier =
    new PasswordVerifier(threadsFor(Runtime.getRuntime.availableProcessors()), Password.matches)

  def threadsFor(cores: Int): Int = math.max(1, math.min(cores - 1, 8))
}
