package com.anjunar.scalaee.mail.conformance

import com.anjunar.scalaee.mail.{Body, Mail, MailException, MailTime, Mailbox}
import com.anjunar.scalaee.mail.charset.MimeCharsets
import com.anjunar.scalaee.mail.mime.{HeaderText, MimeMessage, MimeParser, MimePart, MimeWriter}

import java.nio.charset.StandardCharsets.UTF_8

/** The writer (docs/ARCHITECTURE.md 6): exact bytes for fixed input, refusals, and every message read back. */
object WriterScenarios:
  import Fixed.*
  import Show.*

  private val png = Array.tabulate[Byte](300)(i => (i * 31 + 7).toByte)

  private def write(mail: Mail, utf8: Boolean = false): Array[Byte] = MimeWriter.write(mail, options(utf8))

  private def readBack(bytes: Array[Byte]): MimeMessage = MimeParser.parse(bytes, MimeCharsets.default)

  /** Every line at most 998 octets, CRLF only, header lines at most 78 characters where a space allowed a fold. */
  private def wellFormed(bytes: Array[Byte]): Unit =
    val s       = String(bytes, UTF_8)
    val bareLf  = s.indices.count(i => s.charAt(i) == '\n' && (i == 0 || s.charAt(i - 1) != '\r'))
    val bareCr  = s.indices.count(i => s.charAt(i) == '\r' && (i + 1 >= s.length || s.charAt(i + 1) != '\n'))
    val lines   = s.split("\r\n", -1).toVector
    val header  = lines.takeWhile(_.nonEmpty)
    val long    = lines.count(_.getBytes(UTF_8).length > 998)
    val wide    = header.filter(l => l.getBytes(UTF_8).length > 78 && l.split(' ').length > 2)
    check("lines end in CRLF", bareLf == 0 && bareCr == 0, s"$bareLf bare LF, $bareCr bare CR")
    check("no line longer than 998 octets", long == 0, s"$long lines")
    check("header lines folded at 78", wide.isEmpty, wide.mkString(" | "))

  private def structure(part: MimePart, depth: Int = 0): Unit =
    val pad  = "  " * depth
    val name = part.filename.fold("")(f => s" filename=${text(f)}")
    val cid  = part.headers.raw("Content-ID").fold("")(c => s" id=$c")
    val disp = part.headers.raw("Content-Disposition").fold("")(d => s" disposition=${d.takeWhile(_ != ';')}")
    println(s"${pad}part ${part.contentType.mimeType}$disp$name$cid")
    if part.children.nonEmpty then part.children.foreach(structure(_, depth + 1))
    else if part.contentType.isText then println(s"$pad  text: ${text(part.text)}")
    else if part.contentType.isMessage then part.message.foreach(m => println(s"$pad  message subject: ${m.headers.text("Subject").fold("<none>")(text)}"))
    else println(s"$pad  bytes: ${part.decodedBody.bytes.length}")

  private def refused(what: String)(body: => Any): Unit =
    try
      body
      println(s"FAIL $what: written")
    catch case e: MailException => println(s"refused $what: ${text(e.getMessage)}")

  val all: Seq[(String, () => Unit)] = Seq(
    "write-text" -> { () =>
      val bytes = write(Mail(from = noreply, to = Seq(ada), subject = "Welcome", body = Body.text("Hello Ada,\n\nwelcome.\n")))
      print("| ", bytes)
      wellFormed(bytes)
    },
    "write-alternative" -> { () =>
      // The application's shape (F-AS17): multipart/alternative of a text and an HTML part, UTF-8.
      val mail = Mail(
        from = noreply,
        to = Seq(Mailbox("Jürgen Groß", "juergen@example.org")),
        subject = "Bestätigen Sie Ihre E-Mail-Adresse",
        body = Body.alternative(
          Body.text("Grüße aus Köln!\nBitte bestätigen: https://anjunar.example/confirm?token=abc\n"),
          Body.html("<p>Grüße aus <b>Köln</b>!</p>\n<p><a href=\"https://anjunar.example/confirm?token=abc\">Bestätigen</a></p>\n")
        )
      )
      val bytes = write(mail)
      print("| ", bytes)
      wellFormed(bytes)
      val m = readBack(bytes)
      check("subject read back", m.subject.contains(mail.subject), m.subject.toString)
      check("plain text read back", m.plainText.contains("Grüße aus Köln!\r\nBitte bestätigen: https://anjunar.example/confirm?token=abc\r\n"), m.plainText.toString)
      check("HTML read back", m.htmlText.exists(_.contains("<b>Köln</b>")), m.htmlText.toString)
      check("To read back", m.to == Vector(Mailbox("Jürgen Groß", "juergen@example.org")), m.to.toString)
      check("no defects", m.defects.isEmpty, m.defects.toString)
    },
    "write-mixed-related" -> { () =>
      val body = Body.of(
        text = Some("See the picture."),
        html = Some("<p>See <img src=\"cid:logo@anjunar.example\"></p>"),
        inline = Seq(Body.inline("logo@anjunar.example", "image/png", png, Some("logo.png"))),
        attachments = Seq(
          Body.attachment("Übersicht März 2026 – sehr langer Dateiname für die Fortsetzung nach RFC 2231.pdf", "application/pdf", png),
          Body.attachment("plain.txt", "text/plain; charset=us-ascii", "a,b\n1,2\n".getBytes(UTF_8))
        )
      )
      val bytes = write(Mail(from = noreply, to = Seq(ada), subject = "Report", body = body))
      print("| ", bytes)
      wellFormed(bytes)
      val m = readBack(bytes)
      structure(m.root)
      check("no defects", m.defects.isEmpty, m.defects.toString)
      // The reader counts every part with a file name that is not the message's text, the inline image too (5.4).
      check("attachments", m.attachments.flatMap(_.filename) == Vector("logo.png", "Übersicht März 2026 – sehr langer Dateiname für die Fortsetzung nach RFC 2231.pdf", "plain.txt"),
        m.attachments.flatMap(_.filename).toString)
      check("inline image intact", m.root.walk.exists(p => p.contentType.mimeType == "image/png" && p.decodedBody.bytes.sameElements(png)))
    },
    "write-headers" -> { () =>
      val mail = Mail(
        from = Mailbox("Doe, John", "john@example.org"),
        sender = Some(Mailbox("bot@example.org")),
        to = Seq(ada, grace, Mailbox("Zoë \"Z\" Smith", "zoe@example.org"), Mailbox("O'Brien", "ob@example.org")),
        cc = Seq(Mailbox("Ünal", "uenal@example.org")),
        bcc = Seq(Mailbox("hidden@example.org")),
        replyTo = Seq(Mailbox("support@example.org")),
        subject = "A long subject that goes on and on, with enough words to need folding across more than one line of the header",
        inReplyTo = Seq("<a1@example.org>"),
        references = Seq("<a0@example.org>", "a1@example.org"),
        headers = Seq("X-Mailer" -> "scala-ee-mail", "List-Unsubscribe" -> "<https://anjunar.example/unsubscribe?u=1>"),
        body = Body.text("x")
      )
      val bytes = write(mail)
      print("| ", bytes)
      wellFormed(bytes)
      val m = readBack(bytes)
      check("Bcc not written", !String(bytes, UTF_8).contains("hidden@"))
      check("display names read back", m.to.flatMap(_.name) == Vector("Ada Lovelace", "Zoë \"Z\" Smith", "O'Brien"), m.to.flatMap(_.name).toString)
      check("From with a comma read back", m.from == Vector(Mailbox("Doe, John", "john@example.org")), m.from.toString)
      check("Cc encoded and read back", m.cc == Vector(Mailbox("Ünal", "uenal@example.org")), m.cc.toString)
      check("subject read back", m.subject.contains(mail.subject))
      check("References in brackets", m.headers.raw("References").contains("<a0@example.org> <a1@example.org>"), m.headers.raw("References").toString)
    },
    "write-encoded-subjects" -> { () =>
      val subjects = Seq(
        "plain ASCII",
        "Grüße",
        "日本語のメールの件名はとても長くなることがありますので、エンコードされた単語に分割します",
        "Emoji 🎉 at the end 🎉",
        "looks like =?utf-8?q?an_encoded_word?= but is not",
        "a" * 120,
        "mixed: Ärger mit einer sehr langen Betreffzeile, die über die Grenze von achtundsiebzig Zeichen hinausgeht"
      )
      subjects.foreach { s =>
        val bytes  = write(Mail(from = noreply, to = Seq(ada), subject = s, body = Body.text("x")))
        val header = String(bytes, UTF_8).split("\r\n").dropWhile(!_.startsWith("Subject:")).takeWhile(l => l.startsWith("Subject:") || l.startsWith(" "))
        header.foreach(l => println("| " + text(l)))
        val back = readBack(bytes).subject
        check(s"read back: ${text(s.take(30))}", back.contains(s), back.toString)
        check("encoded words at most 75 characters", header.flatMap(_.split(' ')).filter(_.startsWith("=?")).forall(_.length <= 75))
      }
    },
    "write-encodings" -> { () =>
      val cases = Seq(
        "ascii"        -> "short ASCII lines\nonly\n",
        "long-line"    -> ("x" * 1200 + "\n"),
        "few-umlauts"  -> "Mostly ASCII with one ü in it.\n",
        "many-8bit"    -> "日本語のテキスト、ほとんどが非ASCII文字です。\n",
        "lone-dot"     -> "line\n.\nFrom here on\n",
        "trailing-ws"  -> "trailing space \nand tab\t\n",
        "cr-lf-mix"    -> "a\rb\nc\r\nd"
      )
      cases.foreach { (name, t) =>
        val bytes = write(Mail(from = noreply, to = Seq(ada), body = Body.text(t)))
        val m     = readBack(bytes)
        val cte   = m.root.headers.raw("Content-Transfer-Encoding").getOrElse("?")
        val body  = String(bytes, UTF_8).split("\r\n\r\n", 2)(1)
        println(s"$name: $cte")
        Show.lines(body.getBytes(UTF_8)).foreach(l => println("| " + l))
        // A message's last line ends in CRLF: a text without a line break at its end gets one.
        val canonical = t.replace("\r\n", "\n").replace("\r", "\n").replace("\n", "\r\n")
        val expected  = if canonical.endsWith("\r\n") then canonical else canonical + "\r\n"
        check(s"$name read back", m.plainText.contains(expected), m.plainText.toString)
        wellFormed(bytes)
      }
    },
    "write-embedded-message" -> { () =>
      val inner = write(Mail(from = ada, to = Seq(grace), subject = "Original", body = Body.text("the original\n")))
      val bytes = write(Mail(from = noreply, to = Seq(ada), subject = "Fwd: Original", body = Body.mixed(Body.text("see below"), Body.Message(inner, Some("original.eml")))))
      print("| ", bytes)
      wellFormed(bytes)
      structure(readBack(bytes).root)
    },
    "write-utf8-headers" -> { () =>
      val mail  = Mail(from = noreply, to = Seq(Mailbox("Jürgen", "jürgen@bücher.example")), subject = "Grüße", body = Body.text("ü"))
      refused("an address beyond ASCII without utf8Headers")(write(mail))
      val bytes = write(mail, utf8 = true)
      print("| ", bytes)
      val m = readBack(bytes)
      check("raw UTF-8 address read back", m.to == Vector(Mailbox("Jürgen", "jürgen@bücher.example")), m.to.toString)
      check("raw UTF-8 subject read back", m.subject.contains("Grüße"), m.subject.toString)
    },
    "write-prepared" -> { () =>
      val mail     = Mail(from = noreply, to = Seq(ada), body = Body.text("x"))
      val prepared = MimeWriter.prepare(mail, options())
      println(s"date: ${prepared.date}")
      println(s"messageId: ${prepared.messageId.getOrElse("")}")
      val again = MimeWriter.prepare(prepared, Fixed.options().copy(clock = () => MailTime(0L, 0), random = scala.util.Random(7)))
      check("prepared twice is the same", again == prepared)
      check("written with the prepared identifier", String(write(prepared), UTF_8).contains(s"Message-ID: ${prepared.messageId.get}\r\n"))
      val kept = MimeWriter.prepare(mail.copy(messageId = Some("abc@host.example")), options())
      println(s"given messageId: ${kept.messageId.getOrElse("")}")
      val withDomain = MimeWriter.prepare(mail, options().copy(messageIdDomain = Some("mail.anjunar.example")))
      println(s"with messageIdDomain: ${withDomain.messageId.getOrElse("")}")
    },
    "write-refusals" -> { () =>
      val base = Mail(from = noreply, to = Seq(ada), body = Body.text("x"))
      refused("a line break in the subject")(write(base.copy(subject = "Hi\r\nBcc: victim@example.org")))
      refused("a line break in a header value")(write(base.copy(headers = Seq("X-Note" -> "a\nb"))))
      refused("a header the writer owns")(write(base.copy(headers = Seq("Content-Type" -> "text/html"))))
      refused("a header name with a colon")(write(base.copy(headers = Seq("X-A:B" -> "c"))))
      refused("a message identifier with spaces")(write(base.copy(messageId = Some("<a b@c>"))))
      refused("a display name with a line break")(write(base.copy(to = Seq(Mailbox(Some("Eve\r\nBcc: x@y"), "eve", "example.org")))))
      refused("a mailbox built by hand with two addresses")(write(base.copy(to = Seq(Mailbox(None, "a@b.c>, <x", "example.org")))))
      refused("a multipart without parts")(write(base.copy(body = Body.Multipart("mixed", Nil))))
      refused("a text subtype that is no token")(write(base.copy(body = Body.Text("x", "plain; x=y"))))
      refused("a content type with a line break")(write(base.copy(body = Body.Bytes("image/png\r\nX: y", png))))
      refused("a multipart type for bytes")(write(base.copy(body = Body.Bytes("multipart/mixed", png))))
      refused("a disposition that is no token")(write(base.copy(body = Body.Bytes("image/png", png, Some("a.png"), Some("inline; x")))))
      refused("a file name with a line break")(write(base.copy(body = Body.attachment("a\r\n.png", "image/png", png))))
      refused("an invalid messageIdDomain")(MimeWriter.write(base, options().copy(messageIdDomain = Some("a b"))))
    }
  )
