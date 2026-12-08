package com.anjunar.scalaee.mail.pilot

import com.anjunar.scalaee.mail.MailTime
import com.anjunar.scalaee.mail.charset.MimeCharsets
import com.anjunar.scalaee.mail.mime.{MimeParser, MimePart, WriteOptions}
import com.anjunar.scalaee.mail.testkit.{Fault, Received, ServerConfig, Step, TestSmtpServer}
import com.anjunar.scalaee.mail.testkit.jvm.{SmtpSocketServer, TestTls}

import java.net.InetAddress
import java.util
import scala.util.Using

/** The pilot (docs/ARCHITECTURE.md 12.4): the stack's mail transport (Jakarta Mail on Angus, copied in
  * StackTransport.scala) and its port onto scala-ee-mail (ScalaEeTransport.scala), each against the test kit's socket
  * server with TLS, in the situations the stack's worker has to tell apart. For each: what the server saw, what arrived,
  * and the worker's outcome. The log is compared with pilot/golden/. Angus writes random boundaries, so octet counts of
  * its messages are not printed.
  */
object Main:
  private val user    = "noreply@anjunar.example"
  private val content = MailContent(
    to = "ada@example.org",
    subject = "Bestätigen Sie Ihre E-Mail-Adresse",
    text = "Grüße aus Köln!\nBitte bestätigen: https://anjunar.example/confirm?token=abc\n",
    html = "<p>Grüße aus <b>Köln</b>!</p>\n<p><a href=\"https://anjunar.example/confirm?token=abc\">Bestätigen</a></p>\n"
  )
  private val messageId = "<0f8c2e1a-6d3b-4c55-9a1e-3b7d2c9e4f10@anjunar.example>"
  private def settings(port: Int) = MailTransportSettings(
    enabled = true, host = Some("localhost"), port = port, username = Some(user), password = Some("secret"),
    smtpAuth = true, startTls = true, startTlsRequired = true, timeoutMillis = 1500, tenantConfigured = false)
  private val users = Map(user -> "secret")
  // What the usual providers offer (no SCRAM), so that both clients choose a mechanism that sends the password.
  private val offered = Seq("LOGIN", "PLAIN", "XOAUTH2", "OAUTHBEARER")

  private val angusExtra =
    val p = util.Properties()
    p.put("mail.smtp.ssl.socketFactory", TestTls.client.getSocketFactory)
    p.put("mail.smtp.localhost", "client.test")
    p
  private val stack = StackTransport(angusExtra)
  // The tenant scenario's name resolves to the loopback here, as a rebinding name would after the check.
  private val resolve: String => Seq[InetAddress] =
    case "smtp.tenant.example" => Seq(InetAddress.getLoopbackAddress)
    case host                  => InetAddress.getAllByName(host).toSeq
  // A fixed clock and fixed random numbers (boundaries), so that the port's messages are the same in every run.
  private val port = ScalaEeTransport(TestTls.client, resolve, Some("client.test"),
    () => WriteOptions(clock = () => MailTime(1796720400000L, 60), random = scala.util.Random(42)))

  final case class Scenario(name: String, config: ServerConfig, change: MailTransportSettings => MailTransportSettings = identity, note: String = "")

  private val scenarios = Seq(
    Scenario("submission", ServerConfig(authMechanisms = offered, users = users)),
    Scenario("wrong-password", ServerConfig(authMechanisms = offered, users = Map(user -> "other"))),
    Scenario("starttls-required-not-offered", ServerConfig(authMechanisms = offered, users = users, startTls = false, authBeforeTls = true)),
    Scenario("starttls-optional-not-offered", ServerConfig(authMechanisms = offered, users = users, startTls = false, authBeforeTls = true), _.copy(startTlsRequired = false),
      "the operator's settings allow startTlsRequired = false; a tenant's do not"),
    Scenario("greeting-busy", ServerConfig(authMechanisms = offered, users = users, faults = Seq(Fault.Reply(Step.Greeting, "421 4.3.2 too busy")))),
    Scenario("sender-busy", ServerConfig(authMechanisms = offered, users = users, faults = Seq(Fault.Reply(Step.Mail, "451 4.3.0 try again later")))),
    Scenario("recipient-unknown", ServerConfig(authMechanisms = offered, users = users, faults = Seq(Fault.Reply(Step.Rcpt, "550 5.1.1 no such user")))),
    Scenario("recipient-mailbox-full", ServerConfig(authMechanisms = offered, users = users, faults = Seq(Fault.Reply(Step.Rcpt, "452 4.2.2 mailbox full")))),
    Scenario("dropped-at-recipient", ServerConfig(authMechanisms = offered, users = users, faults = Seq(Fault.Drop(Step.Rcpt)))),
    Scenario("refused-at-end-of-data", ServerConfig(authMechanisms = offered, users = users, faults = Seq(Fault.Reply(Step.EndOfData, "554 5.7.1 message refused as spam")))),
    Scenario("no-reply-after-data", ServerConfig(authMechanisms = offered, users = users, faults = Seq(Fault.Stall(Step.EndOfData)))),
    Scenario("tenant-host-on-loopback", ServerConfig(authMechanisms = offered, users = users), _.copy(host = Some("smtp.tenant.example"), tenantConfigured = true),
      "the stack checks the name and connects later (a rebinding name can change in between); the port connects to the address it checked")
  )

  def main(args: Array[String]): Unit =
    scenarios.filter(s => args.isEmpty || args.contains(s.name)).foreach { s =>
      println(s"=== ${s.name}")
      if s.note.nonEmpty then println(s"note: ${s.note}")
      try
        val (stackOutcome, stackSeen) = serve(s.config) { p =>
          val st = s.change(settings(p))
          // The stack's host for the tenant scenario: its own check resolves the name with the JDK.
          StackOutcome.of(stack.send(if s.name == "tenant-host-on-loopback" then st.copy(host = Some("localhost")) else st, content, messageId))
        }
        val (portOutcome, portSeen) = serve(s.config)(p => port.send(s.change(settings(p)), content, messageId))
        report("stack (Jakarta Mail)", stackOutcome, stackSeen, angus = true)
        report("port (scala-ee-mail)", portOutcome, portSeen, angus = false)
      catch case e: Throwable => println(s"FAIL exception ${e.getClass.getName}: ${Show.text(String.valueOf(e.getMessage))}")
    }

  private final case class Seen(transcripts: Vector[Vector[String]], messages: Vector[Received])

  private def serve(config: ServerConfig)(body: Int => String): (String, Seen) =
    Using.resource(SmtpSocketServer(TestSmtpServer(config), Some(TestTls.localhostServer))) { server =>
      val outcome = body(server.port)
      val connections = if outcome.startsWith("Failed (The SMTP") || outcome.contains("IllegalArgumentException") || outcome.contains("NotAllowed") then 0 else 1
      val transcripts = if connections == 0 then server.awaitTranscripts(1, 300) else server.awaitTranscripts(1)
      (outcome, Seen(transcripts, server.messages))
    }

  private def report(who: String, outcome: String, seen: Seen, angus: Boolean): Unit =
    println(s"$who:")
    println(s"  outcome: ${Show.text(outcome)}")
    seen.transcripts.foreach { t =>
      t.foreach(l => println("    " + Show.text(if angus then maskOctets(l) else l)))
      val plainAuth = t.exists(l => l.startsWith("C: AUTH LOGIN") || l.startsWith("C: AUTH PLAIN")) && !t.contains("C: STARTTLS")
      if plainAuth then println("  the password went out without TLS")
    }
    seen.messages.foreach { r =>
      val m = MimeParser.parse(r.data, MimeCharsets.default)
      println(s"  received: from=<${r.from}> to=${r.recipients.mkString(",")} tls=${r.tls} user=${r.user.getOrElse("-")}${if angus then "" else s" octets=${r.data.length}"}")
      println(s"  header fields: ${m.root.headers.fields.map(_.name).filterNot(_ == "Date").mkString(", ")}")
      println(s"  Message-ID: ${m.messageId.getOrElse("-")}")
      println(s"  subject: ${Show.text(m.subject.getOrElse("-"))}")
      println(s"  raw subject: ${Show.text(m.root.headers.raw("Subject").getOrElse("-"))}")
      structure(m.root, 2)
      check("text as given", m.plainText.map(_.replace("\r\n", "\n")).contains(content.text))
      check("HTML as given", m.htmlText.map(_.replace("\r\n", "\n")).contains(content.html))
      check("no defects", m.defects.isEmpty)
    }

  private def structure(part: MimePart, depth: Int): Unit =
    val pad = "  " * depth
    val cte = part.headers.raw("Content-Transfer-Encoding").fold("")(c => s" $c")
    println(s"$pad${part.contentType.mimeType}; charset=${part.contentType.param("charset").getOrElse("-")}$cte")
    part.children.foreach(structure(_, depth + 1))

  private def maskOctets(l: String): String =
    if l.startsWith("C: (message: ") then "C: (message: n octets)" else l

  private def check(what: String, ok: Boolean): Unit = println(if ok then s"  ok $what" else s"  FAIL $what")

/** Printing in ASCII, as the conformance program prints. */
object Show:
  def text(s: String): String =
    val b = new StringBuilder
    var i = 0
    while i < s.length do
      val cp = s.codePointAt(i)
      if cp == '\r' then b.append("\\r")
      else if cp == '\n' then b.append("\\n")
      else if cp == '\\' then b.append("\\\\")
      else if cp >= 0x20 && cp < 0x7f then b.append(cp.toChar)
      else b.append("\\u{").append(Integer.toHexString(cp)).append('}')
      i += Character.charCount(cp)
    b.toString

  /** The first line of a message, without the parts that change between runs (ports, local addresses). */
  def short(s: String): String =
    val first = String.valueOf(s).linesIterator.nextOption().getOrElse("")
    first.replaceAll("localhost:[0-9]+", "localhost:<port>").replaceAll("port: [0-9]+", "port: <port>").replaceAll("127\\.0\\.0\\.1:[0-9]+", "127.0.0.1:<port>").take(160)
