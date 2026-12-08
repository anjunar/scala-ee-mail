package com.anjunar.scalaee.mail.conformance

import com.anjunar.scalaee.mail.{Body, Mail, Mailbox}
import com.anjunar.scalaee.mail.sasl.{Credential, Login, OAuthBearer, Plain, ScramSha256, XOAuth2}
import com.anjunar.scalaee.mail.smtp.*
import com.anjunar.scalaee.mail.testkit.{Fault, ServerConfig, Step, TestSmtpServer}

import java.nio.charset.StandardCharsets.UTF_8

/** SMTP submission (docs/ARCHITECTURE.md 8) against the test kit's server in memory: the client's dialogue, the
  * outcome, what the server received. Faults of the server give every outcome of 8.5.
  */
object SmtpScenarios:
  import Fixed.*
  import Show.*

  private val password = Credential.Password("ada@example.org", "secret")
  private val token    = Credential.Token("ada@example.org", "ya29.token")
  private val users    = Map("ada@example.org" -> "secret")
  private val tokens   = Map("ada@example.org" -> "ya29.token")
  private val counting: Int => Array[Byte] = n => Array.tabulate(n)(_.toByte)
  private val mechanisms = Seq(OAuthBearer, XOAuth2, ScramSha256(counting), Plain, Login)

  private val mail = Mail(from = noreply, to = Seq(ada), subject = "Welcome", body = Body.alternative(Body.text("Hello"), Body.html("<p>Hello</p>")))

  private def settings(security: Security = Security.StartTls, credential: Option[Credential] = Some(password)): SmtpSettings =
    SmtpSettings("smtp.test", 587, security, credential, Timeouts.all(30_000), mechanisms = mechanisms)

  def show(s: Submission): String = s match
    case Submission.Accepted(id, reply, rejected) =>
      s"Accepted ${id.getOrElse("(no Message-ID)")} ($reply)" + (if rejected.isEmpty then "" else s" rejected: ${rejected.map((m, r) => s"${m.address} ($r)").mkString(", ")}")
    case Submission.NotSent(f) => s"NotSent ${text(f.toString)} transient=${f.transient}"
    case Submission.Unknown(f) => s"Unknown ${text(f.toString)}"

  /** Sends `m` to a fresh server; prints the dialogue, the outcome and what arrived. */
  private def run(config: ServerConfig, s: SmtpSettings, m: Mail = mail): (Submission, TestSmtpServer) =
    val server = TestSmtpServer(config)
    val lines  = Vector.newBuilder[String]
    val client = SmtpClient(s.copy(trace = Some(l => lines += l)), server.connector)
    val result = client.send(m, options())
    lines.result().foreach(l => println("  " + text(l)))
    println("outcome: " + show(result))
    server.messages.foreach { r =>
      println(s"received: from=<${text(r.from)}> to=${r.recipients.map(a => "<" + text(a) + ">").mkString(",")} params=${r.parameters.mkString(" ")} " +
        s"tls=${r.tls} user=${r.user.getOrElse("-")} octets=${r.data.length} bareLineEnds=${r.bareLineEnds}")
    }
    (result, server)

  private def expect(what: String, s: Submission)(ok: PartialFunction[Submission, Boolean]): Unit =
    check(what, ok.applyOrElse(s, (_: Submission) => false), show(s))

  val all: Seq[(String, () => Unit)] = Seq(
    "smtp-starttls-plain" -> { () =>
      val (r, server) = run(ServerConfig(users = users, authMechanisms = Seq("PLAIN", "LOGIN")), settings())
      expect("accepted", r) { case Submission.Accepted(id, _, _) => id == mail.prepared(options()).messageId }
      val received = server.messages.head
      check("the message arrived as written", received.data.sameElements(mail.toBytes(options())))
      check("over TLS, authenticated", received.tls && received.user.contains("ada@example.org"))
    },
    "smtp-implicit-tls-scram" -> { () =>
      val (r, server) = run(ServerConfig(users = users, startTls = false), settings(Security.ImplicitTls).copy(port = 465))
      expect("accepted with SCRAM-SHA-256", r) { case Submission.Accepted(_, _, _) => server.messages.head.user.contains("ada@example.org") }
    },
    "smtp-scram-without-tls" -> { () =>
      // SCRAM never sends the password, so it is allowed without TLS (9.3); PLAIN is not.
      val (r, _) = run(ServerConfig(users = users, startTls = false, authBeforeTls = true), settings(Security.StartTlsIfOffered))
      expect("accepted over plain text with SCRAM", r) { case Submission.Accepted(_, _, _) => true }
    },
    "smtp-plain-refused-without-tls" -> { () =>
      val (r, _) = run(ServerConfig(users = users, startTls = false, authBeforeTls = true, authMechanisms = Seq("PLAIN", "LOGIN")), settings(Security.StartTlsIfOffered))
      expect("no password in plain text", r) { case Submission.NotSent(SmtpFailure.AuthUnavailable(offered)) => offered == Vector("PLAIN", "LOGIN") }
    },
    "smtp-login" -> { () =>
      val (r, _) = run(ServerConfig(users = users, authMechanisms = Seq("LOGIN")), settings())
      expect("accepted with LOGIN", r) { case Submission.Accepted(_, _, _) => true }
    },
    "smtp-xoauth2" -> { () =>
      val (r, _) = run(ServerConfig(tokens = tokens, authMechanisms = Seq("XOAUTH2", "PLAIN")), settings(credential = Some(token)))
      expect("accepted with XOAUTH2", r) { case Submission.Accepted(_, _, _) => true }
      val (bad, _) = run(ServerConfig(tokens = tokens, authMechanisms = Seq("XOAUTH2")), settings(credential = Some(Credential.Token("ada@example.org", "expired"))))
      expect("an expired token is refused for good", bad) { case Submission.NotSent(f @ SmtpFailure.AuthFailed(Some(reply), _)) => reply.code == 535 && !f.transient }
    },
    "smtp-oauthbearer" -> { () =>
      val (r, _) = run(ServerConfig(tokens = tokens), settings(credential = Some(token)))
      expect("accepted with OAUTHBEARER", r) { case Submission.Accepted(_, _, _) => true }
      val (bad, _) = run(ServerConfig(tokens = tokens), settings(credential = Some(Credential.Token("ada@example.org", "expired"))))
      expect("an expired token is refused", bad) { case Submission.NotSent(SmtpFailure.AuthFailed(Some(reply), _)) => reply.code == 535 }
    },
    "smtp-auth-refused" -> { () =>
      val (r, server) = run(ServerConfig(users = users, authMechanisms = Seq("PLAIN")), settings(credential = Some(Credential.Password("ada@example.org", "wrong"))))
      expect("a wrong password is permanent", r) { case Submission.NotSent(f @ SmtpFailure.AuthFailed(Some(_), _)) => !f.transient }
      check("nothing arrived", server.messages.isEmpty)
      val (scram, _) = run(ServerConfig(users = users, authMechanisms = Seq("SCRAM-SHA-256")), settings(credential = Some(Credential.Password("ada@example.org", "wrong"))))
      expect("SCRAM with a wrong password", scram) { case Submission.NotSent(SmtpFailure.AuthFailed(Some(_), _)) => true }
    },
    "smtp-auth-required" -> { () =>
      val (r, _) = run(ServerConfig(users = users, requireAuth = true), settings(credential = None))
      expect("530 without credentials", r) { case Submission.NotSent(SmtpFailure.Rejected("MAIL", reply)) => reply.code == 530 }
    },
    "smtp-starttls-required" -> { () =>
      val (r, _) = run(ServerConfig(users = users, startTls = false), settings())
      expect("no STARTTLS, nothing sent", r) { case Submission.NotSent(SmtpFailure.TlsUnavailable) => true }
      val (opportunistic, server) = run(ServerConfig(startTls = false), settings(Security.StartTlsIfOffered, credential = None))
      expect("opportunistic: sent without TLS", opportunistic) { case Submission.Accepted(_, _, _) => !server.messages.head.tls }
    },
    "smtp-starttls-injection" -> { () =>
      val (r, _) = run(ServerConfig(users = users, faults = Seq(Fault.InjectAfterStartTls("250 injected\r\n"))), settings())
      expect("data after the reply to STARTTLS", r) { case Submission.NotSent(SmtpFailure.Protocol(_)) => true }
    },
    "smtp-tls-fails" -> { () =>
      val (r, _) = run(ServerConfig(users = users, faults = Seq(Fault.TlsFails(untrusted = true))), settings())
      expect("an untrusted certificate is permanent", r) { case Submission.NotSent(f @ SmtpFailure.Tls(_, true)) => !f.transient }
      val (h, _) = run(ServerConfig(users = users, faults = Seq(Fault.TlsFails(untrusted = false))), settings())
      expect("a failed handshake is transient", h) { case Submission.NotSent(f @ SmtpFailure.Tls(_, false)) => f.transient }
    },
    "smtp-pipelining" -> { () =>
      val m = mail.copy(cc = Seq(grace), bcc = Seq(Mailbox("hidden@example.org")))
      val (r, server) = run(ServerConfig(users = users), settings(), m)
      expect("accepted", r) { case Submission.Accepted(_, _, _) => server.messages.head.recipients.length == 3 }
      check("Bcc only in the envelope", !server.messages.head.text.contains("hidden@"))
      val (r2, _) = run(ServerConfig(users = users, pipelining = false), settings(), m)
      expect("accepted without PIPELINING", r2) { case Submission.Accepted(_, _, _) => true }
    },
    "smtp-recipients-rejected" -> { () =>
      val m      = mail.copy(to = Seq(ada, Mailbox("nobody@example.org"), Mailbox("busy@example.org")))
      val faults = Seq(Fault.Reply(Step.Rcpt, "550 5.1.1 no such user", "nobody"), Fault.Reply(Step.Rcpt, "452 4.2.2 mailbox full", "busy"))
      val (r, server) = run(ServerConfig(users = users, faults = faults), settings(), m)
      expect("one refused recipient sends nothing", r) { case Submission.NotSent(f @ SmtpFailure.RecipientsRejected(rs)) => rs.length == 2 && !f.transient }
      check("nothing arrived", server.messages.isEmpty)
      val (partial, server2) = run(ServerConfig(users = users, faults = faults), settings().copy(sendPartial = true), m)
      expect("sendPartial: accepted for the rest", partial) { case Submission.Accepted(_, _, rejected) => rejected.length == 2 && server2.messages.head.recipients == Vector("ada@example.org") }
      val (none, _) = run(ServerConfig(users = users, faults = Seq(Fault.Reply(Step.Rcpt, "450 4.2.0 try later"))), settings().copy(sendPartial = true))
      expect("every recipient refused, transient", none) { case Submission.NotSent(f @ SmtpFailure.RecipientsRejected(_)) => f.transient }
    },
    "smtp-session-reuse" -> { () =>
      val server = TestSmtpServer(ServerConfig(users = users, faults = Seq(Fault.Reply(Step.Rcpt, "550 5.1.1 no such user", "nobody"))))
      val lines  = Vector.newBuilder[String]
      SmtpClient(settings().copy(trace = Some(l => lines += l)), server.connector).open() match
        case Left(f) => println(s"FAIL open: $f")
        case Right(session) =>
          val o = options() // one random source: every mail its own Message-ID
          println(s"extensions: ${session.extensions.toSeq.sorted.map((k, v) => if v.isEmpty then k else s"$k $v").mkString(", ")}")
          println(s"mechanism: ${session.mechanism.getOrElse("-")}; tls: ${session.tls.map(_.protocol).getOrElse("-")}")
          println("first: " + show(session.send(mail, o)))
          println("second: " + show(session.send(mail.copy(to = Seq(Mailbox("nobody@example.org"))), o)))
          println("third: " + show(session.send(mail.copy(subject = "Again"), o)))
          session.close()
          println("after close: " + show(session.send(mail, options())))
      lines.result().foreach(l => println("  " + text(l)))
      check("two messages arrived", server.messages.length == 2)
    },
    "smtp-mail-rejected" -> { () =>
      val (t, _) = run(ServerConfig(users = users, faults = Seq(Fault.Reply(Step.Mail, "451 4.3.0 try again later"))), settings())
      expect("4xx at MAIL is transient", t) { case Submission.NotSent(f @ SmtpFailure.Rejected("MAIL", _)) => f.transient }
      val (p, _) = run(ServerConfig(users = users, faults = Seq(Fault.Reply(Step.Mail, "553 5.7.1 sender not allowed"))), settings())
      expect("5xx at MAIL is permanent", p) { case Submission.NotSent(f @ SmtpFailure.Rejected("MAIL", _)) => !f.transient }
    },
    "smtp-greeting" -> { () =>
      val (busy, _) = run(ServerConfig(faults = Seq(Fault.Reply(Step.Greeting, "421 4.3.2 too busy"))), settings())
      expect("421 greeting is transient", busy) { case Submission.NotSent(f @ SmtpFailure.Rejected("greeting", _)) => f.transient }
      val (no, _) = run(ServerConfig(faults = Seq(Fault.Reply(Step.Greeting, "554 5.7.1 no service for you"))), settings())
      expect("554 greeting is permanent", no) { case Submission.NotSent(f @ SmtpFailure.Rejected("greeting", _)) => !f.transient }
      val (refused, _) = run(ServerConfig(faults = Seq(Fault.Refuse)), settings())
      expect("a refused connection is transient", refused) { case Submission.NotSent(f @ SmtpFailure.Unreachable(_)) => f.transient }
    },
    "smtp-size" -> { () =>
      val big = mail.copy(body = Body.attachment("big.bin", "application/octet-stream", Array.fill(4000)(1.toByte)))
      val (r, _) = run(ServerConfig(users = users, sizeLimit = 2000), settings(), big)
      expect("too large for SIZE, nothing sent", r) { case Submission.NotSent(SmtpFailure.TooLarge(size, 2000)) => size > 2000 }
      val (ok, _) = run(ServerConfig(users = users, sizeLimit = 0), settings(), big)
      expect("no SIZE, no SIZE parameter", ok) { case Submission.Accepted(_, _, _) => true }
    },
    "smtp-smtputf8" -> { () =>
      val m = mail.copy(to = Seq(Mailbox("Jürgen", "jürgen@bücher.example")))
      val (r, server) = run(ServerConfig(users = users), settings(), m)
      expect("accepted with SMTPUTF8", r) { case Submission.Accepted(_, _, _) => server.messages.head.parameters.contains("SMTPUTF8") }
      server.messages.headOption.foreach(rcv => print("| ", rcv.text.substring(0, rcv.text.indexOf("\r\n\r\n") + 2).getBytes(UTF_8)))
      val (no, _) = run(ServerConfig(users = users, smtpUtf8 = false), settings(), m)
      expect("without SMTPUTF8 nothing is sent", no) { case Submission.NotSent(SmtpFailure.Unsupported("SMTPUTF8", _)) => true }
    },
    "smtp-8bitmime" -> { () =>
      val inner = "From: a@b.c\r\nSubject: 8 bit\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Transfer-Encoding: 8bit\r\n\r\nGrüße\r\n".getBytes(UTF_8)
      val m     = mail.copy(body = Body.mixed(Body.text("forwarded"), Body.Message(inner)))
      val (r, server) = run(ServerConfig(users = users), settings(), m)
      expect("accepted with BODY=8BITMIME", r) { case Submission.Accepted(_, _, _) => server.messages.head.parameters.contains("BODY=8BITMIME") }
      val (no, _) = run(ServerConfig(users = users, eightBitMime = false), settings(), m)
      expect("without 8BITMIME nothing is sent", no) { case Submission.NotSent(SmtpFailure.Unsupported("8BITMIME", _)) => true }
    },
    "smtp-dot-stuffing" -> { () =>
      val raw = "From: a@b.c\nTo: d@e.f\nSubject: dots\n\n.leading dot\n..two dots\n.\nbare CR\rhere\nend".getBytes(UTF_8)
      val server = TestSmtpServer(ServerConfig(users = users))
      val r = SmtpClient(settings(), server.connector).send(Envelope(Some(Mailbox("a@b.c")), Seq(Mailbox("d@e.f"))), raw)
      println("outcome: " + show(r))
      server.messages.foreach { rcv =>
        print("| ", rcv.data)
        check("no bare line ends reached the server", rcv.bareLineEnds == 0)
        check("received as normalized", rcv.data.sameElements(DotStuffing.normalize(raw) ++ "\r\n".getBytes(UTF_8)))
      }
      println("framed: " + Show.lines(DotStuffing.frame(DotStuffing.normalize(".a\r\n.\r\nb".getBytes(UTF_8)))).mkString(" | "))
      println("framed empty: " + Show.lines(DotStuffing.frame(Array.emptyByteArray)).mkString(" | "))
    },
    "smtp-timeouts" -> { () =>
      val cases = Seq(
        "greeting"    -> Fault.Stall(Step.Greeting),
        "EHLO"        -> Fault.Stall(Step.Ehlo),
        "AUTH"        -> Fault.Stall(Step.Auth),
        "MAIL"        -> Fault.Stall(Step.Mail),
        "RCPT"        -> Fault.Stall(Step.Rcpt),
        "DATA"        -> Fault.Stall(Step.Data),
        "end of data" -> Fault.Stall(Step.EndOfData)
      )
      cases.foreach { (name, fault) =>
        println(s"stall at $name:")
        val (r, _) = run(ServerConfig(users = users, faults = Seq(fault)), settings())
        if name == "end of data" then expect("unknown: the server may have it", r) { case Submission.Unknown(SmtpFailure.Timeout("end of data")) => true }
        else expect(s"not sent, transient", r) { case Submission.NotSent(f @ SmtpFailure.Timeout(`name`)) => f.transient }
      }
      println("deaf after DATA:")
      val (deaf, _) = run(ServerConfig(users = users, faults = Seq(Fault.Deaf(Step.Data))), settings())
      expect("the message's write timed out before its end: not sent", deaf) { case Submission.NotSent(SmtpFailure.Timeout("message")) => true }
    },
    "smtp-dropped" -> { () =>
      val (rcpt, _) = run(ServerConfig(users = users, faults = Seq(Fault.Drop(Step.Rcpt))), settings())
      expect("dropped at RCPT: not sent", rcpt) { case Submission.NotSent(SmtpFailure.ConnectionLost("RCPT", _)) => true }
      val (end, _) = run(ServerConfig(users = users, faults = Seq(Fault.Drop(Step.EndOfData))), settings())
      expect("dropped after the end of data: unknown", end) { case Submission.Unknown(SmtpFailure.ConnectionLost("end of data", _)) => true }
      val (rej, _) = run(ServerConfig(users = users, faults = Seq(Fault.Reply(Step.EndOfData, "554 5.7.1 message refused: spam"))), settings())
      expect("refused at the end of data: not sent", rej) { case Submission.NotSent(f @ SmtpFailure.Rejected("end of data", _)) => !f.transient }
      val (bye, _) = run(ServerConfig(users = users, faults = Seq(Fault.Reply(Step.Rcpt, "421 4.4.2 closing"))), settings())
      expect("421 at RCPT: transient", bye) { case Submission.NotSent(f @ SmtpFailure.Rejected("RCPT", _)) => f.transient }
    },
    "smtp-helo-fallback" -> { () =>
      val (r, _) = run(ServerConfig(esmtp = false, startTls = false), settings(Security.Plain, credential = None))
      expect("HELO after a 502 to EHLO", r) { case Submission.Accepted(_, _, _) => true }
      val (tls, _) = run(ServerConfig(esmtp = false), settings())
      expect("HELO cannot do STARTTLS", tls) { case Submission.NotSent(SmtpFailure.TlsUnavailable) => true }
    },
    "smtp-envelope" -> { () =>
      val server = TestSmtpServer(ServerConfig(users = users))
      val client = SmtpClient(settings(), server.connector)
      println("bounce: " + show(client.send(Envelope(None, Seq(ada)), "Subject: bounce\r\n\r\nx\r\n".getBytes(UTF_8))))
      println("no recipient: " + show(client.send(Envelope(Some(ada), Nil), "x".getBytes(UTF_8))))
      println("a recipient built by hand: " + show(client.send(Envelope(Some(ada), Seq(Mailbox(None, "a>", "b.c"))), "x".getBytes(UTF_8))))
      println("raw Message-ID: " + show(client.send(Envelope(Some(ada), Seq(grace)), "Message-ID:\r\n <raw@id.example>\r\nSubject: x\r\n\r\nx\r\n".getBytes(UTF_8))))
      server.messages.foreach(r => println(s"received: from=<${r.from}> to=${r.recipients.mkString(",")}"))
      println("invalid mail: " + show(client.send(mail.copy(subject = "a\r\nb"), options())))
    },
    "smtp-settings" -> { () =>
      def refused(what: String)(body: => Any): Unit =
        try
          body
          println(s"FAIL $what: accepted")
        catch case e: IllegalArgumentException => println(s"refused $what: ${e.getMessage}")
      refused("an empty host")(SmtpSettings(""))
      refused("a host with a space")(SmtpSettings("smtp example.org"))
      refused("port 0")(SmtpSettings("smtp.example.org", 0))
      refused("a client name with a space")(SmtpSettings("smtp.example.org", clientName = Some("a b")))
      refused("a zero time-out")(Timeouts(connect = 0))
      println(s"Timeouts.all(5000): ${Timeouts.all(5000)}")
      println(s"defaults: ${Timeouts()}")
    }
  )
