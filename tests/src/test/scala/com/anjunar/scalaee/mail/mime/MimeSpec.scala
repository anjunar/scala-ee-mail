package com.anjunar.scalaee.mail.mime

import com.anjunar.scalaee.mail.Mailbox
import com.anjunar.scalaee.mail.charset.MimeCharsets


import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}

class MimeSpec extends munit.FunSuite:
  private val cs = MimeCharsets.builtin
  private def msg(s: String, crlf: Boolean = true): MimeMessage =
    MimeParser.parse((if crlf then s.replace("\n", "\r\n") else s).getBytes(UTF_8), cs)

  test("encoded words: B and Q, joined across a split character, whitespace between words dropped") {
    assert(HeaderText.decode("=?UTF-8?B?R3LDvMOfZQ==?=", cs) == "Grüße")
    assert(HeaderText.decode("=?iso-8859-1?Q?Gr=FC=DFe_aus_K=F6ln?=", cs) == "Grüße aus Köln")
    // "ü" split between two words (0xC3 | 0xBC)
    assert(HeaderText.decode("=?utf-8?Q?Gr=C3?= =?utf-8?Q?=BC=C3=9Fe?=", cs) == "Grüße")
    assert(HeaderText.decode("a =?utf-8?q?b?=  =?utf-8?q?c?= d", cs) == "a bc d")
    assert(HeaderText.decode("=?utf-8*de?q?x?=", cs) == "x")
    assert(HeaderText.decode("no =?word", cs) == "no =?word")
    assert(HeaderText.decode("=?utf-7?Q?+AOQ-?=", cs) == "ä")
  }

  test("parameters: quoted, RFC 2231 continuations and charset, encoded words in quotes") {
    val ct = ContentType.parse("""Text/HTML; Charset="UTF-8" (comment); name*0*=utf-8''R%C3%A9; name*1=sum%; name*2*=%C3%A9.pdf""", cs).get
    assert(ct.mimeType == "text/html")
    assert(ct.param("charset").contains("UTF-8"))
    assert(ct.param("name").contains("Résum%é.pdf"))
    val d = Disposition.parse("attachment; filename=\"=?utf-8?B?w6TDtsO8LnR4dA==?=\"", cs)
    assert(d.isAttachment && d.filename.contains("äöü.txt"))
    assert(ContentType.parse("garbage", cs).isEmpty)
  }

  test("addresses: names, quotes, groups, comments, routes, missing domain") {
    val as = Addresses.parse(
      """"Doe, John" <john@example.org>, =?utf-8?q?J=C3=BCrgen?= <j@x.de>, team: a@b.c, "q" <q@d.e>;, old@form.org (Old Name),
        | <@route.one,@route.two:routed@example.org>, broken, "quoted local"@example.org""".stripMargin, cs)
    assert(as == Vector(
      Mailbox(Some("Doe, John"), "john", "example.org"),
      Mailbox(Some("Jürgen"), "j", "x.de"),
      Mailbox(None, "a", "b.c"),
      Mailbox(Some("q"), "q", "d.e"),
      Mailbox(Some("Old Name"), "old", "form.org"),
      Mailbox(None, "routed", "example.org"),
      Mailbox(None, "broken", ""),
      Mailbox(None, "\"quoted local\"", "example.org")))
  }

  test("addresses: a quoted name keeps its spaces before a period; the obsolete phrase joins a period to its word") {
    val as = Addresses.parse("\"Ada  L .%j\" <a@example.org>, John Q . Public <j@example.org>, \"x .\" <x@example.org>", cs)
    assert(as.map(_.name) == Vector(Some("Ada  L .%j"), Some("John Q. Public"), Some("x .")))
  }

  test("transfer encodings: lenient base64 and quoted-printable") {
    val b = "SGFs\nbG8g*V2Vs dA".getBytes(ISO_8859_1)
    val d = TransferEncoding.base64(b, 0, b.length)
    assert(String(d.bytes, UTF_8) == "Hallo Welt" && d.repaired == 1)
    val q = "Gr=C3=BC=c3=9Fe =\r\nund =3D=ZZ  \r\nEnde".getBytes(ISO_8859_1)
    val r = TransferEncoding.quotedPrintable(q, 0, q.length)
    assert(String(r.bytes, UTF_8) == "Grüße und ==ZZ\r\nEnde")
  }

  test("a multipart message: alternative with related html, an attachment, an embedded message") {
    val m = msg("""From: =?utf-8?q?Ren=C3=A9?= <rene@example.org>
      |To: a@b.c
      |Subject: =?utf-8?B?VGVzdCDinJM=?=
      |MIME-Version: 1.0
      |Content-Type: multipart/mixed; boundary="outer"
      |
      |preamble
      |--outer
      |Content-Type: multipart/alternative; boundary=inner
      |
      |--inner
      |Content-Type: text/plain; charset=iso-8859-1
      |Content-Transfer-Encoding: quoted-printable
      |
      |Gr=FC=DFe
      |--inner
      |Content-Type: text/html; charset=utf-8
      |
      |<p>Grüße</p>
      |--inner--
      |--outer
      |Content-Type: application/pdf; name="r.pdf"
      |Content-Disposition: attachment
      |Content-Transfer-Encoding: base64
      |
      |JVBERi0=
      |--outer
      |Content-Type: message/rfc822
      |
      |Subject: inner
      |
      |inner body
      |--outer--
      |epilogue""".stripMargin)
    assert(m.subject.contains("Test ✓"))
    assert(m.from == Vector(Mailbox(Some("René"), "rene", "example.org")))
    assert(m.plainText.contains("Grüße"))
    assert(m.htmlText.contains("<p>Grüße</p>"))
    assert(m.attachments.map(_.filename) == Vector(Some("r.pdf")))
    assert(String(m.attachments.head.decodedBody.bytes, ISO_8859_1) == "%PDF-")
    val parts = m.root.walk.map(p => s"${p.path}:${p.contentType.mimeType}")
    assert(parts == Vector("multipart/mixed", "1:multipart/alternative", "1.1:text/plain", "1.2:text/html",
      "2:application/pdf", "3:message/rfc822", "3:text/plain").map(s => if s.startsWith("multipart/mixed") then ":" + s else s))
    assert(m.root.children(2).message.get.headers.text("Subject").contains("inner"))
    assert(m.defects.isEmpty, m.defects)
  }

  test("tolerance: LF only, missing close delimiter, missing boundary, raw 8-bit header, no blank line") {
    val m = msg("Subject: Grüße\nContent-Type: multipart/mixed; boundary=b\n\n--b\nContent-Type: text/plain\n\nx\n--b\n\ny", crlf = false)
    assert(m.subject.contains("Grüße"))
    assert(m.root.children.size == 2)
    assert(m.defects.contains(Defect.MissingCloseDelimiter("")))
    val n = msg("Content-Type: multipart/mixed\n\nbody", crlf = false)
    assert(n.defects.contains(Defect.MissingBoundary("")) && n.plainText.contains("body"))
    val latin = MimeParser.parse("Subject: Grüße\r\n\r\nx".getBytes(ISO_8859_1), cs)
    assert(latin.subject.contains("Grüße"))
    val bare = msg("just text without headers", crlf = false)
    assert(bare.plainText.contains("just text without headers"))
  }

  test("UTF-8 declared as nothing, ASCII or Latin-1 is read as UTF-8; real Latin-1 stays Latin-1") {
    val utf8 = "Grüße".getBytes(UTF_8)
    def body(header: String, b: Array[Byte]) =
      MimeParser.parse(header.getBytes(ISO_8859_1) ++ "\r\n\r\n".getBytes(ISO_8859_1) ++ b, cs).plainText
    assert(body("Subject: x", utf8).contains("Grüße"))
    assert(body("Content-Type: text/plain; charset=us-ascii", utf8).contains("Grüße"))
    assert(body("Content-Type: text/plain; charset=iso-8859-1", utf8).contains("Grüße"))
    assert(body("Content-Type: text/plain; charset=iso-8859-1", "Grüße".getBytes(ISO_8859_1)).contains("Grüße"))
    assert(body("Content-Type: text/plain; charset=iso-8859-1", Array[Byte](0x84.toByte, 'x', 0x93.toByte)).contains("„x“"))
  }

  test("format=flowed is joined, quotes kept, signature not joined") {
    val t = Flowed.join("Ein langer \r\nSatz.\r\n> zitiert \r\n> weiter\r\n-- \r\nSig", delsp = false)
    assert(t == "Ein langer Satz.\n> zitiert weiter\n-- \nSig")
  }

  test("limits refuse a message that nests too deep") {
    val deep = (1 to 40).map(i => s"Content-Type: multipart/mixed; boundary=b$i\n\n--b$i\n").mkString + "x"
    intercept[com.anjunar.scalaee.mail.MailException](MimeParser.parse(deep.getBytes(UTF_8), cs))
  }
