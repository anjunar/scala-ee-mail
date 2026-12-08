package com.anjunar.scalaee.mail.smtp

import com.anjunar.scalaee.mail.{Body, Mail, MailTime, Mailbox}
import com.anjunar.scalaee.mail.mime.WriteOptions
import com.anjunar.scalaee.mail.sasl.{Credential, Login, OAuthBearer, Plain, ScramSha256, XOAuth2}
import com.anjunar.scalaee.mail.testkit.{Fault, ServerConfig, Step, TestSmtpServer}
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}

import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}

/** SMTP submission (docs/ARCHITECTURE.md 8) against the test kit's server in memory. */
class SmtpSpec extends ScalaCheckSuite:
  // 100 cases a property; more with -Dmail.checks=<n> (the JVM's forked tests).
  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(Option(System.getProperty("mail.checks")).flatMap(_.toIntOption).getOrElse(100))

  private val users    = Map("ada@example.org" -> "secret")
  private val password = Credential.Password("ada@example.org", "secret")
  private val counting: Int => Array[Byte] = n => Array.tabulate(n)(_.toByte)
  private val settings = SmtpSettings("smtp.test", credential = Some(password), timeouts = Timeouts.all(1000),
    mechanisms = Seq(OAuthBearer, XOAuth2, ScramSha256(counting), Plain, Login))
  private def options = WriteOptions(clock = () => MailTime(1796720400000L, 60), random = scala.util.Random(3))
  private val mail     = Mail(from = Mailbox("noreply@anjunar.example"), to = Seq(Mailbox("ada@example.org")), subject = "x", body = Body.text("hello\n"))

  private val bytes: Gen[Array[Byte]] =
    Gen.listOf(Gen.frequency(4 -> Gen.alphaNumChar.map(_.toByte), 2 -> Gen.const('.'.toByte), 2 -> Gen.const('\r'.toByte),
      2 -> Gen.const('\n'.toByte), 1 -> Gen.const(' '.toByte), 1 -> Gen.choose(-128, -1).map(_.toByte))).map(_.toArray)

  private def lines(framed: Array[Byte]): Vector[Array[Byte]] =
    val out  = Vector.newBuilder[Array[Byte]]
    var from = 0
    var i    = 0
    while i < framed.length - 1 do
      if framed(i) == '\r' && framed(i + 1) == '\n' then
        out += java.util.Arrays.copyOfRange(framed, from, i)
        from = i + 2
        i += 1
      i += 1
    out.result()

  property("normalize leaves no bare CR or LF; frame ends once, with '.' CRLF, and unstuffs to the normalized message") {
    Prop.forAll(bytes) { raw =>
      val n = DotStuffing.normalize(raw)
      val s = String(n, ISO_8859_1)
      assert(s.indices.forall(i => (s(i) != '\n' || (i > 0 && s(i - 1) == '\r')) && (s(i) != '\r' || (i + 1 < s.length && s(i + 1) == '\n'))))
      assertEquals(String(raw, ISO_8859_1).replace("\r\n", "\n").replace("\r", "\n"), s.replace("\r\n", "\n"))
      val f  = DotStuffing.frame(n)
      val ls = lines(f)
      assertEquals(ls.indexWhere(l => l.length == 1 && l(0) == '.'), ls.length - 1)
      val back = ls.init.map(DotStuffing.unstuff).map(l => String(l, ISO_8859_1) + "\r\n").mkString
      assertEquals(back, if s.isEmpty || s.endsWith("\r\n") then s else s + "\r\n")
    }
  }

  property("whatever the client submits arrives as written, with every recipient in the envelope") {
    val address = Gen.choose(1, 10).flatMap(n => Gen.listOfN(n, Gen.alphaLowerChar).map(_.mkString)).map(l => Mailbox(s"$l@example.org"))
    Prop.forAll(Gen.choose(1, 6).flatMap(n => Gen.listOfN(n, address)), Gen.alphaStr, Gen.oneOf(false, true)) { (to, text, pipelining) =>
      val server = TestSmtpServer(ServerConfig(users = users, pipelining = pipelining))
      val m      = mail.copy(to = to, body = Body.text(text))
      SmtpClient(settings, server.connector).send(m, options) match
        case Submission.Accepted(id, _, rejected) =>
          assert(rejected.isEmpty)
          val r = server.messages.head
          assertEquals(r.recipients, to.map(_.address).distinct.toVector)
          assert(r.data.sameElements(m.toBytes(options)))
          assertEquals(id, m.prepared(options).messageId)
        case other => fail(s"not accepted: $other")
    }
  }

  test("a fault before the end of the message never gives Unknown; one after it never gives NotSent or Accepted") {
    val before = Seq(Step.Greeting, Step.Ehlo, Step.StartTls, Step.Auth, Step.Mail, Step.Rcpt, Step.Data)
    for
      step  <- before :+ Step.EndOfData
      fault <- Seq(Fault.Stall(step), Fault.Drop(step))
    do
      val server = TestSmtpServer(ServerConfig(users = users, faults = Seq(fault)))
      val result = SmtpClient(settings, server.connector).send(mail, options)
      if step == Step.EndOfData then assert(result.isInstanceOf[Submission.Unknown], s"$fault: $result")
      else
        assert(result.isInstanceOf[Submission.NotSent], s"$fault: $result")
        assert(result.asInstanceOf[Submission.NotSent].failure.transient, s"$fault: $result")
      assert(server.messages.isEmpty)
  }

  test("replies: multi-line, enhanced codes stripped, malformed ones refused") {
    val server = TestSmtpServer(ServerConfig(users = users, faults = Seq(Fault.Reply(Step.Mail, "452-4.3.1 first line\r\n452-4.3.1 second\r\n452 4.3.1 third"))))
    SmtpClient(settings, server.connector).send(mail, options) match
      case Submission.NotSent(SmtpFailure.Rejected("MAIL", r)) =>
        assertEquals(r.code, 452)
        assertEquals(r.enhanced, Some("4.3.1"))
        assertEquals(r.lines, Vector("first line", "second", "third"))
        assert(r.transient)
      case other => fail(other.toString)
    Seq("25 short", "2500 long", "abc text", "250-first\r\n251 second", "550 5.1.1 x").zipWithIndex.foreach { (reply, i) =>
      val s = TestSmtpServer(ServerConfig(users = users, faults = Seq(Fault.Reply(Step.Greeting, reply))))
      val r = SmtpClient(settings, s.connector).send(mail, options)
      if i == 4 then assert(r == Submission.NotSent(SmtpFailure.Rejected("greeting", SmtpReply(550, Some("5.1.1"), Vector("x")))), r)
      else assert(r match { case Submission.NotSent(SmtpFailure.Protocol(_)) => true; case _ => false }, s"$reply: $r")
    }
  }

  test("an enhanced code that does not match the reply's class is text") {
    assertEquals(Wire.enhancedCode("2.0.0 OK", 250), Some("2.0.0"))
    assertEquals(Wire.enhancedCode("5.0.0 OK", 250), None)
    assertEquals(Wire.enhancedCode("5.1.10 x", 550), Some("5.1.10"))
    assertEquals(Wire.enhancedCode("5.1.1000 x", 550), None)
    assertEquals(Wire.enhancedCode("5.1", 550), None)
  }

  test("the Message-ID of a message written elsewhere") {
    assertEquals(Wire.messageIdOf("Subject: x\r\nMessage-ID:\r\n <a@b>\r\n\r\nMessage-ID: <body@x>\r\n".getBytes(UTF_8)), Some("<a@b>"))
    assertEquals(Wire.messageIdOf("message-id: <c@d>\nSubject: y\n\n".getBytes(UTF_8)), Some("<c@d>"))
    assertEquals(Wire.messageIdOf("Subject: z\r\n\r\nMessage-ID: <body@x>\r\n".getBytes(UTF_8)), None)
    assertEquals(Wire.messageIdOf(Array.emptyByteArray), None)
  }

  test("a credential never shows in the trace or in toString") {
    val trace  = Vector.newBuilder[String]
    val server = TestSmtpServer(ServerConfig(users = users, authMechanisms = Seq("PLAIN")))
    SmtpClient(settings.copy(trace = Some(trace += _)), server.connector).send(mail, options)
    val all = trace.result().mkString("\n") + server.transcripts.flatten.mkString("\n") + password.toString + settings.toString
    assert(!all.contains("secret"), all)
    assert(!all.contains(java.util.Base64.getEncoder.encodeToString("\u0000ada@example.org\u0000secret".getBytes(UTF_8))), all)
  }

  test("a command with a line break is refused before it is sent") {
    val server = TestSmtpServer(ServerConfig(users = users))
    val r      = SmtpClient(settings.copy(clientName = Some("a")), server.connector).send(Envelope(Some(Mailbox(None, "x\r\nRCPT TO:<evil@x>", "y.z")), Seq(Mailbox("ada@example.org"))), "x".getBytes(UTF_8))
    assert(r match { case Submission.NotSent(SmtpFailure.InvalidMessage(_)) => true; case _ => false }, r)
    assert(server.messages.isEmpty)
  }

  test("a session sends one message after another; RSET only after a failed transaction") {
    val server = TestSmtpServer(ServerConfig(users = users, faults = Seq(Fault.Reply(Step.Rcpt, "550 no", "bad"))))
    val trace  = Vector.newBuilder[String]
    val s      = SmtpClient(settings.copy(trace = Some(trace += _)), server.connector).open().toOption.get
    val o      = options
    assert(s.send(mail, o).accepted)
    assert(s.send(mail, o).accepted)
    assert(!s.send(mail.copy(to = Seq(Mailbox("bad@example.org"))), o).accepted)
    assert(s.send(mail, o).accepted)
    s.close()
    assert(!s.isOpen)
    assertEquals(trace.result().count(_ == "C: RSET"), 1)
    assertEquals(server.messages.map(_.data.length).distinct.length, 1)
    assertEquals(server.messages.length, 3)
  }

  test("421 in the middle closes the session; the next send says so") {
    val server = TestSmtpServer(ServerConfig(users = users, faults = Seq(Fault.Reply(Step.Mail, "421 4.3.2 shutting down"))))
    val s      = SmtpClient(settings, server.connector).open().toOption.get
    assert(s.send(mail, options) match { case Submission.NotSent(f @ SmtpFailure.Rejected("MAIL", _)) => f.transient; case _ => false })
    assert(!s.isOpen)
    assert(s.send(mail, options) match { case Submission.NotSent(SmtpFailure.ConnectionLost(_, _)) => true; case _ => false })
  }

  test("a polite QUIT after a failure of the dialogue, none after 421 or a time-out") {
    def quits(config: ServerConfig, s: SmtpSettings = settings): Boolean =
      val server = TestSmtpServer(config)
      SmtpClient(s, server.connector).send(mail, options)
      server.transcripts.flatten.contains("C: QUIT")
    assert(quits(ServerConfig(users = users, startTls = false)))
    assert(quits(ServerConfig(users = users, authMechanisms = Seq("CRAM-MD5"))))
    assert(quits(ServerConfig(faults = Seq(Fault.Reply(Step.Greeting, "554 no")))))
    assert(!quits(ServerConfig(faults = Seq(Fault.Reply(Step.Greeting, "421 busy")))))
    assert(!quits(ServerConfig(faults = Seq(Fault.Stall(Step.Ehlo)))))
    assert(!quits(ServerConfig(users = users, faults = Seq(Fault.InjectAfterStartTls("250 x\r\n")))))
  }

  test("SCRAM-SHA-256 for random passwords, right and wrong") {
    val random = scala.util.Random(11)
    (1 to 20).foreach { _ =>
      val pw     = random.alphanumeric.take(1 + random.nextInt(30)).mkString + "äß€"
      val server = TestSmtpServer(ServerConfig(users = Map("u@example.org" -> pw), authMechanisms = Seq("SCRAM-SHA-256")))
      val ok     = SmtpClient(settings.copy(credential = Some(Credential.Password("u@example.org", pw))), server.connector).send(mail, options)
      assert(ok.accepted, ok)
      val bad = SmtpClient(settings.copy(credential = Some(Credential.Password("u@example.org", pw + "x"))), server.connector).send(mail, options)
      assert(bad match { case Submission.NotSent(SmtpFailure.AuthFailed(Some(r), _)) => r.code == 535; case _ => false }, bad)
    }
  }

  test("a SCRAM server that says 235 without proving that it knows the password is not believed") {
    // RFC 5802 9: the server's signature is checked before its success is believed; a server that answers 235
    // without it is an impostor, and the session is not used.
    val server = TestSmtpServer(ServerConfig(users = users, authMechanisms = Seq("SCRAM-SHA-256"),
      faults = Seq(Fault.Reply(Step.Auth, "235 2.7.0 fine", "SCRAM"))))
    val r = SmtpClient(settings, server.connector).send(mail, options)
    assert(r match { case Submission.NotSent(SmtpFailure.AuthFailed(_, _)) => true; case _ => false }, r)
    assert(server.messages.isEmpty)
  }
