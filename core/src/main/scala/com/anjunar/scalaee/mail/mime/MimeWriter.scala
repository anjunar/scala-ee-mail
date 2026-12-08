package com.anjunar.scalaee.mail.mime

import com.anjunar.scalaee.mail.{Body, Mail, MailDate, MailException, MailTime, Mailbox}
import com.anjunar.scalaee.mail.charset.CharsetLabels.lower

import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}

/** How a message is written (docs/ARCHITECTURE.md 6). `utf8Headers`: raw UTF-8 in header fields (RFC 6532), which
  * only a server offering SMTPUTF8 may receive; the SMTP client sets it when it has to (8.5), otherwise text beyond
  * ASCII goes into encoded words and an address beyond ASCII is refused. `clock` gives the `Date` of a mail without
  * one; `random` the boundaries and the `Message-ID` of a mail without one; `messageIdDomain` the right side of a
  * generated `Message-ID` (default: the domain of `from`). Tests set `clock` and `random` and get the same bytes on
  * every platform.
  */
final case class WriteOptions(
    utf8Headers: Boolean = false,
    clock: () => MailTime = () => MailTime.now(),
    random: scala.util.Random = WriteOptions.random,
    messageIdDomain: Option[String] = None
)

object WriteOptions:
  /** Shared by every default [[WriteOptions]]: `java.util.Random` is safe for several threads. Seeded by the platform;
    * a boundary and a `Message-ID` need to be unique, not secret (6.6).
    */
  val random: scala.util.Random = new scala.util.Random()

/** The writer (docs/ARCHITECTURE.md 6): a [[Mail]] to bytes of RFC 5322 with MIME (RFC 2045 to 2047, 2183, 2231,
  * 2387), every line ending in CRLF and at most 998 octets, header lines folded at 78 characters where they can be.
  * Text is written as UTF-8 in 7bit, quoted-printable or base64, whichever keeps it readable and 7-bit (6.4); other
  * bytes in base64. Input that would make a wrong message is refused with a [[MailException]] (`Invalid`): a line
  * break in a header value, a mailbox [[Mailbox.check]] refuses, a header field the writer writes itself.
  */
object MimeWriter:
  /** Header fields the writer writes from the mail's own members; `Mail.headers` may not name them. */
  private val owned = Set("date", "from", "sender", "reply-to", "to", "cc", "bcc", "message-id", "in-reply-to",
    "references", "subject", "mime-version", "content-type", "content-transfer-encoding", "content-disposition",
    "content-id", "content-description", "return-path", "received")

  /** The mail with its `Date` and `Message-ID` set where they are missing, as [[write]] sets them (6.6): the clock's
    * time, a generated identifier. Written twice, the result gives the same header fields, so that an application can
    * store it and retry with the same `Message-ID` (8.5). A given `Message-ID` is checked and put in angle brackets.
    */
  def prepare(mail: Mail, options: WriteOptions = WriteOptions()): Mail =
    if mail == null then MailException.invalid("mail", "null")
    val date = mail.date.getOrElse(options.clock())
    val id   = mail.messageId match
      case Some(text) => messageId("Message-ID", text)
      case None        => generatedId(mail, date, options)
    if mail.date.contains(date) && mail.messageId.contains(id) then mail else mail.copy(date = Some(date), messageId = Some(id))

  def write(mail0: Mail, options: WriteOptions = WriteOptions()): Array[Byte] =
    val mail = prepare(mail0, options)
    val utf8 = options.utf8Headers
    val out  = Bytes(4096)
    val date = mail.date.get
    out.ascii(fold("Date", spaced(MailDate.format(date.epochMillis, date.offsetMinutes))))
    out.text(fold("From", addresses("From", Seq(mail.from), utf8)))
    mail.sender.foreach(s => out.text(fold("Sender", addresses("Sender", Seq(s), utf8))))
    if mail.replyTo.nonEmpty then out.text(fold("Reply-To", addresses("Reply-To", mail.replyTo, utf8)))
    if mail.to.nonEmpty then out.text(fold("To", addresses("To", mail.to, utf8)))
    if mail.cc.nonEmpty then out.text(fold("Cc", addresses("Cc", mail.cc, utf8)))
    mail.bcc.foreach(m => check("Bcc", m, utf8)) // checked, never written
    out.ascii(fold("Message-ID", Vector(mail.messageId.get)))
    if mail.inReplyTo.nonEmpty then out.ascii(fold("In-Reply-To", mail.inReplyTo.map(messageId("In-Reply-To", _)).toVector))
    if mail.references.nonEmpty then out.ascii(fold("References", mail.references.map(messageId("References", _)).toVector))
    if mail.subject != null && mail.subject.nonEmpty then out.text(fold("Subject", unstructured("Subject", mail.subject, utf8)))
    mail.headers.foreach { (name, value) =>
      if name == null || name.isEmpty || !name.forall(c => c > ' ' && c < 0x7f && c != ':') then MailException.invalid("header name", String.valueOf(name))
      if owned.contains(lower(name)) then MailException.invalid("header name", s"$name is written from the mail's own members")
      out.text(fold(name, unstructured(name, if value == null then "" else value, utf8)))
    }
    out.ascii("MIME-Version: 1.0\r\n")
    val (headers, content) = entity(mail.body, options, utf8)
    headers.foreach(out.text)
    out.ascii("\r\n")
    out.bytes(content)
    // The message ends with a line break; a text that ends with one keeps it as its own (6.4).
    if content.nonEmpty && !endsWithCrlf(content) then out.ascii("\r\n")
    out.result

  // --- Entities (6.2, 6.4) -------------------------------------------------------------------------------------------

  /** An entity's header lines (folded, each ending in CRLF) and its content. A text keeps the line break at its end as
    * its own (in a multipart the CRLF before the delimiter is the delimiter's, RFC 2046 5.1.1); every other content ends
    * without one.
    */
  private def entity(body: Body, options: WriteOptions, utf8: Boolean): (Vector[String], Array[Byte]) = body match
    case null => MailException.invalid("body", "null")

    case Body.Text(text, subtype) =>
      if subtype == null || !Parameters.isToken(subtype) then MailException.invalid("text subtype", String.valueOf(subtype))
      val bytes = canonical(if text == null then "" else text)
      val cte   = textEncoding(bytes)
      val content = cte match
        case "7bit"             => bytes
        case "quoted-printable" => TransferEncoding.encodeQuotedPrintable(bytes)
        case _                  => TransferEncoding.encodeBase64(bytes)
      (Vector(fold("Content-Type", Vector(s"text/${lower(subtype)};", "charset=UTF-8")), s"Content-Transfer-Encoding: $cte\r\n"), content)

    case Body.Bytes(mimeType, data, filename, disposition, contentId, description) =>
      val ct = parseType(mimeType)
      if ct.isMultipart || ct.isMessage then MailException.invalid("content type", s"$mimeType: use Body.Multipart or Body.Message")
      val headers = Vector.newBuilder[String]
      headers += fold("Content-Type", typeParts(ct, filename.map("name" -> _)))
      headers += "Content-Transfer-Encoding: base64\r\n"
      dispositionHeader(disposition, filename).foreach(headers += _)
      contentId.foreach(c => headers += fold("Content-ID", Vector(messageId("Content-ID", c))))
      description.filter(_.nonEmpty).foreach(d => headers += fold("Content-Description", unstructured("Content-Description", d, utf8)))
      (headers.result(), TransferEncoding.encodeBase64(if data == null then Array.emptyByteArray else data))

    case Body.Message(bytes, filename) =>
      if bytes == null then MailException.invalid("embedded message", "null")
      val canonicalBytes = crlf(bytes)
      if longLine(canonicalBytes) then MailException.invalid("embedded message", "a line longer than 998 octets")
      val eightBit = canonicalBytes.exists(_ < 0)
      val headers = Vector.newBuilder[String]
      headers += fold("Content-Type", typeParts(ContentType("message", "rfc822", Map.empty), filename.map("name" -> _)))
      headers += s"Content-Transfer-Encoding: ${if eightBit then "8bit" else "7bit"}\r\n"
      dispositionHeader(filename.map(_ => "attachment"), filename).foreach(headers += _)
      (headers.result(), stripFinalCrlf(canonicalBytes))

    case Body.Multipart(subtype, parts) =>
      if subtype == null || !Parameters.isToken(subtype) then MailException.invalid("multipart subtype", String.valueOf(subtype))
      if parts == null || parts.isEmpty then MailException.invalid(s"multipart/$subtype", "no parts")
      val children = parts.map(p => entity(p, options, utf8)).map { (h, c) =>
        val b = Bytes(c.length + 256)
        h.foreach(b.text)
        b.ascii("\r\n")
        b.bytes(c)
        b.result
      }
      val boundary = newBoundary(children, options.random)
      val sub      = lower(subtype)
      val related  = if sub == "related" then Vector("type" -> rootType(parts.head)) else Vector.empty
      val params   = (related :+ ("boundary" -> boundary)).flatMap((n, v) => Parameters.encode(n, v))
      val content  = Bytes(children.map(_.length + boundary.length + 8).sum + 16)
      children.foreach { c =>
        content.ascii("--" + boundary + "\r\n")
        content.bytes(c)
        content.ascii("\r\n")
      }
      content.ascii("--" + boundary + "--")
      (Vector(fold("Content-Type", semicolons(s"multipart/$sub" +: params))), content.result)

  private def rootType(root: Body): String = root match
    case Body.Text(_, sub)          => s"text/${lower(sub)}"
    case Body.Bytes(t, _, _, _, _, _) => parseType(t).mimeType
    case Body.Multipart(sub, _)     => s"multipart/${lower(sub)}"
    case Body.Message(_, _)         => "message/rfc822"

  private def parseType(mimeType: String): ContentType =
    if mimeType == null || mimeType.exists(c => c == '\r' || c == '\n') then MailException.invalid("content type", String.valueOf(mimeType))
    val ct = ContentType.parse(mimeType, com.anjunar.scalaee.mail.charset.MimeCharsets.builtin)
      .getOrElse(MailException.invalid("content type", mimeType))
    if !Parameters.isToken(ct.primary) || !Parameters.isToken(ct.sub) then MailException.invalid("content type", mimeType)
    ct

  /** `type/sub;` and its parameters (the given ones, then `extra`), each piece ending in `;` but the last. */
  private def typeParts(ct: ContentType, extra: Option[(String, String)]): Vector[String] =
    val params = (ct.params.toVector.filterNot((n, _) => extra.exists(_._1 == n)) ++ extra.toVector)
      .flatMap((n, v) => Parameters.encode(n, v))
    semicolons(ct.mimeType +: params)

  private def dispositionHeader(disposition: Option[String], filename: Option[String]): Option[String] =
    disposition.orElse(filename.map(_ => "attachment")).map { d =>
      if !Parameters.isToken(d) then MailException.invalid("disposition", d)
      fold("Content-Disposition", semicolons(lower(d) +: filename.toVector.flatMap(Parameters.encode("filename", _))))
    }

  private def semicolons(parts: Vector[String]): Vector[String] =
    parts.zipWithIndex.map((p, i) => if i < parts.length - 1 then p + ";" else p)

  /** 6.4: 7bit when every octet is ASCII without NUL and no line is longer than 998 octets; otherwise quoted-printable
    * when fewer octets lie beyond ASCII than within it (as Jakarta Mail decides), base64 when more do.
    */
  private def textEncoding(bytes: Array[Byte]): String =
    var high = 0
    var nul  = false
    bytes.foreach(b => if b < 0 then high += 1 else if b == 0 then nul = true)
    if high == 0 && !nul && !longLine(bytes) then "7bit"
    else if high < bytes.length - high then "quoted-printable"
    else "base64"

  private def longLine(bytes: Array[Byte]): Boolean =
    var run = 0
    var i   = 0
    var long = false
    while !long && i < bytes.length do
      if bytes(i) == '\n' then run = 0
      else
        run += 1
        if run > 999 then long = true // 998 octets and the CR
      i += 1
    long

  /** Text as UTF-8 with every line break (CRLF, LF or CR) as CRLF. */
  private def canonical(text: String): Array[Byte] =
    val b = new StringBuilder(text.length + 16)
    var i = 0
    while i < text.length do
      val c = text.charAt(i)
      if c == '\r' then
        b.append("\r\n")
        if i + 1 < text.length && text.charAt(i + 1) == '\n' then i += 1
      else if c == '\n' then b.append("\r\n")
      else b.append(c)
      i += 1
    b.toString.getBytes(UTF_8)

  /** Bytes with every line break as CRLF. */
  private[mail] def crlf(src: Array[Byte]): Array[Byte] =
    val out = Bytes(src.length + 64)
    var i   = 0
    while i < src.length do
      val c = src(i)
      if c == '\r' then
        out.ascii("\r\n")
        if i + 1 < src.length && src(i + 1) == '\n' then i += 1
      else if c == '\n' then out.ascii("\r\n")
      else out.byte(c)
      i += 1
    out.result

  private def endsWithCrlf(b: Array[Byte]): Boolean = b.length >= 2 && b(b.length - 2) == '\r' && b(b.length - 1) == '\n'

  private def stripFinalCrlf(b: Array[Byte]): Array[Byte] =
    if endsWithCrlf(b) then java.util.Arrays.copyOf(b, b.length - 2) else b

  private val tokenChars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"

  private def token(random: scala.util.Random, n: Int): String =
    val b = new StringBuilder(n)
    var i = 0
    while i < n do { b.append(tokenChars.charAt(random.nextInt(tokenChars.length))); i += 1 }
    b.toString

  /** 6.6: `=_` and 24 random letters and digits. `=_` occurs neither in base64 nor in quoted-printable; a boundary
    * that occurs in a child anyway (a 7bit text or an embedded message that holds it) is drawn again.
    */
  private def newBoundary(children: Seq[Array[Byte]], random: scala.util.Random): String =
    var b = "=_" + token(random, 24)
    while children.exists(c => contains(c, ("--" + b).getBytes(ISO_8859_1))) do b = "=_" + token(random, 24)
    b

  private def contains(hay: Array[Byte], needle: Array[Byte]): Boolean =
    var i     = 0
    var found = false
    while !found && i + needle.length <= hay.length do
      var k = 0
      while k < needle.length && hay(i + k) == needle(k) do k += 1
      if k == needle.length then found = true
      i += 1
    found

  /** 6.6: `<time.random@domain>`, the time in base 36, 16 random letters and digits. */
  private def generatedId(mail: Mail, date: MailTime, options: WriteOptions): String =
    options.messageIdDomain.foreach { d =>
      if d.isEmpty || !d.forall(c => (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '.')
      then MailException.invalid("messageIdDomain", d)
    }
    val domain = options.messageIdDomain
      .orElse(Option(mail.from).map(_.domain).filter(d => d.nonEmpty && Mailbox.ascii(d) && !d.startsWith("[")))
      .getOrElse("localhost")
    val millis = date.epochMillis
    s"<${java.lang.Long.toString(math.max(0L, millis), 36)}.${token(options.random, 16)}@$domain>"

  /** A message identifier (RFC 5322 3.6.4) as given, angle brackets added when missing: printable ASCII without
    * spaces, brackets or a second `@` outside its parts, at most 250 characters.
    */
  private def messageId(field: String, text: String): String =
    if text == null then MailException.invalid(field, "null")
    val s     = text.trim
    val inner = if s.startsWith("<") && s.endsWith(">") && s.length >= 2 then s.substring(1, s.length - 1) else s
    if inner.isEmpty then MailException.invalid(field, "empty")
    if inner.length > 250 then MailException.invalid(field, "longer than 250 characters")
    if !inner.forall(c => c > ' ' && c < 0x7f && c != '<' && c != '>' && c != '"' && c != '\\' && c != '(' && c != ')' && c != ',')
    then MailException.invalid(field, s"'$text' is no message identifier")
    s"<$inner>"

  // --- Header fields (6.3) -------------------------------------------------------------------------------------------

  private def check(field: String, m: Mailbox, utf8: Boolean): Mailbox =
    Mailbox.check(m) match
      case Left(reason) => MailException.invalid(field, reason)
      case Right(ok) =>
        if !utf8 && !ok.isAsciiAddress then MailException.invalid(field, s"${ok.address} needs SMTPUTF8 (RFC 6531, 6532)")
        ok

  /** The pieces of an address list: each mailbox's display name (as atoms, a quoted string or encoded words) and its
    * address in angle brackets, a comma after every mailbox but the last. Folding happens between pieces.
    */
  private def addresses(field: String, mailboxes: Seq[Mailbox], utf8: Boolean): Vector[String] =
    val out = Vector.newBuilder[String]
    mailboxes.zipWithIndex.foreach { (m0, i) =>
      val m     = check(field, m0, utf8)
      val comma = if i < mailboxes.length - 1 then "," else ""
      m.name.map(_.trim).filter(_.nonEmpty) match
        case None => out += m.address + comma
        case Some(name) =>
          phrase(name, utf8).foreach(out += _)
          out += s"<${m.address}>$comma"
    }
    out.result()

  private def atext(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || "!#$%&'*+-/=?^_`{|}~".indexOf(c) >= 0

  /** A display name: atoms when it is ASCII words of atext; a quoted string when it is other printable ASCII (or any
    * text in UTF-8 mode); encoded words otherwise (RFC 2047 5 (3)).
    */
  private def phrase(name: String, utf8: Boolean): Vector[String] =
    if name.exists(c => c < ' ' || c == 0x7f) then MailException.invalid("display name", "control characters")
    val words = spaced(name)
    if words.forall(w => w.nonEmpty && w.forall(atext)) && !name.contains("=?") then words
    else if (utf8 || name.forall(_ < 0x7f)) && !name.contains("=?") && name.length < 900 then
      Vector("\"" + name.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
    else HeaderText.encodeWords(name, phrase = true)

  /** Unstructured text (RFC 5322 3.2.5): its words as they are when it is ASCII (or UTF-8 mode) without anything that
    * reads as an encoded word and without a word too long for a line; encoded words otherwise.
    */
  private def unstructured(field: String, text: String, utf8: Boolean): Vector[String] =
    if text.exists(c => c == '\r' || c == '\n') then MailException.invalid(field, "line break in a header value")
    if text.exists(c => (c < ' ' && c != '\t') || c == 0x7f) then MailException.invalid(field, "control characters")
    val words = spaced(text)
    val plain = (utf8 || text.forall(_ < 0x80)) && !text.contains("=?") && words.forall(w => Mailbox.utf8Length(w) <= 900)
    if plain then words else HeaderText.encodeWords(text)

  /** Splits at single spaces; joining the pieces with one space gives the text back. */
  private def spaced(s: String): Vector[String] =
    val out  = Vector.newBuilder[String]
    var from = 0
    var at   = s.indexOf(' ')
    while at >= 0 do
      out += s.substring(from, at)
      from = at + 1
      at = s.indexOf(' ', from)
    out += s.substring(from)
    out.result()

  /** `Name: p1 p2 …` with a line break before a piece where the line would pass 78 characters (RFC 5322 2.2.3); every
    * line but the first starts with the space that separated the pieces. Ends in CRLF.
    */
  private[mime] def fold(name: String, parts: Vector[String]): String =
    val b    = new StringBuilder(name.length + parts.map(_.length + 1).sum + 8)
    var line = name.length + 1
    b.append(name).append(':')
    parts.foreach { p =>
      val width = Mailbox.utf8Length(p) + 1
      if line + width > 78 && line > name.length + 1 then
        b.append("\r\n")
        line = 0
      b.append(' ').append(p)
      line += width
    }
    b.append("\r\n").toString

  /** A growing byte buffer without the locks of ByteArrayOutputStream. */
  private final class Bytes(capacity: Int):
    private var a = new Array[Byte](math.max(64, capacity))
    private var n = 0
    private def room(k: Int): Unit =
      if n + k > a.length then a = java.util.Arrays.copyOf(a, math.max(a.length * 2, n + k))
    def byte(v: Byte): Unit = { room(1); a(n) = v; n += 1 }
    def bytes(src: Array[Byte]): Unit =
      room(src.length)
      System.arraycopy(src, 0, a, n, src.length)
      n += src.length
    def ascii(s: String): Unit = bytes(s.getBytes(ISO_8859_1))
    def text(s: String): Unit  = bytes(s.getBytes(UTF_8))
    def length: Int            = n
    def result: Array[Byte]    = if n == a.length then a else java.util.Arrays.copyOf(a, n)
