package io.eezo.http

import java.net.Inet6Address
import java.net.InetAddress

/** Where a request comes from, as two IP addresses. A handler reads it from `request.sourceIps`.
  *
  * `peer` is the IP address of the other end of the connection. No header changes it. Behind a
  * proxy it is the IP address of the proxy.
  *
  * `client` is the IP address that eezo takes as the client's. In a request that the server builds,
  * and in a value from [[SourceIps.direct]], it is equal to `peer`, so behind a proxy it is the
  * same for all users. Do not use it for authorization: an IP address does not say who sends the
  * request. The guard says that.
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

  /** What a request built by hand has: the loopback address of this machine, for the peer and for
    * the client.
    */
  val loopback: SourceIps = direct(InetAddress.getLoopbackAddress)
}
