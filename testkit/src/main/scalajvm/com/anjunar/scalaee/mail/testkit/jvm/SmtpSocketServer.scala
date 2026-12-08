package com.anjunar.scalaee.mail.testkit.jvm

import com.anjunar.scalaee.mail.testkit.{Action, Received, TestSmtpServer}

import java.io.{IOException, InputStream, OutputStream}
import java.net.{InetAddress, InetSocketAddress, ServerSocket, Socket, SocketException}
import javax.net.ssl.{SSLContext, SSLSocket}

/** The test server on a socket of the loopback (docs/ARCHITECTURE.md 10.4), for clients that open their own
  * connections: this library's `JsseConnector`, Jakarta Mail. Each connection runs in a thread of its own with a
  * session of `server`; `tls` is the server's context for STARTTLS and for `implicitTls` (TLS from the first byte,
  * port 465's way). A [[com.anjunar.scalaee.mail.testkit.Fault.Stall]] keeps the connection open and silent until
  * the client gives up; after a [[com.anjunar.scalaee.mail.testkit.Fault.Deaf]] the server reads nothing more, so that a
  * client's write blocks.
  *
  * {{{
  * Using.resource(SmtpSocketServer(TestSmtpServer(config), Some(TestTls.localhostServer))) { s =>
  *   val client = SmtpClient(SmtpSettings("localhost", s.port), JsseConnector(TestTls.client))
  *   ...
  *   s.messages
  * }
  * }}}
  */
final class SmtpSocketServer(server: TestSmtpServer, tls: Option[SSLContext] = Some(TestTls.localhostServer), implicitTls: Boolean = false)
    extends AutoCloseable:
  private val listener = ServerSocket()
  listener.bind(InetSocketAddress(InetAddress.getLoopbackAddress, 0))
  private var received  = Vector.empty[Received]
  private var dialogues = Vector.empty[Vector[String]]
  private var sockets   = Set.empty[Socket]

  /** The port on 127.0.0.1. */
  val port: Int = listener.getLocalPort

  private val acceptor = Thread(() => accept(), s"scala-ee-mail-testkit-smtp-$port")
  acceptor.setDaemon(true)
  acceptor.start()

  def messages: Vector[Received] = synchronized(received)

  def transcripts: Vector[Vector[String]] = synchronized(dialogues)

  def clear(): Unit = synchronized {
    received = Vector.empty
    dialogues = Vector.empty
  }

  /** Waits until `n` connections have ended (their transcripts are in), at most `millis`. */
  def awaitTranscripts(n: Int, millis: Long = 10_000): Vector[Vector[String]] = synchronized {
    val end = System.currentTimeMillis() + millis
    while dialogues.length < n && System.currentTimeMillis() < end do wait(math.max(1, end - System.currentTimeMillis()))
    dialogues
  }

  def close(): Unit =
    try listener.close()
    catch case _: IOException => ()
    synchronized(sockets).foreach(s => try s.close() catch case _: IOException => ())

  private def accept(): Unit =
    try
      while true do
        val s = listener.accept()
        synchronized { sockets += s }
        val t = Thread(() => serve(s), s"scala-ee-mail-testkit-smtp-$port-connection")
        t.setDaemon(true)
        t.start()
    catch case _: IOException => ()

  private def serve(plain: Socket): Unit =
    val session = server.session(implicitTls,
      r => synchronized { received :+= r },
      t => synchronized { dialogues :+= t; notifyAll() })
    var socket: Socket = plain
    try
      if implicitTls then socket = handshake(plain)
      var in: InputStream   = socket.getInputStream
      var out: OutputStream = socket.getOutputStream
      var open              = true
      var silent            = false
      var deaf              = false
      def act(actions: Vector[Action]): Unit =
        actions.foreach {
          case Action.Send(b) => if !silent then { out.write(b); out.flush() }
          case Action.Close   => open = false
          case Action.Stall   => silent = true
          case Action.Deaf    => deaf = true
          case Action.StartTls =>
            socket = handshake(socket)
            in = socket.getInputStream
            out = socket.getOutputStream
            session.tlsStarted()
        }
      act(session.greeting())
      val buffer = new Array[Byte](16384)
      while open do
        if deaf then
          // Reads nothing: the client's writes fill the socket's buffers and block (Fault.Deaf).
          Thread.sleep(20)
          if socket.isClosed then open = false
        else
          val n = in.read(buffer)
          if n < 0 then open = false
          else if !silent then act(session.receive(buffer, 0, n))
    catch case _: IOException => ()
    finally
      try socket.close() catch case _: IOException => ()
      session.closed()
      synchronized { sockets -= plain }

  private def handshake(s: Socket): Socket =
    val context = tls.getOrElse(throw SocketException("no TLS context"))
    val ssl     = context.getSocketFactory.createSocket(s, s.getInetAddress.getHostAddress, s.getPort, true).asInstanceOf[SSLSocket]
    ssl.setUseClientMode(false)
    ssl.startHandshake()
    ssl
