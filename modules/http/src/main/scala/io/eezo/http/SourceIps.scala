package io.eezo.http

import java.net.Inet6Address
import java.net.InetAddress

/** Where a request comes from, as two IP addresses. A handler reads it from `request.sourceIps`.
  *
  * `peer` is the IP address of the other end of the connection. No header changes it. Behind a
  * proxy it is the IP address of the proxy.
  *
  * `client` is the IP address that eezo takes as the client's. It is equal to `peer`, unless the
  * environment variable `EEZO_CLIENT_IP_HEADER` names the header in which your proxy writes the
  * address of the client, and the request has exactly one IPv4 or IPv6 address there. With no such
  * variable it is, behind a proxy, the same for all users. eezo trusts that header fully, so set
  * the variable only when clients cannot reach the application without the proxy.
  *
  * Do not use `client` for authorization: an IP address does not say who sends the request. The
  * guard says that.
  */
final case class SourceIps private (peer: InetAddress, client: InetAddress) {

  private[eezo] def clientNetwork: InetAddress = client match {
    case ipv6: Inet6Address => InetAddress.getByAddress(ipv6.getAddress.take(8).padTo(16, 0.toByte))
    case ipv4               => ipv4
  }
}

object SourceIps {

  /** The source IPs of a connection whose other end is `peer`: the client is the peer. A suite uses
    * it to give an address to a request built by hand.
    */
  def direct(peer: InetAddress): SourceIps = SourceIps(peer, peer)

  /** The source IPs of a request that a proxy at `peer` sent on for `client`. A suite uses it to
    * give a request built by hand a client that is not the peer.
    */
  def behindProxy(peer: InetAddress, client: InetAddress): SourceIps = SourceIps(peer, client)

  /** What a request built by hand has: the loopback address of this machine, for the peer and for
    * the client.
    */
  val loopback: SourceIps = direct(InetAddress.getLoopbackAddress)

  private[http] def of(
      peer: InetAddress,
      headers: Map[String, Seq[String]],
      declared: Option[String]
  ): SourceIps = clientIn(headers, declared).fold(direct(peer))(behindProxy(peer, _))

  private[http] def clientIn(
      headers: Map[String, Seq[String]],
      declared: Option[String]
  ): Option[InetAddress] =
    declared.map(Request.headerValues(headers, _)) match {
      case Some(Seq(only)) => literal(only)
      case _               => None
    }

  private def literal(value: String): Option[InetAddress] =
    try Some(InetAddress.ofLiteral(value))
    catch { case _: IllegalArgumentException => None }
}
