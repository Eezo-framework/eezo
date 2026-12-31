package io.eezo.http

private[http] object ClientIpHeader {

  val EnvVar: String = "EEZO_CLIENT_IP_HEADER"

  def declaredIn(env: Map[String, String]): Option[String] =
    env.get(EnvVar).map(_.trim).filter(_.nonEmpty)

  def bootLine(declared: Option[String]): String = declared match {
    case None       => s"[eezo] the Client IP is the Peer IP: $EnvVar names no header"
    case Some(name) => s"[eezo] the Client IP comes from the $name header, which $EnvVar names"
  }
}
