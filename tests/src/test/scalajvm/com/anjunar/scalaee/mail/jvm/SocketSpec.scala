package com.anjunar.scalaee.mail.jvm

import com.anjunar.scalaee.mail.{Body, Mail, MailTime, Mailbox}
import com.anjunar.scalaee.mail.mime.WriteOptions
import com.anjunar.scalaee.mail.sasl.Credential
import com.anjunar.scalaee.mail.smtp.*
import com.anjunar.scalaee.mail.smtp.jvm.JsseConnector
import com.anjunar.scalaee.mail.testkit.{Fault, ServerConfig, Step, TestSmtpServer}
import com.anjunar.scalaee.mail.testkit.jvm.{SmtpSocketServer, TestTls}

import java.net.{InetAddress, ServerSocket}
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.{Executors, TimeUnit}
import scala.util.Using

/** The client over real sockets and TLS (docs/ARCHITECTURE.md 7.3, 8.3): the JDK's connector against the test kit's
  * socket server on the loopback.
  */
class SocketSpec extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(120, "s")

  private val users    = Map("ada@example.org" -> "secret")
  private val password = Credential.Password("ada@example.org", "secret")
  private val mail     = Mail(from = Mailbox("noreply@anjunar.example"), to = Seq(Mailbox("ada@example.org")), subject = "Hello",
    body = Body.alternative(Body.text("Hello\n"), Body.html("<p>Hello</p>\n")))
  private def options  = WriteOptions(clock = () => MailTime(1796720400000L, 60), random = scala.util.Random(5))
  private val trusting = JsseConnector(TestTls.client)

  private def settings(port: Int, security: Security = Security.StartTls, host: String = "localhost") =
    SmtpSettings(host, port, security, Some(password), Timeouts.all(5000))

  private def served[T](config: ServerConfig, tls: Option[javax.net.ssl.SSLContext] = Some(TestTls.localhostServer), implicitTls: Boolean = false)(
      body: SmtpSocketServer => T
  ): T = Using.resource(SmtpSocketServer(TestSmtpServer(config), tls, implicitTls))(body)

  private def millis[T](body: => T): (T, Long) =
    val start = System.nanoTime()
    val r     = body
    (r, (System.nanoTime() - start) / 1_000_000)

  test("STARTTLS with TLS 1.3, AUTH, the message arrives as written") {
    served(ServerConfig(users = users)) { s =>
      val client = SmtpClient(settings(s.port), trusting)
      val r      = client.send(mail, options)
      assert(r.accepted, r)
      val received = s.messages.head
      assert(received.tls && received.user.contains("ada@example.org"))
      assert(received.data.sameElements(mail.toBytes(options)))
      val session = client.open().toOption.get
      assertEquals(session.tls.map(_.protocol), Some("TLSv1.3"))
      assert(session.tls.get.fingerprint.matches("([0-9A-F]{2}:){31}[0-9A-F]{2}"), session.tls.get.fingerprint)
      assertEquals(session.tls.get.chain.length, 1)
      session.close()
    }
  }

  test("implicit TLS (port 465's way)") {
    served(ServerConfig(users = users, startTls = false), implicitTls = true) { s =>
      val r = SmtpClient(settings(s.port, Security.ImplicitTls), trusting).send(mail, options)
      assert(r.accepted, r)
      assert(s.messages.head.tls)
    }
  }

  test("a certificate for another host is not trusted, and nothing is sent") {
    served(ServerConfig(users = users), tls = Some(TestTls.otherServer)) { s =>
      val r = SmtpClient(settings(s.port), trusting).send(mail, options)
      assert(r match { case Submission.NotSent(SmtpFailure.Tls(_, true)) => true; case _ => false }, r)
      assert(s.messages.isEmpty)
      assert(!s.awaitTranscripts(1).flatten.exists(_.startsWith("C: AUTH")))
    }
  }

  test("the JDK's trust store does not trust the test certificate") {
    served(ServerConfig(users = users)) { s =>
      val r = SmtpClient(settings(s.port), JsseConnector()).send(mail, options)
      assert(r match { case Submission.NotSent(f @ SmtpFailure.Tls(_, true)) => !f.transient; case _ => false }, r)
    }
  }

  test("the address 127.0.0.1 as host name: the certificate names it") {
    served(ServerConfig(users = users)) { s =>
      assert(SmtpClient(settings(s.port, host = "127.0.0.1"), trusting).send(mail, options).accepted)
    }
  }

  test("a read time-out ends a stalled server within the time-out") {
    served(ServerConfig(users = users, faults = Seq(Fault.Stall(Step.Mail)))) { s =>
      val (r, ms) = millis(SmtpClient(settings(s.port).copy(timeouts = Timeouts(5000, 700, 5000, 5000)), trusting).send(mail, options))
      assert(r match { case Submission.NotSent(f @ SmtpFailure.Timeout("MAIL")) => f.transient; case _ => false }, r)
      assert(ms >= 600 && ms < 5000, s"$ms ms")
    }
  }

  test("no reply after the end of the data: unknown, after the data-end time-out") {
    served(ServerConfig(users = users, faults = Seq(Fault.Stall(Step.EndOfData)))) { s =>
      val (r, ms) = millis(SmtpClient(settings(s.port).copy(timeouts = Timeouts(5000, 5000, 5000, 900)), trusting).send(mail, options))
      assert(r match { case Submission.Unknown(SmtpFailure.Timeout("end of data")) => true; case _ => false }, r)
      assert(ms >= 800 && ms < 5000, s"$ms ms")
    }
  }

  test("a connection closed after the end of the data: unknown") {
    served(ServerConfig(users = users, faults = Seq(Fault.Drop(Step.EndOfData)))) { s =>
      val r = SmtpClient(settings(s.port), trusting).send(mail, options)
      assert(r match { case Submission.Unknown(SmtpFailure.ConnectionLost("end of data", _)) => true; case _ => false }, r)
    }
  }

  test("a write that makes no progress ends at the write time-out") {
    // 48 MiB of message to a server that stopped reading after its 354: the socket's buffers fill, the write blocks,
    // the watchdog closes the socket. Before the message's end, so nothing can have been accepted.
    served(ServerConfig(users = users, sizeLimit = 0, faults = Seq(Fault.Deaf(Step.Data)))) { s =>
      val line    = ("x" * 998 + "\r\n").getBytes(US_ASCII)
      val message = Array.concat("Subject: big\r\n\r\n".getBytes(US_ASCII), Array.fill(48 * 1024 * 1024 / line.length)(line).flatten)
      val client  = SmtpClient(settings(s.port).copy(timeouts = Timeouts(5000, 5000, 1000, 5000)), trusting)
      val (r, ms) = millis(client.send(Envelope(Some(Mailbox("a@example.org")), Seq(Mailbox("ada@example.org"))), message))
      assert(r match { case Submission.NotSent(SmtpFailure.Timeout("message")) => true; case _ => false }, r)
      assert(ms < 30_000, s"$ms ms")
    }
  }

  test("allowAddress refuses before connecting; the host is resolved once") {
    served(ServerConfig(users = users)) { s =>
      var resolved = 0
      val connector = JsseConnector(TestTls.client, allowAddress = a => !a.isLoopbackAddress,
        resolve = h => { resolved += 1; InetAddress.getAllByName(h).toSeq })
      val r = SmtpClient(settings(s.port), connector).send(mail, options)
      assert(r match { case Submission.NotSent(f @ SmtpFailure.NotAllowed(_, a)) => a == "127.0.0.1" && !f.transient; case _ => false }, r)
      assertEquals(resolved, 1)
      assert(s.awaitTranscripts(1, 300).isEmpty)
    }
  }

  test("the connection goes to the address that was checked") {
    served(ServerConfig(users = users)) { s =>
      // A resolver that answers once with the loopback (allowed) and would answer with another address later: the
      // connector must not resolve again.
      val answers   = Iterator(Seq(InetAddress.getLoopbackAddress), Seq(InetAddress.getByName("192.0.2.1")))
      val connector = JsseConnector(TestTls.client, allowAddress = _.isLoopbackAddress, resolve = _ => answers.next())
      assert(SmtpClient(settings(s.port), connector).send(mail, options).accepted)
    }
  }

  test("a closed port: unreachable, transient") {
    val port = Using.resource(ServerSocket(0, 1, InetAddress.getLoopbackAddress))(_.getLocalPort)
    val r    = SmtpClient(settings(port), trusting).send(mail, options)
    assert(r match { case Submission.NotSent(f @ SmtpFailure.Unreachable(_)) => f.transient; case _ => false }, r)
  }

  test("an unknown host: unreachable") {
    val r = SmtpClient(settings(25, host = "no-such-host.invalid"), trusting).send(mail, options)
    assert(r match { case Submission.NotSent(SmtpFailure.Unreachable(_)) => true; case _ => false }, r)
  }

  test("STARTTLS injection over a socket: the plain-text bytes are not read as TLS data") {
    served(ServerConfig(users = users, faults = Seq(Fault.InjectAfterStartTls("250-injected\r\n")))) { s =>
      val r = SmtpClient(settings(s.port), trusting).send(mail, options)
      assert(r match { case Submission.NotSent(SmtpFailure.Protocol(_)) => true; case _ => false }, r)
    }
  }

  test("sixteen clients at once, each its own connection") {
    served(ServerConfig(users = users)) { s =>
      val pool = Executors.newFixedThreadPool(16)
      try
        val futures = (1 to 16).map { i =>
          pool.submit(() => SmtpClient(settings(s.port), trusting).send(mail.copy(subject = s"m$i"), WriteOptions(random = scala.util.Random(i))))
        }
        assert(futures.forall(_.get(60, TimeUnit.SECONDS).accepted))
        assertEquals(s.messages.length, 16)
        assertEquals(s.messages.flatMap(_.message.subject).toSet, (1 to 16).map(i => s"m$i").toSet)
      finally pool.shutdownNow()
    }
  }
