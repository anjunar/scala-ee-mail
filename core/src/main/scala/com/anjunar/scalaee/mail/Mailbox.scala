package com.anjunar.scalaee.mail

/** A mailbox: an optional display name and an address (RFC 5322 3.4). `local` is the local part as it is written on
  * the wire: a dot-atom, or a quoted string with its quotes (`"john doe"`); `domain` is a host name or an address
  * literal (`[192.0.2.1]`). The reader ([[mime.Addresses]]) makes mailboxes of whatever a message holds; what the writer
  * and the SMTP client send is checked again ([[Mailbox.check]]), so a mailbox built by hand cannot inject a line break
  * or a second address (docs/ARCHITECTURE.md 6.3).
  */
final case class Mailbox(name: Option[String], local: String, domain: String):
  /** `local@domain`, as in an envelope (RFC 5321 4.1.2). */
  def address: String = if domain.isEmpty then local else s"$local@$domain"

  /** Whether the address holds characters beyond ASCII (RFC 6531: the server must offer SMTPUTF8). The display name
    * does not count: the writer encodes it (RFC 2047).
    */
  def isAsciiAddress: Boolean = Mailbox.ascii(local) && Mailbox.ascii(domain)

  def withName(name: String): Mailbox = copy(name = Option(name).map(_.trim).filter(_.nonEmpty))

  override def toString: String = name.fold(address)(n => s"$n <$address>")

object Mailbox:
  /** A mailbox from text such as `ada@example.org` or `Ada Lovelace <ada@example.org>`; throws a [[MailException]]
    * (`Invalid`) where [[parse]] gives `Left`.
    */
  def apply(text: String): Mailbox = parse(text).fold(reason => MailException.invalid("mailbox", reason), identity)

  /** A display name and an address (`ada@example.org`). */
  def apply(name: String, address: String): Mailbox = Mailbox(address).withName(name)

  /** Strict parsing of one mailbox as a user or a configuration writes it (what Jakarta Mail's
    * `new InternetAddress(text, true).validate()` is used for): `addr-spec` or `display-name <addr-spec>`. The display
    * name is taken as text (a quoted string is unquoted; encoded words are not decoded: this is not a header). The
    * address must be a dot-atom or quoted local part (at most 64 octets as UTF-8) and a domain of LDH labels, UTF-8
    * labels (RFC 6531) or an address literal; at most 254 octets in all (RFC 5321 4.5.3.1). Groups, comments, routes
    * and several addresses are refused.
    */
  def parse(text: String): Either[String, Mailbox] =
    if text == null then Left("no text")
    else
      val s = text.trim
      if s.isEmpty then Left("empty")
      else if s.exists(c => c < ' ' || c == 0x7f) then Left("control characters")
      else
        val open = lastOpen(s)
        if open < 0 then
          if s.contains('>') then Left("'>' without '<'") else address(s).map((l, d) => Mailbox(None, l, d))
        else if !s.endsWith(">") then Left("text after '>'")
        else
          val inner = s.substring(open + 1, s.length - 1).trim
          displayName(s.substring(0, open).trim).flatMap { name =>
            address(inner).map((l, d) => Mailbox(name, l, d))
          }

  /** Strict parsing of a bare address (`addr-spec`): the local part and the domain. */
  def address(text: String): Either[String, (String, String)] =
    val at = text.lastIndexOf('@')
    if at < 0 then Left("no '@'")
    else
      val local  = text.substring(0, at)
      val domain = text.substring(at + 1)
      for
        _ <- checkLocal(local)
        _ <- checkDomain(domain)
        _ <- if utf8Length(local) + 1 + utf8Length(domain) > 254 then Left("address longer than 254 octets") else Right(())
      yield (local, domain)

  /** The checks the writer and the SMTP client apply to a mailbox before they send it. */
  def check(m: Mailbox): Either[String, Mailbox] =
    if m == null then Left("no mailbox")
    else if m.name.exists(_.exists(c => c == '\r' || c == '\n' || c == 0)) then Left("line break in the display name")
    else
      for
        _ <- checkLocal(m.local)
        _ <- checkDomain(m.domain)
        _ <- if utf8Length(m.local) + 1 + utf8Length(m.domain) > 254 then Left("address longer than 254 octets") else Right(())
      yield m

  // RFC 5322 3.2.3: atext, extended by RFC 6532 with every character beyond ASCII.
  private def atext(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || "!#$%&'*+-/=?^_`{|}~".indexOf(c) >= 0 ||
      (c > 0x7f && !Character.isISOControl(c) && !Character.isWhitespace(c))

  private def dotAtom(s: String): Boolean =
    s.nonEmpty && !s.startsWith(".") && !s.endsWith(".") && !s.contains("..") && s.forall(c => c == '.' || atext(c))

  private def checkLocal(local: String): Either[String, Unit] =
    if local.isEmpty then Left("empty local part")
    else if utf8Length(local) > 64 then Left("local part longer than 64 octets")
    else if local.startsWith("\"") then
      if local.length < 2 || !local.endsWith("\"") then Left("unterminated quoted local part")
      else
        val body = local.substring(1, local.length - 1)
        var i    = 0
        var ok   = true
        while ok && i < body.length do
          val c = body.charAt(i)
          if c == '\\' then
            if i + 1 >= body.length || body.charAt(i + 1) < ' ' then ok = false
            i += 2
          else
            if c == '"' || c < ' ' || c == 0x7f then ok = false
            i += 1
        if ok then Right(()) else Left("malformed quoted local part")
    else if dotAtom(local) then Right(())
    else Left(s"local part is no dot-atom")

  private def checkDomain(domain: String): Either[String, Unit] =
    if domain.isEmpty then Left("empty domain")
    else if domain.startsWith("[") then
      if !domain.endsWith("]") then Left("unterminated address literal")
      else
        val body = domain.substring(1, domain.length - 1)
        if body.regionMatches(true, 0, "IPv6:", 0, 5) then
          val v6 = body.substring(5)
          if v6.nonEmpty && v6.forall(c => Character.digit(c, 16) >= 0 || c == ':' || c == '.') && v6.contains(':') then Right(())
          else Left("malformed IPv6 address literal")
        else if ipv4(body) then Right(())
        else Left("malformed address literal")
    else if utf8Length(domain) > 253 then Left("domain longer than 253 octets")
    else
      val labels = splitDots(domain)
      if labels.exists(_.isEmpty) then Left("empty label in the domain")
      else
        labels.find(l => !label(l)) match
          case Some(l) => Left(s"malformed domain label '$l'")
          case None    => Right(())

  /** A label: letters, digits and hyphens, not at its ends, at most 63 octets; or a label beyond ASCII (RFC 6531). */
  private def label(l: String): Boolean =
    utf8Length(l) <= 63 && !l.startsWith("-") && !l.endsWith("-") &&
      l.forall(c => (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' ||
        (c > 0x7f && !Character.isISOControl(c) && !Character.isWhitespace(c) && c != '。' && c != '．' && c != '｡'))

  private def ipv4(s: String): Boolean =
    val parts = splitDots(s)
    parts.length == 4 && parts.forall(p => p.nonEmpty && p.length <= 3 && p.forall(c => c >= '0' && c <= '9') && p.toInt <= 255)

  private def displayName(raw: String): Either[String, Option[String]] =
    if raw.isEmpty then Right(None)
    else if raw.startsWith("\"") then
      if raw.length < 2 || !raw.endsWith("\"") then Left("unterminated quoted display name")
      else
        val b = new StringBuilder
        var i = 1
        while i < raw.length - 1 do
          if raw.charAt(i) == '\\' && i + 1 < raw.length - 1 then i += 1
          b.append(raw.charAt(i))
          i += 1
        val name = b.toString.trim
        Right(if name.isEmpty then None else Some(name))
    else if raw.exists(c => c == '<' || c == '>' || c == '"' || c == '@' || c == ',' || c == ';' || c == ':') then
      Left("display name with special characters must be quoted")
    else Right(Some(raw))

  /** The index of the '<' that opens the address, outside a quoted display name; -1 if none. */
  private def lastOpen(s: String): Int =
    var quoted = false
    var found  = -1
    var i      = 0
    while i < s.length do
      val c = s.charAt(i)
      if c == '\\' && quoted then i += 1
      else if c == '"' then quoted = !quoted
      else if c == '<' && !quoted then found = i
      i += 1
    found

  private def splitDots(s: String): Vector[String] =
    val out  = Vector.newBuilder[String]
    var from = 0
    var at   = s.indexOf('.')
    while at >= 0 do
      out += s.substring(from, at)
      from = at + 1
      at = s.indexOf('.', from)
    out += s.substring(from)
    out.result()

  private[mail] def ascii(s: String): Boolean = s.forall(_ < 0x80)

  private[mail] def utf8Length(s: String): Int =
    var n = 0
    var i = 0
    while i < s.length do
      val c = s.charAt(i)
      n += (if c < 0x80 then 1 else if c < 0x800 then 2 else if Character.isHighSurrogate(c) then { i += 1; 4 } else 3)
      i += 1
    n
