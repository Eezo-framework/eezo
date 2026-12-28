package io.eezo.auth

import java.net.InetAddress
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, FutureTask, TimeUnit}
import java.util.logging.{Handler, Level, LogRecord, Logger}

import scala.jdk.CollectionConverters.*

import io.eezo.http.SourceIps

trait LoginThrottleFixtures extends munit.FunSuite {

  private val logger     = Logger.getLogger("io.eezo.auth")
  private val propagates = logger.getUseParentHandlers

  override def beforeAll(): Unit = logger.setUseParentHandlers(false)

  override def afterAll(): Unit = logger.setUseParentHandlers(propagates)

  protected def from(address: String): SourceIps = SourceIps.direct(InetAddress.getByName(address))

  protected final class Time(start: Long = 0) {
    private val nanos                     = new AtomicLong(start)
    def now(): Long                       = nanos.get
    def advance(duration: Duration): Unit = { val _ = nanos.addAndGet(duration.toNanos) }
  }

  protected def onVirtualThread[A](body: => A): FutureTask[A] = {
    val task = new FutureTask(() => body)
    val _    = Thread.ofVirtual().start(task)
    task
  }

  protected def settled[A](task: FutureTask[A]): A = task.get(10, TimeUnit.SECONDS)

  protected def reached(latch: CountDownLatch): Unit = assert(latch.await(10, TimeUnit.SECONDS))

  protected def logged(body: => Unit): List[(Level, String)] = {
    val captured = new ConcurrentLinkedQueue[LogRecord]
    val handler  = new Handler {
      override def publish(record: LogRecord): Unit = { val _ = captured.add(record) }
      override def flush(): Unit                    = ()
      override def close(): Unit                    = ()
    }
    logger.addHandler(handler)
    try body
    finally logger.removeHandler(handler)
    captured.asScala.toList.map(record => (record.getLevel, record.getMessage))
  }
}
