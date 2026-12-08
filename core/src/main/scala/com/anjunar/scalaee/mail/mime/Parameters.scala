package com.anjunar.scalaee.mail.mime

import com.anjunar.scalaee.mail.charset.CharsetLabels.lower
import com.anjunar.scalaee.mail.charset.MimeCharsets

import java.nio.charset.StandardCharsets

/** `Content-Type` (RFC 2045) and `Content-Disposition` (RFC 2183) with their parameters, including RFC 2231 (continued,
  * charset-tagged, percent-encoded values). Lenient: an unquoted value may hold spaces up to the next `;`, a quoted
  * value may hold encoded words (RFC 2047 where RFC 2231 belongs, as Outlook writes file names), comments are skipped,
  * names are case-insensitive.
  */
final case class ContentType(primary: String, sub: String, params: Map[String, String]):
  def mimeType: String                  = s"$primary/$sub"
  def param(name: String): Option[String] = params.get(lower(name))
  def isMultipart: Boolean              = primary == "multipart"
  def isText: Boolean                   = primary == "text"
  def isMessage: Boolean                = primary == "message" && (sub == "rfc822" || sub == "global")

object ContentType:
  /** The default (RFC 2045 5.2). Without a charset parameter, so that a text part can tell "none declared" from
    * "us-ascii declared"; [[MimePart.charset]] still reads it as us-ascii.
    */
  val textPlain: ContentType = ContentType("text", "plain", Map.empty)
  val message: ContentType   = ContentType("message", "rfc822", Map.empty)

  /** None when there is no usable `type/subtype`: the caller then takes the default (RFC 2045 5.2). */
  def parse(value: String, cs: MimeCharsets): Option[ContentType] =
    val semi  = Parameters.firstSemicolon(value)
    val head  = Parameters.stripComments(value.substring(0, semi)).trim
    val slash = head.indexOf('/')
    if slash <= 0 || slash == head.length - 1 then None
    else
      val primary = lower(head.substring(0, slash).trim)
      val sub     = lower(head.substring(slash + 1).trim)
      if primary.exists(c => c <= ' ') || sub.exists(c => c <= ' ') then None
      else Some(ContentType(primary, sub, Parameters.parse(value.substring(semi), cs)))

final case class Disposition(kind: String, params: Map[String, String]):
  def isAttachment: Boolean            = kind == "attachment"
  def filename: Option[String]         = params.get("filename")

object Disposition:
  def parse(value: String, cs: MimeCharsets): Disposition =
    val semi = Parameters.firstSemicolon(value)
    Disposition(lower(Parameters.stripComments(value.substring(0, semi)).trim), Parameters.parse(value.substring(semi), cs))

object Parameters:
  private[mime] def firstSemicolon(s: String): Int =
    var i = 0; var quoted = false
    while i < s.length && (quoted || s.charAt(i) != ';') do
      if s.charAt(i) == '"' then quoted = !quoted
      i += 1
    i

  private[mime] def stripComments(s: String): String =
    if !s.contains('(') then s
    else
      val b = new StringBuilder; var depth = 0; var quoted = false; var i = 0
      while i < s.length do
        val c = s.charAt(i)
        if quoted then { b.append(c); if c == '"' then quoted = false else if c == '\\' && i + 1 < s.length then { i += 1; b.append(s.charAt(i)) } }
        else if c == '"' && depth == 0 then { quoted = true; b.append(c) }
        else if c == '(' then depth += 1
        else if c == ')' && depth > 0 then depth -= 1
        else if depth == 0 then b.append(c)
        i += 1
      b.toString

  /** `; a=b; c="d"` as a map with lower-case names; RFC 2231 pieces joined and decoded. */
  def parse(s: String, cs: MimeCharsets): Map[String, String] =
    val raw = scala.collection.mutable.LinkedHashMap[String, (String, Boolean)]() // name -> (value, quoted)
    var i   = 0
    while i < s.length do
      while i < s.length && (s.charAt(i) == ';' || s.charAt(i) <= ' ') do i += 1
      val nameStart = i
      while i < s.length && s.charAt(i) != '=' && s.charAt(i) != ';' do i += 1
      val name = lower(stripComments(s.substring(nameStart, i)).trim)
      if i < s.length && s.charAt(i) == '=' then
        i += 1
        while i < s.length && (s.charAt(i) == ' ' || s.charAt(i) == '\t') do i += 1
        if i < s.length && s.charAt(i) == '"' then
          val b = new StringBuilder
          i += 1
          while i < s.length && s.charAt(i) != '"' do
            if s.charAt(i) == '\\' && i + 1 < s.length then i += 1
            b.append(s.charAt(i)); i += 1
          i += 1 // the closing quote; a missing one ends the value at the end of the field
          while i < s.length && s.charAt(i) != ';' do i += 1 // anything after the quote up to ';' is dropped
          if name.nonEmpty && !raw.contains(name) then raw(name) = (b.toString, true)
        else
          val start = i
          while i < s.length && s.charAt(i) != ';' do i += 1
          val v = stripComments(s.substring(start, i)).trim
          if name.nonEmpty && !raw.contains(name) then raw(name) = (v, false)
      else if name.nonEmpty && !raw.contains(name) then raw(name) = ("", false)
    rfc2231(raw, cs)

  /** Parameters already split into names and values, as IMAP's BODYSTRUCTURE gives them: RFC 2231 pieces joined and
    * decoded, encoded words in values decoded (8.4).
    */
  def fromPairs(pairs: Seq[(String, String)], cs: MimeCharsets): Map[String, String] =
    val raw = scala.collection.mutable.LinkedHashMap[String, (String, Boolean)]()
    pairs.foreach { (n, v) =>
      val name = lower(n)
      if name.nonEmpty && !raw.contains(name) then raw(name) = (v, true)
    }
    rfc2231(raw, cs)

  private def rfc2231(raw: scala.collection.mutable.LinkedHashMap[String, (String, Boolean)], cs: MimeCharsets): Map[String, String] =
    val plain  = Map.newBuilder[String, String]
    val pieces = scala.collection.mutable.LinkedHashMap[String, scala.collection.mutable.TreeMap[Int, (String, Boolean)]]()
    raw.foreach { case (name, (value, quoted)) =>
      val star    = name.indexOf('*')
      if star < 0 then plain += name -> (if quoted || value.contains("=?") then HeaderText.decode(value, cs) else value)
      else
        val base    = name.substring(0, star)
        val rest    = name.substring(star + 1)                 // "", "0", "0*", "1", "1*"
        val encoded = rest.endsWith("*") || rest.isEmpty
        val number  = rest.stripSuffix("*")
        val n       = if number.isEmpty then 0 else number.toIntOption.getOrElse(-1)
        if n >= 0 then pieces.getOrElseUpdate(base, scala.collection.mutable.TreeMap())(n) = (value, encoded)
    }
    val joined = pieces.map { (base, parts) =>
      // the first encoded piece names the charset: charset'language'value
      var charset = "us-ascii"
      val bytes   = java.io.ByteArrayOutputStream()
      var expect  = 0
      var gapless = true
      parts.foreach { case (n, (value, encoded)) =>
        if n != expect then gapless = false
        expect = n + 1
        if encoded then
          var v = value
          if n == 0 then
            val q1 = v.indexOf('\''); val q2 = if q1 >= 0 then v.indexOf('\'', q1 + 1) else -1
            if q1 >= 0 && q2 > q1 then { charset = if q1 > 0 then v.substring(0, q1) else charset; v = v.substring(q2 + 1) }
          percent(v, bytes)
        else { val b = value.getBytes(StandardCharsets.UTF_8); bytes.write(b, 0, b.length) }
      }
      base -> cs.decode(bytes.toByteArray, 0, bytes.size, if charset.isEmpty then "us-ascii" else charset)._1
    }
    val p = plain.result()
    p ++ joined // RFC 2231 wins over a plain value of the same name (Outlook sends both)

  private def percent(v: String, out: java.io.ByteArrayOutputStream): Unit =
    var i = 0
    while i < v.length do
      val c = v.charAt(i)
      def hex(k: Int) = Character.digit(v.charAt(k), 16)
      if c == '%' && i + 2 < v.length && hex(i + 1) >= 0 && hex(i + 2) >= 0 then
        out.write(hex(i + 1) * 16 + hex(i + 2)); i += 3
      else
        val b = String.valueOf(c).getBytes(StandardCharsets.UTF_8)
        out.write(b, 0, b.length); i += 1

  // --- Writing (docs/ARCHITECTURE.md 6.3) ----------------------------------------------------------------------------

  private def tchar(c: Char): Boolean = c > ' ' && c < 0x7f && "()<>@,;:\\\"/[]?=".indexOf(c) < 0

  /** A token (RFC 2045 5.1): a type, a subtype or a parameter name. */
  def isToken(s: String): Boolean = s.nonEmpty && s.forall(tchar)

  private val hex = "0123456789ABCDEF"

  /** One parameter as the pieces of a header, each `name=value` and at most about 70 characters where the value allows:
    * a token as it is, other ASCII as a quoted string, a value beyond ASCII, longer than 60 characters or with `=?` as
    * RFC 2231's `name*=UTF-8''…` in percent encoding, continued over `name*0*`, `name*1*` … when long. A line break
    * in the value is refused.
    */
  def encode(name: String, value: String): Vector[String] =
    if !isToken(name) then com.anjunar.scalaee.mail.MailException.invalid("parameter name", name)
    if value.exists(c => c == '\r' || c == '\n' || c == 0) then com.anjunar.scalaee.mail.MailException.invalid(s"$name parameter", "line break")
    val ascii = value.forall(c => c >= ' ' && c < 0x7f)
    // A quoted value with `=?` would be read as an encoded word by readers that decode them in quotes (Outlook writes
    // them there, and this library's reader decodes them, 5.3), so it is written in RFC 2231's form.
    if ascii && value.length <= 60 && !value.contains("=?") then
      if isToken(value) then Vector(s"$name=$value")
      else Vector(s"$name=\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
    else
      // RFC 2231 3 and 4: percent-encoded UTF-8 pieces of at most 60 characters; a character is never split, since
      // some readers decode each piece on its own.
      val pieces = Vector.newBuilder[String]
      val piece  = new StringBuilder
      var i      = 0
      while i < value.length do
        val n   = Character.charCount(value.codePointAt(i))
        val enc = new StringBuilder
        value.substring(i, i + n).getBytes(StandardCharsets.UTF_8).foreach { b =>
          val u = b & 0xff
          if u < 0x80 && tchar(u.toChar) && u != '%' && u != '*' && u != '\'' then enc.append(u.toChar)
          else enc.append('%').append(hex.charAt(u >>> 4)).append(hex.charAt(u & 15))
        }
        if piece.length + enc.length > 60 then { pieces += piece.toString; piece.clear() }
        piece.append(enc)
        i += n
      if piece.nonEmpty || value.isEmpty then pieces += piece.toString
      val ps = pieces.result()
      if ps.length == 1 then Vector(s"$name*=UTF-8''${ps.head}")
      else ps.zipWithIndex.map((p, i) => if i == 0 then s"$name*0*=UTF-8''$p" else s"$name*$i*=$p")
