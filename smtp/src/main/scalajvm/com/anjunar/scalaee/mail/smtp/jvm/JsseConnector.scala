package com.anjunar.scalaee.mail.smtp.jvm

import com.anjunar.scalaee.mail.smtp.{Connection, Connector, SmtpException, SmtpFailure, Timeouts, TlsInfo}

import java.io.{IOException, InputStream, OutputStream}
import java.net.{Inet6Address, InetAddress, InetSocketAddress, Socket, SocketTimeoutException, UnknownHostException}
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.util.concurrent.{ScheduledThreadPoolExecutor, ThreadFactory, TimeUnit}
import javax.net.ssl.{SSLContext, SSLException, SSLHandshakeException, SSLSocket}

/** The connector of the JVM (docs/ARCHITECTURE.md 7.3): the JDK's sockets and TLS.
  *
  *   - `sslContext`: the trust store and keys; by default the JDK's (its `cacerts`). TLS 1.3 and 1.2 only; the host
  *     name is checked against the certificate as for HTTPS (RFC 6125, RFC 8314 5.5).
  *   - `allowAddress`: which addresses the host may resolve to. The host is resolved once, every address is checked,
  *     and the connection goes to a checked address, so that a name cannot resolve to an allowed address for the
  *     check and to another one for the connection (DNS rebinding, 7.3). One refused address refuses the host.
  *   - `resolve`: the resolver; by default `InetAddress.getAllByName`.
  *
  * Reads wait with the socket's time-out set to what is left of the reply's; writes are watched by one daemon thread,
  * which closes a socket whose write has made no progress within the write time-out (8.3).
  */
final class JsseConnector(
    sslContext: SSLContext = SSLContext.getDefault,
    allowAddress: InetAddress => Boolean = _ => true,
    resolve: String => Seq[InetAddress] = host => InetAddress.getAllByName(host).toSeq
) extends Connector:

  def connect(host: String, port: Int, implicitTls: Boolean, timeouts: Timeouts): Connection =
    val addresses =
      try resolve(host)
      catch
        case e: UnknownHostException => throw SmtpException(SmtpFailure.Unreachable(s"unknown host $host"))
        case e: SecurityException    => throw SmtpException(SmtpFailure.Unreachable(s"$host: ${e.getMessage}"))
    if addresses.isEmpty then throw SmtpException(SmtpFailure.Unreachable(s"$host resolves to no address"))
    addresses.find(a => !allowAddress(a)).foreach { a =>
      throw SmtpException(SmtpFailure.Unreachable(s"$host resolves to ${a.getHostAddress}, which is not allowed"))
    }
    val errors = Vector.newBuilder[String]
    var socket: Socket = null
    val it = addresses.iterator
    while socket == null && it.hasNext do
      val address = it.next()
      val s       = Socket()
      try
        s.connect(InetSocketAddress(address, port), timeouts.connect)
        s.setTcpNoDelay(true)
        socket = s
      catch
        case e: SocketTimeoutException =>
          close(s)
          errors += s"${address.getHostAddress}: no connection within ${timeouts.connect} ms"
        case e: IOException =>
          close(s)
          errors += s"${address.getHostAddress}: ${e.getMessage}"
    if socket == null then
      val all = errors.result()
      if all.forall(_.contains("no connection within")) then throw SmtpException(SmtpFailure.Timeout("connect"))
      throw SmtpException(SmtpFailure.Unreachable(s"$host:$port: ${all.mkString("; ")}"))
    val connection = JsseConnection(socket, host, port, sslContext)
    if implicitTls then
      try connection.startTls(timeouts.read)
      catch
        case e: Throwable =>
          connection.close()
          throw e
    connection

  private def close(s: Socket): Unit =
    try s.close()
    catch case _: IOException => ()

private[jvm] object Jsse:
  /** The write watchdog: one daemon thread for every connection of the JVM. */
  val watchdog: ScheduledThreadPoolExecutor =
    val e = ScheduledThreadPoolExecutor(1, new ThreadFactory:
      def newThread(r: Runnable): Thread =
        val t = Thread(r, "scala-ee-mail-smtp-write-watchdog")
        t.setDaemon(true)
        t
    )
    e.setRemoveOnCancelPolicy(true)
    e

  def isTrustFailure(e: Throwable): Boolean =
    Iterator.iterate(e)(_.getCause).takeWhile(_ != null).exists { c =>
      c.isInstanceOf[CertificateException] || String.valueOf(c.getMessage).contains("No subject alternative") ||
      String.valueOf(c.getMessage).contains("PKIX path")
    }

private final class JsseConnection(plain: Socket, host: String, port: Int, sslContext: SSLContext) extends Connection:
  private var socket: Socket        = plain
  private var in: InputStream       = plain.getInputStream
  private var out: OutputStream     = plain.getOutputStream
  private var info: Option[TlsInfo] = None
  @volatile private var timedOut    = false

  def read(buffer: Array[Byte], offset: Int, length: Int, timeoutMillis: Int): Int =
    try
      socket.setSoTimeout(math.max(1, timeoutMillis))
      in.read(buffer, offset, length)
    catch
      case _: SocketTimeoutException => throw SmtpException(SmtpFailure.Timeout(""))
      case e: SSLException           => throw SmtpException(SmtpFailure.ConnectionLost("", s"TLS: ${e.getMessage}"))
      case e: IOException            => throw SmtpException(SmtpFailure.ConnectionLost("", s"${e.getClass.getSimpleName}: ${e.getMessage}"))

  def write(buffer: Array[Byte], offset: Int, length: Int, timeoutMillis: Int): Unit =
    // The TCP socket under TLS: closing the TLS socket would try to send close_notify while the write holds its lock.
    val watch = Jsse.watchdog.schedule((() => { timedOut = true; abort() }): Runnable, timeoutMillis.toLong, TimeUnit.MILLISECONDS)
    try
      out.write(buffer, offset, length)
      out.flush()
    catch
      case e: IOException =>
        if timedOut then throw SmtpException(SmtpFailure.Timeout(""))
        throw SmtpException(SmtpFailure.ConnectionLost("", s"${e.getClass.getSimpleName}: ${e.getMessage}"))
    finally watch.cancel(false)
    if timedOut then throw SmtpException(SmtpFailure.Timeout(""))

  def startTls(timeoutMillis: Int): TlsInfo =
    if info.isDefined then throw SmtpException(SmtpFailure.Protocol("TLS is already active"))
    try
      val ssl        = sslContext.getSocketFactory.createSocket(plain, host, port, true).asInstanceOf[SSLSocket]
      val parameters = ssl.getSSLParameters
      parameters.setEndpointIdentificationAlgorithm("HTTPS")
      parameters.setProtocols(Array("TLSv1.3", "TLSv1.2").filter(p => ssl.getSupportedProtocols.contains(p)))
      ssl.setSSLParameters(parameters)
      ssl.setSoTimeout(math.max(1, timeoutMillis))
      ssl.startHandshake()
      val session = ssl.getSession
      val chain   = session.getPeerCertificates.toSeq.map(_.getEncoded)
      val digest  = MessageDigest.getInstance("SHA-256").digest(chain.head)
      val tlsInfo = TlsInfo(session.getProtocol, session.getCipherSuite, chain, digest.map(b => f"${b & 0xff}%02X").mkString(":"))
      socket = ssl
      in = ssl.getInputStream
      out = ssl.getOutputStream
      info = Some(tlsInfo)
      tlsInfo
    catch
      case e: SmtpException          => throw e
      case _: SocketTimeoutException => throw SmtpException(SmtpFailure.Timeout("TLS"))
      case e: IOException =>
        throw SmtpException(SmtpFailure.Tls(String.valueOf(e.getMessage), Jsse.isTrustFailure(e)))

  def tls: Option[TlsInfo] = info

  def localAddress: Option[String] =
    Option(plain.getLocalAddress).filter(a => !a.isAnyLocalAddress).map {
      case a: Inet6Address => s"[IPv6:${a.getHostAddress.takeWhile(_ != '%')}]"
      case a               => s"[${a.getHostAddress}]"
    }

  def close(): Unit =
    try socket.close()
    catch case _: IOException => ()

  private def abort(): Unit =
    try plain.close()
    catch case _: IOException => ()
