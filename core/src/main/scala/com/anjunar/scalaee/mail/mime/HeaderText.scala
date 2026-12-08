package com.anjunar.scalaee.mail.mime

import com.anjunar.scalaee.mail.charset.{CharsetLabels, MimeCharsets}

import java.nio.charset.StandardCharsets

/** Text in header fields: raw bytes to characters (RFC 6532: UTF-8 is allowed; anything else that is not ASCII is read
  * in the fallback set), then encoded words (RFC 2047). Lenient where senders are: an encoded word glued to text is
  * decoded too, a word split in the middle of a multi-byte character is joined with its neighbour of the same set
  * before decoding, and the whitespace between two encoded words disappears.
  */
object HeaderText:
  /** The raw bytes of a field value as characters. */
  def chars(raw: Array[Byte], fallback: String, cs: MimeCharsets): String =
    var ascii = true
    var i     = 0
    while ascii && i < raw.length do { if raw(i) < 0 then ascii = false; i += 1 }
    if ascii then String(raw, StandardCharsets.ISO_8859_1)
    else if MimeCharsets.isUtf8(raw, 0, raw.length) then String(raw, StandardCharsets.UTF_8)
    else cs.decode(raw, 0, raw.length, fallback)._1

  private final case class Word(charset: String, bytes: Array[Byte])

  /** Finds an encoded word starting at `at` ("=?"); its end index (after "?=") and content, or None. */
  private def word(s: String, at: Int): Option[(Int, Word)] =
    val q1 = s.indexOf('?', at + 2)
    if q1 < 0 || q1 + 2 >= s.length || s.charAt(q1 + 2) != '?' then None
    else
      val enc = s.charAt(q1 + 1)
      val end = s.indexOf("?=", q1 + 3)
      if end < 0 || (enc != 'B' && enc != 'b' && enc != 'Q' && enc != 'q') then None
      else
        val label   = s.substring(at + 2, q1)
        val charset = label.indexOf('*') match // RFC 2231 language suffix
          case -1 => label
          case k  => label.substring(0, k)
        if charset.isEmpty || charset.exists(c => c <= ' ' || c == '?' || c == '=') then None
        else
          val payload = s.substring(q1 + 3, end).getBytes(StandardCharsets.ISO_8859_1)
          val bytes =
            if enc == 'B' || enc == 'b' then TransferEncoding.base64(payload, 0, payload.length).bytes
            else TransferEncoding.quotedPrintable(payload, 0, payload.length, header = true).bytes
          Some((end + 2, Word(charset, bytes)))

  /** Decodes every encoded word in `s` (RFC 2047, leniently as above). */
  def decode(s: String, cs: MimeCharsets): String =
    if !s.contains("=?") then s
    else
      val out     = new StringBuilder(s.length)
      var i       = 0
      var pending = Option.empty[Word] // the last encoded word, kept to join with a following one
      var gap     = new StringBuilder  // whitespace since the last encoded word
      def flushWord(): Unit = pending.foreach { w => out.append(cs.decode(w.bytes, 0, w.bytes.length, w.charset)._1) }
      while i < s.length do
        val c = s.charAt(i)
        if c == '=' && i + 1 < s.length && s.charAt(i + 1) == '?' then
          word(s, i) match
            case Some((end, w)) =>
              pending match
                case Some(p) if CharsetLabelsEq(p.charset, w.charset) => pending = Some(Word(p.charset, p.bytes ++ w.bytes))
                case Some(_) => flushWord(); pending = Some(w)
                case None    => out.append(gap); pending = Some(w)
              gap = new StringBuilder
              i = end
            case None =>
              flushWord(); pending = None; out.append(gap); gap = new StringBuilder
              out.append(c); i += 1
        else if (c == ' ' || c == '\t' || c == '\r' || c == '\n') && pending.isDefined then
          gap.append(c); i += 1
        else
          flushWord(); pending = None; out.append(gap); gap = new StringBuilder
          out.append(c); i += 1
      flushWord()
      out.append(gap)
      out.toString

  private def CharsetLabelsEq(a: String, b: String): Boolean =
    CharsetLabels.canonical(a) == CharsetLabels.canonical(b)

  // --- Writing (docs/ARCHITECTURE.md 6.3) ----------------------------------------------------------------------------

  /** Whether `c` may stand for itself in the Q encoding (RFC 2047 4.2, 5): in a phrase only letters, digits and
    * `!*+-/`; elsewhere any printable ASCII but `=`, `?` and `_`. A space becomes `_` in both.
    */
  private def qSafe(b: Int, phrase: Boolean): Boolean =
    if phrase then (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z') || (b >= '0' && b <= '9') || "!*+-/".indexOf(b) >= 0
    else b > ' ' && b < 0x7f && b != '=' && b != '?' && b != '_'

  private val hex = "0123456789ABCDEF"

  /** `text` as encoded words of UTF-8 (RFC 2047), each at most 75 characters, in Q or B, whichever is shorter for the
    * whole text. A character is never split between two words. `phrase`: the words stand in a display name (5 (3)).
    */
  def encodeWords(text: String, phrase: Boolean = false): Vector[String] =
    val bytes  = text.getBytes(StandardCharsets.UTF_8)
    var qCost  = 0
    bytes.foreach(b => qCost += (if b == ' ' || qSafe(b & 0xff, phrase) then 1 else 3))
    val q      = qCost <= (bytes.length + 2) / 3 * 4
    val prefix = if q then "=?UTF-8?Q?" else "=?UTF-8?B?"
    val words  = Vector.newBuilder[String]
    val word   = new StringBuilder
    val chunk  = java.io.ByteArrayOutputStream()
    def close(): Unit =
      if q then { if word.nonEmpty then words += prefix + word.toString + "?="; word.clear() }
      else if chunk.size > 0 then { words += prefix + TransferEncoding.base64Line(chunk.toByteArray) + "?="; chunk.reset() }
    var i = 0
    while i < text.length do
      val cp  = text.codePointAt(i)
      val n   = Character.charCount(cp)
      val enc = text.substring(i, i + n).getBytes(StandardCharsets.UTF_8)
      if q then
        val piece = new StringBuilder
        enc.foreach { b =>
          val u = b & 0xff
          if u == ' ' then piece.append('_')
          else if qSafe(u, phrase) then piece.append(u.toChar)
          else piece.append('=').append(hex.charAt(u >>> 4)).append(hex.charAt(u & 15))
        }
        if word.length + piece.length > 75 - 12 then close()
        word.append(piece)
      else
        if chunk.size + enc.length > 45 then close()
        chunk.write(enc, 0, enc.length)
      i += n
    close()
    words.result()
