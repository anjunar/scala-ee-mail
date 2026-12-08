package com.anjunar.scalaee.mail.conformance

import com.anjunar.scalaee.mail.{MailDate, Mailbox}
import com.anjunar.scalaee.mail.charset.MimeCharsets
import com.anjunar.scalaee.mail.mime.{Addresses, HeaderText, MimeParser, MimePart}

import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}

/** Mailboxes as a configuration gives them (6.3), and the reader (5) on messages of other programs. */
object ReaderScenarios:
  import Show.*

  private def structure(part: MimePart, depth: Int = 0): Unit =
    val pad = "  " * depth
    println(s"${pad}part ${part.contentType.mimeType}${part.filename.fold("")(f => " filename=" + text(f))} charset=${part.charset}")
    if part.children.nonEmpty then part.children.foreach(structure(_, depth + 1))
    else if part.contentType.isText then println(s"$pad  text: ${text(part.text)}")
    else println(s"$pad  bytes: ${part.decodedBody.bytes.length}")

  val all: Seq[(String, () => Unit)] = Seq(
    "mailbox-parse" -> { () =>
      Seq(
        "ada@example.org",
        "Ada Lovelace <ada@example.org>",
        "\"Lovelace, Ada\" <ada@example.org>",
        "  spaced@example.org  ",
        "\"quoted local\"@example.org",
        "user@[192.0.2.1]",
        "user@[IPv6:2001:db8::1]",
        "jürgen@bücher.example",
        "x@sub-domain.example.org",
        "no-at-sign",
        "two@@example.org",
        "a@b@example.org",
        "dot.@example.org",
        ".dot@example.org",
        "do..t@example.org",
        "user@-bad.example",
        "user@example..org",
        "user@[999.1.1.1]",
        "Lovelace, Ada <ada@example.org>",
        "ada@example.org, grace@example.org",
        "ada@example.org\r\nBcc: x@y.z",
        "<ada@example.org",
        "ada@example.org>",
        "Ada <ada@example.org> trailing",
        ("l" * 65) + "@example.org",
        "user@" + ("d" * 64) + ".example",
        ""
      ).foreach { s =>
        Mailbox.parse(s) match
          case Right(m)     => println(s"${text(s)} -> ${m.name.fold("")(n => "name=" + text(n) + " ")}local=${text(m.local)} domain=${text(m.domain)} ascii=${m.isAsciiAddress}")
          case Left(reason) => println(s"${text(s)} -> refused: $reason")
      }
    },
    "read-address-lists" -> { () =>
      Seq(
        """"Doe, John" <john@example.org>, =?utf-8?q?J=C3=BCrgen?= <j@x.de>""",
        "team: a@b.c, \"q\" <q@d.e>;, old@form.org (Old Name)",
        "<@route.one,@route.two:routed@example.org>, broken, \"quoted local\"@example.org",
        "=?iso-8859-1?q?Gr=FC=DFe?= <g@x.de>",
        "undisclosed-recipients:;"
      ).foreach { s =>
        println(s"${text(s)}")
        Addresses.parse(s, MimeCharsets.default).foreach(m => println(s"  -> ${text(m.toString)}"))
      }
    },
    "read-dates" -> { () =>
      Seq(
        "Tue, 8 Dec 2026 10:00:00 +0100",
        "8 Dec 2026 09:00:00 GMT",
        "Tue, 08 Dec 2026 09:00 -0000",
        "Tuesday, 8-Dec-26 09:00:00 UTC",
        "Tue, 8 Dec 2026 10:00:00 +0100 (CET)",
        "garbage"
      ).foreach(s => println(s"${text(s)} -> ${MailDate.parse(s).map(ms => MailDate.format(ms, 0)).getOrElse("none")}"))
      println(s"format +05:30: ${MailDate.format(1796720400000L, 330)}")
      println(s"format -08:00: ${MailDate.format(1796720400000L, -480)}")
      println(s"format epoch: ${MailDate.format(0L, 0)}")
      println(s"format 1969: ${MailDate.format(-1000L, 0)}")
    },
    "read-messages" -> { () =>
      // Messages as other programs write them: Outlook's RFC 2047 file names, Thunderbird's format=flowed, a broken
      // boundary, Latin-1 without a charset label in the header, a missing final boundary.
      val messages = Seq(
        "outlook" ->
          ("From: =?utf-8?B?SsO8cmdlbg==?= <j@x.de>\r\nSubject: =?iso-8859-1?Q?Bericht_f=FCr_M=E4rz?=\r\nMIME-Version: 1.0\r\n" +
            "Content-Type: multipart/mixed; boundary=\"b1\"\r\n\r\n--b1\r\nContent-Type: text/plain; charset=\"iso-8859-1\"\r\n" +
            "Content-Transfer-Encoding: quoted-printable\r\n\r\nGr=FC=DFe=\r\n aus K=F6ln\r\n--b1\r\nContent-Type: application/pdf; name=\"=?utf-8?B?w5xiZXJzaWNodC5wZGY=?=\"\r\n" +
            "Content-Disposition: attachment; filename=\"=?utf-8?B?w5xiZXJzaWNodC5wZGY=?=\"\r\nContent-Transfer-Encoding: base64\r\n\r\nJVBERi0xLjQK\r\n--b1--\r\n"),
        "flowed" ->
          ("From: a@b.c\r\nContent-Type: text/plain; charset=utf-8; format=flowed; delsp=yes\r\n\r\nEin langer Absatz, der um=\r\n" +
            "gebrochen wurde \r\nund weitergeht.\r\n> zitiert \r\n> weiter\r\n"),
        "no-final-boundary" ->
          ("From: a@b.c\r\nContent-Type: multipart/alternative; boundary=x\r\n\r\n--x\r\nContent-Type: text/plain\r\n\r\nplain\r\n" +
            "--x\r\nContent-Type: text/html\r\n\r\n<p>html</p>\r\n"),
        "lf-only" -> "From: a@b.c\nSubject: LF only\nContent-Type: text/plain; charset=utf-8\n\nZeile 1\nZeile 2\n"
      )
      messages.foreach { (name, raw) =>
        println(s"$name:")
        val m = MimeParser.parse(raw.getBytes(ISO_8859_1), MimeCharsets.default)
        println(s"  subject: ${m.subject.fold("<none>")(text)}")
        println(s"  from: ${m.from.map(a => text(a.toString)).mkString(", ")}")
        structure(m.root, 1)
        println(s"  defects: ${m.defects.map(_.toString).mkString(", ")}")
      }
    },
    "read-encoded-words" -> { () =>
      val cs = MimeCharsets.default
      Seq(
        "=?UTF-8?B?R3LDvMOfZQ==?=",
        "=?iso-8859-1?Q?Gr=FC=DFe_aus_K=F6ln?=",
        "=?utf-8?Q?Gr=C3?= =?utf-8?Q?=BC=C3=9Fe?=",
        "a =?utf-8?q?b?=  =?utf-8?q?c?= d",
        "=?utf-8*de?q?x?=",
        "no =?word",
        "=?utf-7?Q?+AOQ-?="
      ).foreach(s => println(s"${text(s)} -> ${text(HeaderText.decode(s, cs))}"))
      Seq("Grüße", "日本語", "a" * 80, "plain").foreach { s =>
        val words = HeaderText.encodeWords(s)
        println(s"${text(s.take(20))} -> ${words.mkString(" ")}")
        if HeaderText.decode(words.mkString(" "), cs) != s then println(s"FAIL round trip of ${text(s.take(20))}")
      }
    }
  )
