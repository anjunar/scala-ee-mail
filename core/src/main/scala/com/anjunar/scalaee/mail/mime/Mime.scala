package com.anjunar.scalaee.mail.mime

import com.anjunar.scalaee.mail.{MailError, MailException, Mailbox}
import com.anjunar.scalaee.mail.charset.{CharsetLabels, MimeCharsets}
import com.anjunar.scalaee.mail.charset.CharsetLabels.lower

import java.nio.charset.StandardCharsets

/** Fixed limits for reading a message (B-M10): a message beyond them is refused, not read in part. */
final case class MimeLimits(maxHeaderBytes: Int = 1 << 20, maxFields: Int = 5000, maxDepth: Int = 32, maxParts: Int = 10000)

/** A header field as it arrived: its name and its raw value, unfolded (line breaks before whitespace removed). */
final case class HeaderField(name: String, raw: Array[Byte])

final class Headers(val fields: Vector[HeaderField], cs: MimeCharsets, fallback: String):
  /** The first field of that name, as characters (RFC 6532 or the fallback set), encoded words not decoded. */
  def raw(name: String): Option[String] =
    val n = lower(name)
    fields.find(f => lower(f.name) == n).map(f => HeaderText.chars(f.raw, fallback, cs).trim)

  def all(name: String): Vector[String] =
    val n = lower(name)
    fields.filter(f => lower(f.name) == n).map(f => HeaderText.chars(f.raw, fallback, cs).trim)

  /** An unstructured field (Subject, Comments) with encoded words decoded. */
  def text(name: String): Option[String] = raw(name).map(v => HeaderText.decode(v, cs))

  /** All address fields of that name (several `To` lines happen), parsed. */
  def addresses(name: String): Vector[Mailbox] = all(name).flatMap(Addresses.parse(_, cs))

/** What the reader had to forgive or could not read; the message is read all the same. */
enum Defect:
  case MissingBoundary(part: String)
  case MissingCloseDelimiter(part: String)
  case NoDelimiterFound(part: String)
  case MalformedHeaderLine(part: String)
  case NoHeaderSeparator(part: String)
  case UnknownCharset(part: String, label: String)
  case RepairedEncoding(part: String, encoding: String, places: Int)
  case UnknownTransferEncoding(part: String, encoding: String)

/** A part of a message (RFC 2045, 2046): headers, type, and either children (multipart), an embedded message
  * (message/rfc822) or a body. `path` is IMAP's part number ("1.2"), "" for the message itself. The body stays a range
  * of the source until it is asked for.
  */
final class MimePart private[mime] (
    val path: String,
    val headers: Headers,
    val contentType: ContentType,
    val disposition: Option[Disposition],
    val transferEncoding: String,
    val children: Vector[MimePart],
    val message: Option[MimePart],
    source: Array[Byte],
    bodyFrom: Int,
    bodyTo: Int,
    cs: MimeCharsets
):
  def isMultipart: Boolean = children.nonEmpty || contentType.isMultipart

  /** The body as sent, still transfer-encoded. */
  def rawBody: Array[Byte] = java.util.Arrays.copyOfRange(source, bodyFrom, bodyTo)

  /** The body after its Content-Transfer-Encoding, and how many places had to be repaired. */
  def decodedBody: TransferEncoding.Decoded = transferEncoding match
    case "base64"           => TransferEncoding.base64(source, bodyFrom, bodyTo)
    case "quoted-printable" => TransferEncoding.quotedPrintable(source, bodyFrom, bodyTo)
    case _                  => TransferEncoding.Decoded(rawBody, 0)

  def charset: String = contentType.param("charset").filter(_.nonEmpty).getOrElse("us-ascii")

  /** A text part as characters, in its declared set; `format=flowed` joined (RFC 3676). UTF-8 that is declared as
    * nothing, as ASCII or as Latin-1 is common; such a body is read as UTF-8 when it has bytes above 0x7F and all of
    * them form well-formed UTF-8, which Latin-1 text in practice never does.
    */
  def text: String =
    val bytes  = decodedBody.bytes
    val label  =
      if CharsetLabels.canonical(charset) == "windows-1252" && bytes.exists(_ < 0) && MimeCharsets.isUtf8(bytes, 0, bytes.length)
      then "utf-8"
      else charset
    val chars  = cs.decode(bytes, 0, bytes.length, label)._1
    if contentType.sub == "plain" && contentType.param("format").exists(f => lower(f) == "flowed") then
      Flowed.join(chars, contentType.param("delsp").exists(d => lower(d) == "yes"))
    else chars

  /** The file name: `filename` of the disposition, else `name` of the type (both with RFC 2231 and 2047 decoded). */
  def filename: Option[String] =
    disposition.flatMap(_.filename).orElse(contentType.param("name")).map(_.trim).filter(_.nonEmpty)

  def isAttachment: Boolean =
    disposition.exists(_.isAttachment) || (!contentType.isText && !isMultipart && message.isEmpty && filename.isDefined) ||
      (contentType.isText && disposition.exists(_.isAttachment))

  /** Every part of the tree, depth first, this one included; embedded messages are entered. */
  def walk: Vector[MimePart] = this +: (children.flatMap(_.walk) ++ message.toVector.flatMap(_.walk))

/** A whole message with the fields a list and a reading pane need (7, 8.7). */
final class MimeMessage(val root: MimePart, val defects: Vector[Defect]):
  def headers: Headers            = root.headers
  def subject: Option[String]     = headers.text("Subject")
  def from: Vector[Mailbox]       = headers.addresses("From")
  def to: Vector[Mailbox]         = headers.addresses("To")
  def cc: Vector[Mailbox]         = headers.addresses("Cc")
  def replyTo: Vector[Mailbox]    = headers.addresses("Reply-To")
  def messageId: Option[String]   = headers.raw("Message-ID")
  def date: Option[String]        = headers.raw("Date")

  /** The text to show and index: the plain part of the main body (in `alternative` the plain one, otherwise the first
    * inline text/plain), without entering attachments or embedded messages.
    */
  def plainText: Option[String] = body("plain").map(_.text)
  def htmlText: Option[String]  = body("html").map(_.text)

  private def body(sub: String): Option[MimePart] =
    def search(p: MimePart): Option[MimePart] =
      if p.message.isDefined && (p ne root) then None
      else if p.isMultipart then
        if p.contentType.sub == "alternative" then p.children.reverseIterator.flatMap(search).find(_.contentType.sub == sub)
          .orElse(p.children.iterator.flatMap(search).nextOption())
        else p.children.headOption.flatMap(search).filter(_.contentType.sub == sub)
          .orElse(p.children.iterator.filterNot(_.isAttachment).flatMap(search).find(_.contentType.sub == sub))
      else if p.contentType.isText && !p.isAttachment then Some(p)
      else None
    val main = root.message.getOrElse(root)
    search(if root.contentType.isMessage then main else root).filter(_.contentType.sub == sub)

  def attachments: Vector[MimePart] = root.walk.filter(_.isAttachment)

/** The reader (8.7). Tolerant of what circulates: LF without CR, a missing close delimiter, a missing boundary,
  * declared encodings that are wrong, raw 8-bit headers; every repair is a [[Defect]]. Works on the message in memory
  * with ranges into it; streaming is a later step.
  */
object MimeParser:
  def parse(bytes: Array[Byte], cs: MimeCharsets, limits: MimeLimits = MimeLimits(), fallback: String = "windows-1252"): MimeMessage =
    val p = MimeParser(bytes, cs, limits, fallback)
    val root = p.part("", 0, bytes.length, 0, ContentType.textPlain)
    MimeMessage(root, p.defects.result())

private final class MimeParser(src: Array[Byte], cs: MimeCharsets, limits: MimeLimits, fallback: String):
  val defects = Vector.newBuilder[Defect]
  private var parts = 0

  private def fail(what: String): Nothing = throw MailException(MailError.LimitExceeded(what, 0))

  /** The end of the line starting at `i`: the index of its LF, or `to`. */
  private def lineEnd(i: Int, to: Int): Int =
    var k = i
    while k < to && src(k) != '\n' do k += 1
    k

  /** Reads the header block of [from, to); returns the fields and where the body starts. */
  private def headerBlock(path: String, from: Int, to: Int): (Vector[HeaderField], Int) =
    val fields = Vector.newBuilder[HeaderField]
    var count  = 0
    var i      = from
    var body   = -1
    var name: String = null
    val value  = java.io.ByteArrayOutputStream()
    def close(): Unit =
      if name != null then
        fields += HeaderField(name, value.toByteArray)
        count += 1
        if count > limits.maxFields then fail("header fields")
      name = null
      value.reset()
    // a part that starts with a blank line has no headers
    while body < 0 && i < to do
      val e    = lineEnd(i, to)
      val stop = if e > i && src(e - 1) == '\r' then e - 1 else e
      if i - from > limits.maxHeaderBytes then fail("header bytes")
      if stop == i then { close(); body = math.min(e + 1, to) } // the empty line
      else if (src(i) == ' ' || src(i) == '\t') && name != null then
        value.write(src, i, stop - i) // unfolding: the line break goes, the whitespace stays
      else
        var c = i
        while c < stop && src(c) != ':' && src(c) > ' ' do c += 1
        var d = c
        while d < stop && (src(d) == ' ' || src(d) == '\t') do d += 1 // "Subject :" happens
        if d < stop && src(d) == ':' && c > i then
          close()
          name = String(src, i, c - i, StandardCharsets.ISO_8859_1)
          var v = d + 1
          while v < stop && (src(v) == ' ' || src(v) == '\t') do v += 1
          value.write(src, v, stop - v)
        else if i == from && count == 0 && name == null then
          body = from // no header at all: the whole part is body
          defects += Defect.NoHeaderSeparator(path)
        else if src(i) == '-' && i + 1 < stop && src(i + 1) == '-' then
          // a delimiter line where a header should be: headers end here (a part without the blank line)
          close(); body = i; defects += Defect.NoHeaderSeparator(path)
        else defects += Defect.MalformedHeaderLine(path)
      if body < 0 then i = e + 1
    if body < 0 then
      close()
      if i >= to && to > from then defects += Defect.NoHeaderSeparator(path)
      body = to
    (fields.result(), body)

  def part(path: String, from: Int, to: Int, depth: Int, default: ContentType): MimePart =
    parts += 1
    if parts > limits.maxParts then fail("parts")
    if depth > limits.maxDepth then fail("depth")
    val (fields, bodyFrom) = headerBlock(path, from, to)
    val headers            = Headers(fields, cs, fallback)
    val declared           = headers.raw("Content-Type").flatMap(ContentType.parse(_, cs))
    var ct                 = declared.getOrElse(default)
    val cte                = headers.raw("Content-Transfer-Encoding").map(v => lower(Parameters.stripComments(v).trim)).getOrElse("7bit")
    val enc =
      if Set("7bit", "8bit", "binary", "base64", "quoted-printable").contains(cte) then cte
      else
        if cte == "x-uuencode" || cte == "uuencode" then () // read as is; uuencode is a later step
        defects += Defect.UnknownTransferEncoding(path, cte)
        "8bit"
    val disposition = headers.raw("Content-Disposition").map(Disposition.parse(_, cs))
    def leaf(t: ContentType) =
      MimePart(path, headers, t, disposition, enc, Vector.empty, None, src, bodyFrom, to, cs)

    if ct.isMultipart then
      ct.param("boundary").filter(_.nonEmpty) match
        case None =>
          defects += Defect.MissingBoundary(path)
          leaf(ContentType.textPlain)
        case Some(boundary) =>
          val ranges = split(path, boundary, bodyFrom, to)
          if ranges.isEmpty then
            defects += Defect.NoDelimiterFound(path)
            leaf(ContentType.textPlain)
          else
            val childDefault = if ct.sub == "digest" then ContentType.message else ContentType.textPlain
            val kids = ranges.zipWithIndex.map { case ((a, b), k) =>
              val p = if path.isEmpty then (k + 1).toString else s"$path.${k + 1}"
              part(p, a, b, depth + 1, childDefault)
            }
            MimePart(path, headers, ct, disposition, enc, kids, None, src, bodyFrom, to, cs)
    else if ct.isMessage && (enc == "7bit" || enc == "8bit" || enc == "binary") then
      val inner = part(if path.isEmpty then "1" else path, bodyFrom, to, depth + 1, ContentType.textPlain)
      MimePart(path, headers, ct, disposition, enc, Vector.empty, Some(inner), src, bodyFrom, to, cs)
    else leaf(ct)

  /** The ranges of the body parts between `--boundary` lines (RFC 2046 5.1.1): a delimiter is a line that starts with
    * `--` and the boundary, followed by optional whitespace or `--` (close). The CRLF before a delimiter belongs to it.
    */
  private def split(path: String, boundary: String, from: Int, to: Int): Vector[(Int, Int)] =
    val b      = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1)
    val out    = Vector.newBuilder[(Int, Int)]
    var i      = from
    var start  = -1 // start of the current part's content
    var closed = false
    var found  = false
    while i < to && !closed do
      val e = lineEnd(i, to)
      if e - i >= b.length && matches(b, i) then
        val after = i + b.length
        val isClose = after + 1 < e && src(after) == '-' && src(after + 1) == '-'
        // only whitespace (or the close) may follow on the line
        var k = if isClose then after + 2 else after
        while k < e && (src(k) == ' ' || src(k) == '\t' || src(k) == '\r') do k += 1
        if k == e then
          found = true
          if start >= 0 then
            var end = i
            if end > start && src(end - 1) == '\n' then end -= 1
            if end > start && src(end - 1) == '\r' then end -= 1
            out += ((start, math.max(start, end)))
          if isClose then closed = true else start = math.min(e + 1, to)
      i = e + 1
    if found && !closed then
      defects += Defect.MissingCloseDelimiter(path)
      if start >= 0 && start <= to then out += ((start, to))
    out.result()

  private def matches(b: Array[Byte], at: Int): Boolean =
    var k = 0
    while k < b.length && src(at + k) == b(k) do k += 1
    k == b.length

/** `format=flowed` (RFC 3676): a line ending in a space continues on the next (with `delsp=yes` the space goes); quote
  * depth comes from leading `>`; a leading space is stuffing and goes. The signature line `-- ` is never joined.
  */
object Flowed:
  def join(text: String, delsp: Boolean): String =
    // by hand, not String.split: no regular expressions in the core (5.3)
    val lines = Vector.newBuilder[String]
    var from  = 0
    while from <= text.length do
      val lf  = text.indexOf('\n', from)
      val end = if lf < 0 then text.length else lf
      lines += text.substring(from, if end > from && text.charAt(end - 1) == '\r' then end - 1 else end)
      from = end + 1
    val out   = new StringBuilder
    var open  = false // the previous line was soft and continues
    var openDepth = 0
    lines.result().foreach { raw =>
      var depth = 0
      while depth < raw.length && raw.charAt(depth) == '>' do depth += 1
      var line = raw.substring(depth)
      if line.startsWith(" ") then line = line.substring(1)
      val soft = line.endsWith(" ") && line != "-- "
      if open && depth == openDepth then () else if open then out.append("\n")
      if !open || depth != openDepth then out.append(">" * depth + (if depth > 0 then " " else ""))
      out.append(if soft && delsp then line.dropRight(1) else line)
      if !soft then out.append("\n")
      open = soft
      openDepth = depth
    }
    val s = out.toString
    if s.endsWith("\n") && !text.endsWith("\n") then s.dropRight(1) else s
