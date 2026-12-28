package io.eezo.http

import java.util.concurrent.atomic.AtomicBoolean

private[http] final class ClientIpWarning(write: String => Unit = ClientIpWarning.log) {

  private val written = new AtomicBoolean(false)

  def observe(headers: Map[String, Seq[String]], declared: Option[String]): Unit =
    if (
      !written.get && fallsBackBehindProxy(headers, declared) && written.compareAndSet(false, true)
    ) write(ClientIpWarning.text(declared))

  private def fallsBackBehindProxy(
      headers: Map[String, Seq[String]],
      declared: Option[String]
  ): Boolean =
    Request.headerValues(headers, "X-Forwarded-For").nonEmpty &&
      SourceIps.clientIn(headers, declared).isEmpty
}

private[http] object ClientIpWarning {

  private val logger = System.getLogger("io.eezo.http")

  private def log(text: String): Unit = logger.log(System.Logger.Level.WARNING, text)

  val ofTheProcess: ClientIpWarning = new ClientIpWarning()

  def text(declared: Option[String]): String = {
    val reason = declared match {
      case None       => ": if a proxy is in front of this application, "
      case Some(name) =>
        s", because it had no single valid address in the declared header $name: "
    }
    s"a request with an X-Forwarded-For header took the Peer IP as its Client IP$reason" +
      s"set ${ClientIpHeader.EnvVar} to the header in which the proxy writes the address of the " +
      "client as one value"
  }
}
