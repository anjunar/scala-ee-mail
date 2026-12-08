package com.anjunar.scalaee.mail.mime

import com.anjunar.scalaee.mail.{Body, Mail, MailException, MailTime, Mailbox}
import com.anjunar.scalaee.mail.charset.MimeCharsets
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}

import java.nio.charset.StandardCharsets.UTF_8

/** The writer (docs/ARCHITECTURE.md 6) against the reader (5): whatever it writes reads back as it was given, in lines
  * of CRLF of at most 998 octets.
  */
class WriterSpec extends ScalaCheckSuite:
  // No shrinking: a shrunk string may hold half of a surrogate pair, which no generator here makes.
  // 100 cases a property; more with -Dmail.checks=<n> (the JVM's forked tests).
  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(Option(System.getProperty("mail.checks")).flatMap(_.toIntOption).getOrElse(100))

  private val time    = MailTime(1796720400000L, 60)
  private def options = WriteOptions(clock = () => time, random = scala.util.Random(7))
  private val from    = Mailbox("Anjunar", "noreply@anjunar.example")

  private def read(bytes: Array[Byte]): MimeMessage = MimeParser.parse(bytes, MimeCharsets.default)

  private def wellFormed(bytes: Array[Byte]): Boolean =
    val s = String(bytes, UTF_8)
    s.indices.forall(i => (s.charAt(i) != '\n' || (i > 0 && s.charAt(i - 1) == '\r')) && (s.charAt(i) != '\r' || (i + 1 < s.length && s.charAt(i + 1) == '\n'))) &&
    s.split("\r\n", -1).forall(_.getBytes(UTF_8).length <= 998)

  // Characters of several widths: ASCII, Latin-1, beyond the BMP, and the ones that need quoting or encoding.
  private val char: Gen[Char] = Gen.frequency(
    10 -> Gen.alphaNumChar,
    2  -> Gen.oneOf("äöüßÄÖÜéèñçøå".toSeq),
    1  -> Gen.oneOf("日本語中文한국어".toSeq),
    2  -> Gen.oneOf("\"(),.:;<>@[]\\=?_'!#$%&*+-/^`{|}~".toSeq)
  )
  private val word: Gen[String] = Gen.frequency(
    8 -> Gen.choose(1, 12).flatMap(n => Gen.listOfN(n, char).map(_.mkString)),
    1 -> Gen.const("🎉"),           // an emoji: a surrogate pair
    1 -> Gen.const("=?utf-8?q?not_a_word?="), // looks encoded, is text
    1 -> Gen.choose(60, 120).map("x" * _)     // longer than a line
  )
  private val phrase: Gen[String] = Gen.choose(1, 25).flatMap(n => Gen.listOfN(n, word).map(_.mkString(" ")))
  private val line: Gen[String]   = Gen.frequency(
    6 -> Gen.choose(0, 12).flatMap(n => Gen.listOfN(n, word).map(_.mkString(" "))),
    1 -> Gen.const("."),
    1 -> Gen.const("From here on"),
    1 -> Gen.const("trailing space "),
    1 -> Gen.choose(900, 1500).map("y" * _)
  )
  private val text: Gen[String] =
    for
      lines <- Gen.choose(0, 20).flatMap(n => Gen.listOfN(n, line))
      sep   <- Gen.oneOf("\n", "\r\n", "\r")
      end   <- Gen.oneOf("", sep)
    yield lines.mkString(sep) + end

  /** At most `n` characters, never half of a surrogate pair. */
  private def cut(s: String, n: Int): String =
    val end = math.min(n, s.length)
    if end > 0 && end < s.length && Character.isHighSurrogate(s.charAt(end - 1)) then s.substring(0, end - 1) else s.substring(0, end)

  private def canonical(t: String): String = t.replace("\r\n", "\n").replace("\r", "\n").replace("\n", "\r\n")

  property("a subject reads back as it was written, in either header form") {
    Prop.forAllNoShrink(phrase, Gen.oneOf(false, true)) { (subject, utf8) =>
      val bytes = Mail(from = from, to = Seq(Mailbox("ada@example.org")), subject = subject).toBytes(options.copy(utf8Headers = utf8))
      assertEquals(read(bytes).subject, Some(subject))
      assert(wellFormed(bytes))
    }
  }

  property("display names read back, whatever they hold") {
    Prop.forAllNoShrink(Gen.choose(1, 4).flatMap(n => Gen.listOfN(n, phrase.map(cut(_, 80).trim).filter(_.nonEmpty)))) { names =>
      val to    = names.zipWithIndex.map((n, i) => Mailbox(n, s"r$i@example.org"))
      val bytes = Mail(from = from, to = to, cc = Seq(Mailbox(names.head, "cc@example.org"))).toBytes(options)
      val m     = read(bytes)
      assertEquals(m.to.flatMap(_.name), names.toVector)
      assertEquals(m.to.map(_.address), to.map(_.address).toVector)
      assertEquals(m.cc.flatMap(_.name), Vector(names.head))
      assert(wellFormed(bytes))
    }
  }

  property("a text reads back with its line breaks as CRLF, alone or in multipart/alternative") {
    Prop.forAllNoShrink(text) { t =>
      val single = Mail(from = from, to = Seq(Mailbox("ada@example.org")), body = Body.text(t)).toBytes(options)
      val c      = canonical(t)
      // The message's last CRLF: part of a 7bit or quoted-printable text that lacks one, outside a base64 one (6.4).
      val base64 = read(single).root.headers.raw("Content-Transfer-Encoding").exists(_.trim.equalsIgnoreCase("base64"))
      assertEquals(read(single).plainText, Some(if base64 || c.isEmpty || c.endsWith("\r\n") then c else c + "\r\n"))
      assert(wellFormed(single))
      val alt = Mail(from = from, to = Seq(Mailbox("ada@example.org")), body = Body.alternative(Body.text(t), Body.html("<p>" + t + "</p>"))).toBytes(options)
      val m   = read(alt)
      assertEquals(m.plainText, Some(c))
      assertEquals(m.htmlText, Some(canonical("<p>" + t + "</p>")))
      assert(wellFormed(alt))
      assert(m.defects.isEmpty, m.defects)
    }
  }

  property("attachments keep their bytes and file names") {
    Prop.forAllNoShrink(Gen.listOf(Gen.choose(-128, 127).map(_.toByte)).map(_.toArray), phrase.map(cut(_, 120).trim).filter(_.nonEmpty)) { (data, name) =>
      val filename = name + ".bin"
      val bytes    = Mail(from = from, to = Seq(Mailbox("ada@example.org")), body = Body.mixed(Body.text("see"), Body.attachment(filename, "application/octet-stream", data))).toBytes(options)
      val m        = read(bytes)
      assertEquals(m.attachments.flatMap(_.filename), Vector(filename))
      assert(m.attachments.head.decodedBody.bytes.sameElements(data))
      assert(wellFormed(bytes))
    }
  }

  test("a header value with a line break is refused, not folded into a second header") {
    Seq("a\r\nBcc: x@y.z", "a\nb", "a\rb", "a\u0000b").foreach { s =>
      intercept[MailException](Mail(from = from, to = Seq(Mailbox("ada@example.org")), subject = s).toBytes(options))
      intercept[MailException](Mail(from = from, to = Seq(Mailbox("ada@example.org")), headers = Seq("X-Test" -> s)).toBytes(options))
    }
    intercept[MailException](Mail(from = from, to = Seq(Mailbox(Some("x\r\nBcc: y@z"), "a", "b.c"))).toBytes(options))
    intercept[MailException](Mail(from = from, to = Seq(Mailbox(None, "a>", "b.c"))).toBytes(options))
    intercept[MailException](Mail(from = from, headers = Seq("Message-ID" -> "<x@y>")).toBytes(options))
    intercept[MailException](Mail(from = from, headers = Seq("Bad Name" -> "x")).toBytes(options))
  }

  test("Bcc is checked and never written") {
    val bytes = Mail(from = from, to = Seq(Mailbox("ada@example.org")), bcc = Seq(Mailbox("hidden@example.org"))).toBytes(options)
    assert(!String(bytes, UTF_8).contains("hidden"))
    intercept[MailException](Mail(from = from, bcc = Seq(Mailbox(None, "a b", "c.d"))).toBytes(options))
  }

  test("prepared() fixes Date and Message-ID: writing it again gives the same header") {
    val mail     = Mail(from = from, to = Seq(Mailbox("ada@example.org")), subject = "x")
    val prepared = mail.prepared(options)
    assertEquals(prepared.prepared(options), prepared)
    val id = prepared.messageId.get
    assert(id.startsWith("<") && id.endsWith("@anjunar.example>"), id)
    val later = WriteOptions(clock = () => MailTime(time.epochMillis + 60_000, 0), random = scala.util.Random(8))
    assertEquals(read(prepared.toBytes(later)).messageId, Some(id))
    assertEquals(read(prepared.toBytes(later)).date, read(prepared.toBytes(options)).date)
    assertNotEquals(mail.prepared(later).messageId, Some(id))
    assertEquals(Mail(from = from, messageId = Some("abc@host.example")).prepared(options).messageId, Some("<abc@host.example>"))
    intercept[MailException](Mail(from = from, messageId = Some("no at sign")).prepared(options))
    intercept[MailException](Mail(from = from).prepared(options.copy(messageIdDomain = Some("bad domain"))))
    assert(Mail(from = from).prepared(options.copy(messageIdDomain = Some("mail.example"))).messageId.get.endsWith("@mail.example>"))
  }

  test("Message-IDs from one random source differ") {
    val o   = WriteOptions(clock = () => time, random = scala.util.Random(1))
    val ids = (1 to 1000).map(_ => Mail(from = from).prepared(o).messageId.get)
    assertEquals(ids.distinct.length, 1000)
  }

  test("base64 lines are 76 characters, quoted-printable lines at most 76") {
    val bytes = Mail(from = from, body = Body.mixed(Body.text("ü" + "x" * 300), Body.attachment("a.bin", "application/octet-stream", Array.fill(1000)(7.toByte)))).toBytes(options)
    val lines = String(bytes, UTF_8).split("\r\n")
    assert(lines.filter(l => l.nonEmpty && l.forall(c => c.isLetterOrDigit || c == '+' || c == '/' || c == '=')).forall(_.length <= 76))
    assert(lines.filter(_.startsWith("x")).forall(_.length <= 76))
  }

  test("a file name that looks like an encoded word stays as it is (found by the property above)") {
    val name  = "=?utf-8?q?not_a_word?= P+.bin"
    val bytes = Mail(from = from, body = Body.mixed(Body.text("see"), Body.attachment(name, "application/octet-stream", Array[Byte](1)))).toBytes(options)
    assertEquals(read(bytes).attachments.flatMap(_.filename), Vector(name))
    assert(String(bytes, UTF_8).contains("filename*=UTF-8''"), String(bytes, UTF_8))
  }
