package com.anjunar.scalaee.mail.reference

import com.anjunar.scalaee.mail.{Body, Mail, MailTime, Mailbox}
import com.anjunar.scalaee.mail.charset.MimeCharsets
import com.anjunar.scalaee.mail.mime.{MimeParser, MimePart, WriteOptions}
import com.anjunar.scalaee.mail.sasl.Credential
import com.anjunar.scalaee.mail.smtp.{Envelope, Security, SmtpClient, SmtpSettings, Submission, Timeouts}
import com.anjunar.scalaee.mail.smtp.jvm.JsseConnector
import com.anjunar.scalaee.mail.testkit.{ServerConfig, TestSmtpServer}
import com.anjunar.scalaee.mail.testkit.jvm.{SmtpSocketServer, TestTls}
import jakarta.activation.DataHandler
import jakarta.mail.{Message, Multipart, Part, Session}
import jakarta.mail.internet.{ContentType, InternetAddress, MimeBodyPart, MimeMessage, MimeMultipart}
import jakarta.mail.util.ByteArrayDataSource

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, InputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.{Date, Properties, TimeZone}
import scala.util.Using

/** The reference check (docs/ARCHITECTURE.md 12.3): scala-ee-mail against Angus Mail 2.0.5, the implementation of
  * Jakarta Mail the stack uses today. Angus reads what this library writes; this library reads what Angus writes; a few
  * hundred random messages go both ways; Angus's SMTP client submits a message of this library to the test kit's
  * server, next to this library's client. Angus's boundaries are random, so its raw messages are not printed. The log
  * is compared with reference/golden/.
  */
object Main:
  private val time    = MailTime(1796720400000L, 60)
  private def options = WriteOptions(clock = () => time, random = scala.util.Random(42))
  private val session =
    val p = Properties()
    p.put("mail.mime.allowutf8", "true") // RFC 6532 headers
    Session.getInstance(p)
  // What the stack's transport has: no mail.mime properties.
  private val plainSession = Session.getInstance(Properties())

  def main(args: Array[String]): Unit =
    TimeZone.setDefault(TimeZone.getTimeZone("UTC")) // Angus writes the Date header in the default zone
    val all = Seq(
      "angus-reads-ours"  -> (() => angusReadsOurs()),
      "ours-reads-angus"  -> (() => oursReadsAngus()),
      "round-trips"       -> (() => roundTrips()),
      "angus-submits-ours" -> (() => angusSubmitsOurs())
    )
    all.filter((n, _) => args.isEmpty || args.contains(n)).foreach { (name, body) =>
      println(s"=== $name")
      try body()
      catch case e: Throwable => println(s"FAIL exception ${e.getClass.getName}: ${text(String.valueOf(e.getMessage))}")
    }

  // --- Angus reads what this library writes ---------------------------------------------------------------------------

  private val png = Array.tabulate[Byte](300)(i => (i * 37 + 11).toByte)
  private val longName = "Übersicht März 2026 – sehr langer Dateiname für die Fortsetzung nach RFC 2231.pdf"
  private val noreply  = Mailbox("Anjunar", "noreply@anjunar.example")

  private def ours: Seq[(String, Mail, Boolean)] =
    val inner = Mail(from = Mailbox("Ada Lovelace", "ada@example.org"), to = Seq(Mailbox("grace@example.org")), subject = "Original",
      body = Body.text("the original\n")).toBytes(options)
    Seq(
      ("alternative", Mail(from = noreply, to = Seq(Mailbox("Jürgen Groß", "juergen@example.org")), subject = "Bestätigen Sie Ihre E-Mail-Adresse",
        body = Body.alternative(Body.text("Grüße aus Köln!\nBitte bestätigen: https://anjunar.example/confirm?token=abc\n"),
          Body.html("<p>Grüße aus <b>Köln</b>!</p>\n"))), false),
      ("mixed-related", Mail(from = noreply, to = Seq(Mailbox("ada@example.org")), subject = "Report",
        body = Body.of(text = Some("See the picture.\n"), html = Some("<p>See <img src=\"cid:logo@anjunar.example\"></p>\n"),
          inline = Seq(Body.inline("logo@anjunar.example", "image/png", png, Some("logo.png"))),
          attachments = Seq(Body.attachment(longName, "application/pdf", png), Body.attachment("plain.txt", "text/plain; charset=us-ascii", "a,b\r\n1,2\r\n".getBytes(UTF_8))))), false),
      ("headers", Mail(from = Mailbox("Doe, John", "john@example.org"),
        to = Seq(Mailbox("Ada Lovelace", "ada@example.org"), Mailbox("Zoë \"Z\" Smith", "zoe@example.org"), Mailbox("O'Brien", "ob@example.org")),
        cc = Seq(Mailbox("Ünal", "uenal@example.org")), replyTo = Seq(Mailbox("support@anjunar.example")),
        subject = "Emoji 🎉 and a very long subject line that has to be folded over more than one line of the header",
        inReplyTo = Seq("<a0@example.org>"), references = Seq("<a0@example.org>", "<a1@example.org>"),
        headers = Seq("X-Campaign" -> "Grüße 2026"), body = Body.text("x\n")), false),
      ("looks-encoded", Mail(from = noreply, to = Seq(Mailbox("ada@example.org")), subject = "=?utf-8?q?not_a_word?= stays text",
        body = Body.mixed(Body.text("see\n"), Body.attachment("=?utf-8?q?x?=.bin", "application/octet-stream", Array[Byte](1, 2, 3)))), false),
      ("embedded-message", Mail(from = noreply, to = Seq(Mailbox("ada@example.org")), subject = "Fwd: Original",
        body = Body.mixed(Body.text("see below\n"), Body.Message(inner, Some("original.eml")))), false),
      ("utf8-headers", Mail(from = noreply, to = Seq(Mailbox("Jürgen", "jürgen@bücher.example")), subject = "Grüße",
        body = Body.text("Hallo\n")), true)
    )

  private def angusReadsOurs(): Unit =
    ours.foreach { (name, mail, utf8) =>
      println(s"$name:")
      val bytes = mail.toBytes(options.copy(utf8Headers = utf8))
      val m     = MimeMessage(session, ByteArrayInputStream(bytes))
      println(s"  subject: ${text(m.getSubject)}")
      println(s"  from: ${addresses(m.getFrom)}")
      println(s"  to: ${addresses(m.getRecipients(Message.RecipientType.TO))}")
      Option(m.getRecipients(Message.RecipientType.CC)).foreach(cc => println(s"  cc: ${addresses(cc)}"))
      Option(m.getReplyTo).filter(_ => mail.replyTo.nonEmpty).foreach(r => println(s"  reply-to: ${addresses(r)}"))
      angusTree(m, 1)
      check("subject", m.getSubject == mail.subject)
      check("from", same(m.getFrom, Seq(mail.from)))
      check("to", same(m.getRecipients(Message.RecipientType.TO), mail.to))
      if mail.cc.nonEmpty then check("cc", same(m.getRecipients(Message.RecipientType.CC), mail.cc))
      check("Message-ID", m.getMessageID == mail.prepared(options).messageId.get)
      check("date", m.getSentDate.getTime == time.epochMillis)
      expectedLeaves(mail.body).zip(angusLeaves(m)).foreach { case ((what, expected), actual) =>
        check(s"$what as written", java.util.Arrays.equals(expected, actual))
      }
      check("as many parts as written", expectedLeaves(mail.body).length == angusLeaves(m).length)
    }

  /** The leaves of a body as their decoded bytes: a text as UTF-8 with CRLF line breaks. */
  private def expectedLeaves(body: Body): Vector[(String, Array[Byte])] = body match
    case Body.Text(t, sub)            => Vector(s"text/$sub" -> t.replace("\r\n", "\n").replace("\n", "\r\n").getBytes(UTF_8))
    case b: Body.Bytes                => Vector(b.filename.getOrElse(b.mimeType) -> b.data)
    case Body.Multipart(_, parts)     => parts.toVector.flatMap(expectedLeaves)
    case Body.Message(bytes, name)    => Vector(name.getOrElse("message") -> withoutFinalCrlf(bytes)) // the CRLF before the delimiter is the delimiter's

  private def angusLeaves(p: Part): Vector[Array[Byte]] = p.getContent match
    case mp: Multipart => (0 until mp.getCount).toVector.flatMap(i => angusLeaves(mp.getBodyPart(i)))
    case _             => Vector(readAll(p.getInputStream))

  private def angusTree(p: Part, depth: Int): Unit =
    val pad  = "  " * depth
    val base = ContentType(p.getContentType).getBaseType.toLowerCase
    val disp = Option(p.getDisposition).fold("")(d => s" disposition=$d")
    val name = Option(p.getFileName).fold("")(f => s" filename=${text(f)}")
    val cid  = p match
      case b: MimeBodyPart => Option(b.getContentID).fold("")(c => s" id=$c")
      case _               => ""
    println(s"$pad$base$disp$name$cid")
    p.getContent match
      case mp: Multipart  => (0 until mp.getCount).foreach(i => angusTree(mp.getBodyPart(i), depth + 1))
      case s: String      => println(s"$pad  text: ${text(s)}")
      case m: MimeMessage => println(s"$pad  message subject: ${text(m.getSubject)}")
      case _              => println(s"$pad  bytes: ${readAll(p.getInputStream).length}")

  // --- This library reads what Angus writes ---------------------------------------------------------------------------

  private final case class AngusMail(name: String, subject: String, from: InternetAddress, to: Seq[InternetAddress], cc: Seq[InternetAddress],
      text: String, html: Option[String], attachments: Seq[(String, String, Array[Byte])], embedded: Option[String])

  private def angusMails: Seq[AngusMail] =
    def a(address: String, personal: String = null) = InternetAddress(address, personal, "UTF-8")
    Seq(
      AngusMail("alternative", "Bestätigen Sie Ihre E-Mail-Adresse", a("noreply@anjunar.example", "Anjunar"), Seq(a("juergen@example.org", "Jürgen Groß")), Nil,
        "Grüße aus Köln!\r\nBitte bestätigen: https://anjunar.example/confirm?token=abc\r\n", Some("<p>Grüße aus <b>Köln</b>!</p>\r\n"), Nil, None),
      AngusMail("attachments", "Report März", a("noreply@anjunar.example"), Seq(a("ada@example.org", "Ada Lovelace")), Seq(a("john@example.org", "Doe, John")),
        "See the attachments.\r\n", None, Seq((longName, "application/pdf", png), ("plain.txt", "text/plain", "a,b\r\n1,2\r\n".getBytes(UTF_8))), None),
      AngusMail("subjects", "Emoji 🎉 and a very long subject line with Ümläüts that Angus has to fold over more than one line",
        a("noreply@anjunar.example"), Seq(a("zoe@example.org", "Zoë \"Z\" Smith")), Nil, "x\r\n", None, Nil, None),
      AngusMail("embedded-message", "Fwd: Original", a("noreply@anjunar.example"), Seq(a("ada@example.org")), Nil, "see below\r\n", None, Nil, Some("Original Grüße"))
    )

  private def build(m: AngusMail, in: Session = session): Array[Byte] =
    val message = new MimeMessage(in):
      override protected def updateMessageID(): Unit = setHeader("Message-ID", s"<angus-${m.name}@anjunar.example>")
    message.setFrom(m.from)
    message.setRecipients(Message.RecipientType.TO, m.to.toArray[jakarta.mail.Address])
    if m.cc.nonEmpty then message.setRecipients(Message.RecipientType.CC, m.cc.toArray[jakarta.mail.Address])
    message.setSubject(m.subject, "UTF-8")
    message.setSentDate(Date(time.epochMillis))
    val textPart = MimeBodyPart()
    textPart.setText(m.text, "UTF-8")
    val main: MimeBodyPart = m.html match
      case Some(h) =>
        val alt  = MimeMultipart("alternative")
        val html = MimeBodyPart()
        html.setContent(h, "text/html; charset=UTF-8")
        alt.addBodyPart(textPart)
        alt.addBodyPart(html)
        val wrapper = MimeBodyPart()
        wrapper.setContent(alt)
        wrapper
      case None => textPart
    if m.attachments.isEmpty && m.embedded.isEmpty then
      main.getContent match
        case alt: MimeMultipart => message.setContent(alt)
        case _                  => message.setText(m.text, "UTF-8")
    else
      val mixed = MimeMultipart("mixed")
      mixed.addBodyPart(main)
      m.attachments.foreach { (name, kind, data) =>
        val p = MimeBodyPart()
        p.setDataHandler(DataHandler(ByteArrayDataSource(data, kind)))
        p.setFileName(name)
        p.setDisposition(Part.ATTACHMENT)
        mixed.addBodyPart(p)
      }
      m.embedded.foreach { subject =>
        val inner = MimeMessage(in)
        inner.setFrom(InternetAddress("ada@example.org"))
        inner.setSubject(subject, "UTF-8")
        inner.setText("the original\r\n", "UTF-8")
        inner.setSentDate(Date(time.epochMillis))
        inner.saveChanges()
        val p = MimeBodyPart()
        p.setContent(inner, "message/rfc822")
        mixed.addBodyPart(p)
      }
      message.setContent(mixed)
    message.saveChanges()
    val out = ByteArrayOutputStream()
    message.writeTo(out)
    out.toByteArray

  private def oursReadsAngus(): Unit =
    angusMails.foreach { a =>
      println(s"${a.name}:")
      val bytes = build(a)
      val m     = MimeParser.parse(bytes, MimeCharsets.default)
      println(s"  subject: ${m.subject.fold("<none>")(text)}")
      println(s"  from: ${m.from.map(x => text(x.toString)).mkString(", ")}")
      println(s"  to: ${m.to.map(x => text(x.toString)).mkString(", ")}")
      if m.cc.nonEmpty then println(s"  cc: ${m.cc.map(x => text(x.toString)).mkString(", ")}")
      ourTree(m.root, 1)
      println(s"  defects: ${m.defects.mkString(", ")}")
      check("subject", m.subject.contains(a.subject))
      check("from", m.from.map(x => (x.name.getOrElse(""), x.address)) == Vector((Option(a.from.getPersonal).getOrElse(""), a.from.getAddress)))
      check("to", m.to.map(x => (x.name.getOrElse(""), x.address)) == a.to.map(x => (Option(x.getPersonal).getOrElse(""), x.getAddress)).toVector)
      check("cc", m.cc.map(x => (x.name.getOrElse(""), x.address)) == a.cc.map(x => (Option(x.getPersonal).getOrElse(""), x.getAddress)).toVector)
      check("text", m.plainText.map(lf).contains(lf(a.text)))
      a.html.foreach(h => check("HTML", m.htmlText.map(lf).contains(lf(h))))
      a.attachments.foreach { (name, _, data) =>
        check(s"attachment ${text(name.take(20))}", m.attachments.exists(p => p.filename.contains(name) && p.decodedBody.bytes.sameElements(data)))
      }
      a.embedded.foreach(s => check("embedded message", m.root.walk.exists(p => p.contentType.isMessage && p.message.exists(_.headers.text("Subject").contains(s)))))
      check("Message-ID", m.messageId.contains(s"<angus-${a.name}@anjunar.example>"))
      check("no defects", m.defects.isEmpty)
      println(s"  lines end in CRLF: ${!String(bytes, UTF_8).replace("\r\n", "").exists(c => c == '\r' || c == '\n')}")
    }

  private def ourTree(part: MimePart, depth: Int): Unit =
    val pad = "  " * depth
    println(s"$pad${part.contentType.mimeType}${part.filename.fold("")(f => " filename=" + text(f))} ${part.headers.raw("Content-Transfer-Encoding").getOrElse("-")}")
    if part.children.nonEmpty then part.children.foreach(ourTree(_, depth + 1))
    else if part.contentType.isText then println(s"$pad  text: ${text(part.text)}")
    else if part.contentType.isMessage then part.message.foreach(m => println(s"$pad  message subject: ${m.headers.text("Subject").fold("<none>")(text)}"))
    else println(s"$pad  bytes: ${part.decodedBody.bytes.length}")

  // --- Random messages both ways --------------------------------------------------------------------------------------

  private val pool = ("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789" * 4 + "äöüßÄÖÜéèñçøå日本語中文한국어\"(),.:;<>@[]\\=?_'!#$%&*+-/^`{|}~").toVector

  private def roundTrips(): Unit =
    val random = scala.util.Random(7)
    def word(): String =
      random.nextInt(14) match
        case 0 => "🎉"
        case 1 => "=?utf-8?q?w?="
        case 2 => "x" * (60 + random.nextInt(40))
        case _ => Vector.fill(1 + random.nextInt(10))(pool(random.nextInt(pool.length))).mkString
    def phrase(n: Int): String = Vector.fill(1 + random.nextInt(n))(word()).mkString(" ")
    // At most `n` chars without cutting a surrogate pair, without spaces at either end.
    def cut(s: String, n: Int): String =
      val t = s.take(n)
      (if t.nonEmpty && Character.isHighSurrogate(t.last) then t.init else t).trim
    def textBody(): String = Vector.fill(random.nextInt(8))(random.nextInt(6) match
      case 0 => "."
      case 1 => "trailing space "
      case 2 => "y" * (900 + random.nextInt(300))
      case _ => phrase(10)
    ).mkString("\r\n") + "\r\n"

    var ourDifferences   = 0
    val angusDifferences = scala.collection.mutable.LinkedHashMap("stack" -> 0, "allowutf8" -> 0)
    val lookAlikes       = scala.collection.mutable.Map("stack" -> 0, "allowutf8" -> 0)
    val lookAlikesAngus  = scala.collection.mutable.Map("stack" -> 0, "allowutf8" -> 0)
    val shown            = Vector.newBuilder[String]
    val n                = 300
    (1 to n).foreach { i =>
      val subject = phrase(12)
      val names   = Vector.fill(1 + random.nextInt(3))(cut(phrase(4), 70))
      val to      = names.zipWithIndex.map((nm, k) => Mailbox(nm, s"r$k@example.org"))
      val body    = textBody()
      val attach  = if random.nextBoolean() then Some((cut(phrase(5), 100) + ".bin", Array.fill(random.nextInt(500))(random.nextInt(256).toByte))) else None
      // This library writes, Angus reads.
      val mail = Mail(from = noreply, to = to, subject = subject,
        body = attach.fold[Body](Body.alternative(Body.text(body), Body.html("<p>x</p>")))((nm, data) =>
          Body.mixed(Body.alternative(Body.text(body), Body.html("<p>x</p>")), Body.attachment(nm, "application/octet-stream", data))))
      val am     = MimeMessage(session, ByteArrayInputStream(mail.toBytes(options)))
      val issues = Vector.newBuilder[String]
      if am.getSubject != subject then issues += s"subject ${text(am.getSubject)}"
      if !same(am.getRecipients(Message.RecipientType.TO), to) then issues += s"to ${addresses(am.getRecipients(Message.RecipientType.TO))}"
      val leaves = angusLeaves(am)
      if !java.util.Arrays.equals(leaves.head, body.getBytes(UTF_8)) then issues += "text"
      attach.foreach { (nm, data) =>
        val part = am.getContent.asInstanceOf[Multipart].getBodyPart(1)
        if part.getFileName != nm then issues += s"file name ${text(part.getFileName)} for ${text(nm)}"
        if !java.util.Arrays.equals(readAll(part.getInputStream), data) then issues += "attachment bytes"
      }
      val ours = issues.result()
      if ours.nonEmpty then
        ourDifferences += 1
        shown += s"written here, read by Angus, #$i: ${ours.mkString("; ")}"
      // Angus writes, this library reads: with the stack's settings (RFC 2047 for non-ASCII) and with
      // mail.mime.allowutf8 (RFC 6532). Angus writes text that looks like an encoded word ("=?utf-8?q?w?=") as it is,
      // where readers decode it (RFC 2047 6.1); such fields are counted apart, with what Angus itself reads.
      Seq("stack" -> plainSession, "allowutf8" -> session).foreach { (kind, s) =>
        val built = build(AngusMail(s"r$i", subject, InternetAddress("noreply@anjunar.example", "Anjunar", "UTF-8"),
          to.map(m => InternetAddress(m.address, m.name.orNull, "UTF-8")), Nil, body, Some("<p>x</p>"),
          attach.toSeq.map((nm, data) => (nm, "application/octet-stream", data)), None), s)
        val om        = MimeParser.parse(built, MimeCharsets.default)
        val self      = MimeMessage(s, ByteArrayInputStream(built))
        val issues2   = Vector.newBuilder[String]
        var lookAlike = false
        def differs(expected: String, angusReads: Boolean, issue: => String): Unit =
          if expected.contains("=?") then
            lookAlike = true
            if !angusReads then lookAlikesAngus(kind) += 1
          else issues2 += issue
        if !om.subject.contains(subject) then
          differs(subject, self.getSubject == subject,
            s"subject '${om.subject.fold("<none>")(text)}' for '${text(subject)}', raw '${text(om.root.headers.raw("Subject").getOrElse(""))}'")
        if om.to.map(m => (m.name, m.address)) != to.map(m => (m.name, m.address)) then
          differs(to.flatMap(_.name).mkString, same(self.getRecipients(Message.RecipientType.TO), to),
            s"to ${om.to.map(x => text(x.name.getOrElse("-"))).mkString(" | ")} for ${to.map(x => text(x.name.getOrElse("-"))).mkString(" | ")}, raw '${text(om.root.headers.raw("To").getOrElse(""))}'")
        if !om.plainText.map(lf).contains(lf(body)) then issues2 += "text"
        attach.foreach { (nm, data) =>
          if !om.attachments.exists(_.decodedBody.bytes.sameElements(data)) then issues2 += "attachment bytes"
          else if !om.attachments.exists(_.filename.contains(nm)) then
            differs(nm, self.getContent.asInstanceOf[Multipart].getBodyPart(1).getFileName == nm,
              s"attachment '${om.attachments.flatMap(_.filename).map(text).mkString(",")}' for '${text(nm)}', raw '${om.attachments.flatMap(_.headers.raw("Content-Disposition")).map(text).mkString(",")}'")
        }
        if om.defects.nonEmpty then issues2 += s"defects ${om.defects.mkString(",")}"
        val theirs = issues2.result()
        if lookAlike then lookAlikes(kind) += 1
        if theirs.nonEmpty then
          angusDifferences(kind) += 1
          shown += s"written by Angus ($kind), read here, #$i: ${theirs.mkString("; ")}"
      }
    }
    println(s"$n random messages written here and read by Angus: $ourDifferences with differences")
    angusDifferences.foreach { (kind, d) =>
      println(s"$n random messages written by Angus ($kind) and read here: $d with differences; " +
        s"${lookAlikes(kind)} with text Angus wrote as an encoded word (${lookAlikesAngus(kind)} fields Angus itself reads differently)")
    }
    shown.result().take(40).foreach(s => println("  " + s))

  // --- Submission: Angus's client and this library's ------------------------------------------------------------------

  private def angusSubmitsOurs(): Unit =
    val users   = Map("ada@example.org" -> "secret")
    val offered = Seq("LOGIN", "PLAIN", "XOAUTH2", "OAUTHBEARER")
    val mail    = ours.head._2
    val bytes   = mail.toBytes(options)
    Using.resource(SmtpSocketServer(TestSmtpServer(ServerConfig(users = users, authMechanisms = offered)), Some(TestTls.localhostServer))) { s =>
      val p = Properties()
      p.put("mail.smtp.host", "localhost")
      p.put("mail.smtp.port", s.port.toString)
      p.put("mail.smtp.auth", "true")
      p.put("mail.smtp.starttls.enable", "true")
      p.put("mail.smtp.starttls.required", "true")
      p.put("mail.smtp.ssl.checkserveridentity", "true")
      p.put("mail.smtp.ssl.socketFactory", TestTls.client.getSocketFactory)
      p.put("mail.smtp.localhost", "client.test")
      val smtpSession = Session.getInstance(p)
      val message     = MimeMessage(smtpSession, ByteArrayInputStream(bytes))
      val transport   = smtpSession.getTransport("smtp")
      transport.connect("ada@example.org", "secret")
      try transport.sendMessage(message, message.getAllRecipients)
      finally transport.close()
      println("Angus Mail:")
      s.awaitTranscripts(1).head.foreach(l => println("  " + text(l)))
      check("Angus delivers the bytes of this library unchanged", s.messages.head.data.sameElements(bytes))
      s.clear()
      val client = SmtpClient(SmtpSettings("localhost", s.port, Security.StartTls, Some(Credential.Password("ada@example.org", "secret")),
        Timeouts.all(5000), clientName = Some("client.test")), JsseConnector(TestTls.client))
      val r = client.send(Envelope(Some(mail.from), mail.recipients), bytes)
      println("scala-ee-mail:")
      s.awaitTranscripts(1).head.foreach(l => println("  " + text(l)))
      check("accepted", r.accepted)
      check("delivered unchanged", s.messages.head.data.sameElements(bytes))
    }

  // --- Helpers --------------------------------------------------------------------------------------------------------

  private def lf(s: String): String = s.replace("\r\n", "\n")

  private def readAll(in: InputStream): Array[Byte] = Using.resource(in)(_.readAllBytes())

  private def addresses(as: Array[jakarta.mail.Address]): String =
    Option(as).fold("<none>")(_.map {
      case ia: InternetAddress => text(Option(ia.getPersonal).fold(ia.getAddress)(p => s"$p <${ia.getAddress}>"))
      case other               => text(other.toString)
    }.mkString(", "))

  private def same(as: Array[jakarta.mail.Address], expected: Seq[Mailbox]): Boolean =
    Option(as).exists(a =>
      a.toSeq.map(_.asInstanceOf[InternetAddress]).map(ia => (Option(ia.getPersonal), ia.getAddress)) == expected.map(m => (m.name, m.address))
    )

  private def check(what: String, ok: Boolean): Unit = println(if ok then s"  ok $what" else s"  FAIL $what")

  private def text(s: String): String =
    if s == null then "<null>"
    else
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

  private def withoutFinalCrlf(b: Array[Byte]): Array[Byte] =
    if b.length >= 2 && b(b.length - 2) == '\r' && b(b.length - 1) == '\n' then java.util.Arrays.copyOf(b, b.length - 2) else b
