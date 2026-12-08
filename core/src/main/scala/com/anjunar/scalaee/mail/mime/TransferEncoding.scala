package com.anjunar.scalaee.mail.mime

/** Content-Transfer-Encoding (RFC 2045), read leniently as mail clients do: base64 skips what is not in its alphabet
  * and stops at padding; quoted-printable keeps a `=` that starts no valid escape, accepts lower-case hex and bare LF.
  * Both count what they had to forgive, so the comparison with the reference can tell repair from reading.
  */
object TransferEncoding:
  private val values: Array[Int] =
    val v = Array.fill(256)(-1)
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".zipWithIndex.foreach((c, i) => v(c) = i)
    v('-') = 62; v('_') = 63 // the URL-safe alphabet, which some senders use
    v

  final case class Decoded(bytes: Array[Byte], repaired: Int)

  /** A growing byte buffer without the locks of ByteArrayOutputStream, which are paid per byte. */
  private final class Buf(capacity: Int):
    private var a = new Array[Byte](math.max(16, capacity))
    private var n = 0
    def write(b: Int): Unit =
      if n == a.length then a = java.util.Arrays.copyOf(a, a.length * 2)
      a(n) = b.toByte
      n += 1
    def result: Array[Byte] = if n == a.length then a else java.util.Arrays.copyOf(a, n)

  def base64(src: Array[Byte], from: Int, to: Int): Decoded =
    val out      = Buf(((to - from) * 3) / 4 + 3)
    var acc      = 0
    var bits     = 0
    var i        = from
    var repaired = 0
    var done     = false
    while i < to && !done do
      val c = src(i) & 0xff
      if c == '=' then done = true
      else
        val v = values(c)
        if v >= 0 then
          acc = (acc << 6) | v
          bits += 6
          if bits >= 8 then
            bits -= 8
            out.write((acc >>> bits) & 0xff)
        else if c != '\r' && c != '\n' && c != ' ' && c != '\t' then repaired += 1
      i += 1
    if bits >= 6 then repaired += 1 // a dangling sextet: the sender cut the data
    Decoded(out.result, repaired)

  private def hex(c: Int): Int =
    if c >= '0' && c <= '9' then c - '0'
    else if c >= 'A' && c <= 'F' then c - 'A' + 10
    else if c >= 'a' && c <= 'f' then c - 'a' + 10
    else -1

  /** Quoted-printable; `header` is the Q encoding of RFC 2047, where `_` is a space. */
  def quotedPrintable(src: Array[Byte], from: Int, to: Int, header: Boolean = false): Decoded =
    val out      = Buf(to - from + 2)
    var i        = from
    var repaired = 0
    var pending  = 0 // spaces and tabs seen but not yet written: dropped at a line end (RFC 2045 rule 3)
    var pendFrom = 0
    def flush(): Unit = { var k = 0; while k < pending do { out.write(src(pendFrom + k)); k += 1 }; pending = 0 }
    while i < to do
      val c = src(i) & 0xff
      if (c == ' ' || c == '\t') && !header then
        if pending == 0 then pendFrom = i
        pending += 1
        i += 1
      else if c == '\r' || c == '\n' then
        pending = 0
        if c == '\r' && i + 1 < to && src(i + 1) == '\n' then i += 1
        out.write('\r'); out.write('\n')
        i += 1
      else
        flush()
        if c == '=' then
          if i + 1 < to && (src(i + 1) == '\r' || src(i + 1) == '\n') then // soft line break
            i += 2
            if src(i - 1) == '\r' && i < to && src(i) == '\n' then i += 1
          else if i + 2 < to && hex(src(i + 1) & 0xff) >= 0 && hex(src(i + 2) & 0xff) >= 0 then
            out.write(hex(src(i + 1) & 0xff) * 16 + hex(src(i + 2) & 0xff))
            i += 3
          else
            // "=" followed by spaces up to the line end is a soft break with trailing whitespace
            var k = i + 1
            while k < to && (src(k) == ' ' || src(k) == '\t') do k += 1
            if k < to && (src(k) == '\r' || src(k) == '\n') then
              i = k + 1
              if src(k) == '\r' && i < to && src(i) == '\n' then i += 1
              repaired += 1
            else if k == to then { i = to; repaired += 1 }
            else { out.write('='); i += 1; repaired += 1 }
        else
          out.write(if header && c == '_' then 32 else c)
          i += 1
    // whitespace at the very end is a line end too: dropped
    Decoded(out.result, repaired)

  // --- Writing (docs/ARCHITECTURE.md 6.4) ----------------------------------------------------------------------------

  private val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)
  private val hexDigits = "0123456789ABCDEF".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)

  /** Base64 (RFC 2045 6.8) in lines of 76 characters joined by CRLF, without a line break at the end. */
  def encodeBase64(src: Array[Byte]): Array[Byte] =
    val out  = Buf(src.length / 3 * 4 + src.length / 57 * 2 + 8)
    var i    = 0
    var col  = 0
    while i < src.length do
      val n = math.min(3, src.length - i)
      val b = ((src(i) & 0xff) << 16) | (if n > 1 then (src(i + 1) & 0xff) << 8 else 0) | (if n > 2 then src(i + 2) & 0xff else 0)
      if col == 76 then { out.write('\r'); out.write('\n'); col = 0 }
      out.write(alphabet((b >>> 18) & 63))
      out.write(alphabet((b >>> 12) & 63))
      out.write(if n > 1 then alphabet((b >>> 6) & 63) else '=')
      out.write(if n > 2 then alphabet(b & 63) else '=')
      col += 4
      i += 3
    out.result

  /** Base64 without line breaks, for encoded words and SASL. */
  def base64Line(src: Array[Byte]): String =
    val out = new StringBuilder((src.length + 2) / 3 * 4)
    var i   = 0
    while i < src.length do
      val n = math.min(3, src.length - i)
      val b = ((src(i) & 0xff) << 16) | (if n > 1 then (src(i + 1) & 0xff) << 8 else 0) | (if n > 2 then src(i + 2) & 0xff else 0)
      out.append(alphabet((b >>> 18) & 63).toChar)
      out.append(alphabet((b >>> 12) & 63).toChar)
      out.append(if n > 1 then alphabet((b >>> 6) & 63).toChar else '=')
      out.append(if n > 2 then alphabet(b & 63).toChar else '=')
      i += 3
    out.toString

  /** Quoted-printable (RFC 2045 6.7) of text whose line breaks are CRLF already: hard line breaks stay, lines are cut
    * with soft breaks at 76 characters, whitespace before a line break is encoded, and so are a line that is only `.`
    * and `From ` at the start of a line, which some relays treat specially. Without a line break at the end.
    */
  def encodeQuotedPrintable(src: Array[Byte]): Array[Byte] =
    val out = Buf(src.length + src.length / 8 + 16)
    var col = 0
    var i   = 0
    def unit(b: Int, escape: Boolean): Unit =
      val width = if escape then 3 else 1
      if col + width > 75 then { out.write('='); out.write('\r'); out.write('\n'); col = 0 }
      if escape then { out.write('='); out.write(hexDigits(b >>> 4)); out.write(hexDigits(b & 15)) }
      else out.write(b)
      col += width
    while i < src.length do
      val b = src(i) & 0xff
      if b == '\r' && i + 1 < src.length && src(i + 1) == '\n' then
        out.write('\r'); out.write('\n'); col = 0; i += 2
      else
        val lineEnd = i + 1 >= src.length || (src(i + 1) == '\r' && i + 2 < src.length && src(i + 2) == '\n')
        val atStart = col == 0 && (i == 0 || src(i - 1) == '\n')
        val escape =
          if b == ' ' || b == '\t' then lineEnd
          else if b == '.' && atStart then lineEnd
          else if b == 'F' && atStart then i + 4 < src.length && src(i + 1) == 'r' && src(i + 2) == 'o' && src(i + 3) == 'm' && src(i + 4) == ' '
          else b < 33 || b > 126 || b == '='
        unit(b, escape)
        i += 1
    out.result
