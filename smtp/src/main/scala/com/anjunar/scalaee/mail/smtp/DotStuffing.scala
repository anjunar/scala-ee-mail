package com.anjunar.scalaee.mail.smtp

/** The message as SMTP carries it (docs/ARCHITECTURE.md 8.7; RFC 5321 2.3.8, 4.5.2). */
object DotStuffing:
  /** Every line break as CRLF: a lone CR, a lone LF and CRLF all become CRLF. A bare CR or LF never reaches the server,
    * so that no server can read `<LF>.<LF>` or `<CR>.<CR>` inside a message as its end (SMTP smuggling,
    * CVE-2023-51764/51765/51766): every line that starts with a dot is then a line [[frame]] stuffs.
    */
  def normalize(message: Array[Byte]): Array[Byte] =
    var needed = false
    var i      = 0
    while !needed && i < message.length do
      val b = message(i)
      if b == '\r' then
        if i + 1 >= message.length || message(i + 1) != '\n' then needed = true
        else i += 1
      else if b == '\n' then needed = true
      i += 1
    if !needed then message
    else
      val out = new java.io.ByteArrayOutputStream(message.length + 64)
      i = 0
      while i < message.length do
        val b = message(i)
        if b == '\r' then
          out.write('\r'); out.write('\n')
          if i + 1 < message.length && message(i + 1) == '\n' then i += 1
        else if b == '\n' then
          out.write('\r'); out.write('\n')
        else out.write(b)
        i += 1
      out.toByteArray

  /** A normalized message for DATA: a dot doubled at the start of every line (RFC 5321 4.5.2), a CRLF added where the
    * message does not end in one, and the end `.` CRLF. The last three bytes are always `.` CRLF.
    */
  def frame(normalized: Array[Byte]): Array[Byte] =
    var dots       = 0
    var lineStart  = true
    var i          = 0
    while i < normalized.length do
      if lineStart && normalized(i) == '.' then dots += 1
      lineStart = normalized(i) == '\n'
      i += 1
    val endsInCrlf = normalized.length >= 2 && normalized(normalized.length - 2) == '\r' && normalized(normalized.length - 1) == '\n'
    val tail       = if normalized.isEmpty || endsInCrlf then 3 else 5
    val out        = new Array[Byte](normalized.length + dots + tail)
    var o          = 0
    lineStart = true
    i = 0
    while i < normalized.length do
      val b = normalized(i)
      if lineStart && b == '.' then
        out(o) = '.'
        o += 1
      out(o) = b
      o += 1
      lineStart = b == '\n'
      i += 1
    if tail == 5 then
      out(o) = '\r'; out(o + 1) = '\n'
      o += 2
    out(o) = '.'; out(o + 1) = '\r'; out(o + 2) = '\n'
    out

  /** The inverse for a server (the test kit): the lines of DATA up to the end line, a leading dot removed. */
  def unstuff(line: Array[Byte]): Array[Byte] =
    if line.nonEmpty && line(0) == '.' then java.util.Arrays.copyOfRange(line, 1, line.length) else line
