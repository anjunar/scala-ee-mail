package com.anjunar.scalaee.mail.smtp

import com.anjunar.scalaee.mail.{Mail, MailError, MailException, Mailbox}
import com.anjunar.scalaee.mail.mime.{MimeWriter, WriteOptions}
import com.anjunar.scalaee.mail.sasl.{Credential, Sasl, SaslException, SaslExchange}

import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}

import scala.util.boundary
import scala.util.boundary.break
import scala.util.control.NonFatal

/** SMTP submission (docs/ARCHITECTURE.md 8; RFC 5321, RFC 6409): one connection per mail with [[send]], or one for
  * several with [[open]]. Blocking; one caller at a time per session. Failures are values ([[Submission]]); nothing is
  * thrown but for programming errors (a `null` mail).
  *
  * {{{
  * val client = SmtpClient(
  *   SmtpSettings("smtp.example.org", 587, Security.StartTls, Some(Credential.Password("ada@example.org", secret))),
  *   JsseConnector())
  * client.send(mail) match
  *   case Submission.Accepted(id, _, _)                 => // done
  *   case Submission.NotSent(f) if f.transient          => // retry later
  *   case Submission.NotSent(f)                         => // give up
  *   case Submission.Unknown(_)                         => // may have been delivered: do not retry on your own
  * }}}
  */
final class SmtpClient(val settings: SmtpSettings, connector: Connector):

  /** Writes the mail (with `options`, `utf8Headers` set as the server allows, 8.6), opens a connection, submits it and
    * closes the connection.
    */
  def send(mail: Mail, options: WriteOptions = WriteOptions()): Submission =
    open() match
      case Left(failure) => Submission.NotSent(failure)
      case Right(session) =>
        try session.send(mail, options)
        finally session.close()

  /** Submits a message already written (lines may end in LF; they are sent as CRLF, 8.7) to the envelope. */
  def send(envelope: Envelope, message: Array[Byte]): Submission =
    open() match
      case Left(failure) => Submission.NotSent(failure)
      case Right(session) =>
        try session.send(envelope, message)
        finally session.close()

  /** A connection that is ready for mail: greeted, secured, authenticated (8.4). */
  def open(): Either[SmtpFailure, SmtpSession] =
    val implicitTls = settings.security == Security.ImplicitTls
    val connection =
      try Right(connector.connect(settings.host, settings.port, implicitTls, settings.timeouts))
      catch
        case e: SmtpException => Left(e.failure.at("connect"))
        case NonFatal(e)      => Left(SmtpFailure.ConnectionLost("connect", Wire.describe(e)))
    connection.flatMap { c =>
      val wire = Wire(c, settings.timeouts, settings.trace)
      try Right(SmtpSession.establish(settings, wire))
      catch
        case e: SmtpException =>
          // RFC 5321 4.1.1.10 (and 3.1 for a 554 greeting): a dialogue that is still in step ends with QUIT.
          if inStep(e.failure) then
            try
              wire.command("QUIT", "QUIT")
              wire.reply("QUIT", math.min(settings.timeouts.read, 10_000))
            catch case _: SmtpException => ()
          wire.close()
          Left(e.failure)
    }

  /** Whether the server still waits for a command: not after 421, a time-out, a lost connection or a failure of TLS. */
  private def inStep(f: SmtpFailure): Boolean = f match
    case SmtpFailure.TlsUnavailable | SmtpFailure.AuthUnavailable(_) => true
    case SmtpFailure.AuthFailed(Some(r), _)                           => r.code != 421
    case SmtpFailure.Rejected(_, r)                                   => r.code != 421
    case _                                                            => false

/** A connection after the greeting, STARTTLS and AUTH (docs/ARCHITECTURE.md 8.4), for one mail after another. */
final class SmtpSession private (settings: SmtpSettings, wire: Wire, initial: Map[String, String], val mechanism: Option[String]):
  private var ext: Map[String, String] = initial
  private var open                     = true
  private var dirty                    = false

  /** The extensions of the last EHLO (keywords in upper case, their parameters). */
  def extensions: Map[String, String] = ext

  def tls: Option[TlsInfo] = wire.connection.tls

  def isOpen: Boolean = open

  /** Writes and submits the mail: its envelope is `from` and every recipient of `to`, `cc` and `bcc` (8.5). */
  def send(mail: Mail, options: WriteOptions = WriteOptions()): Submission =
    if mail == null then throw IllegalArgumentException("mail is null")
    val utf8 = needsUtf8(mail)
    if utf8 && !ext.contains("SMTPUTF8") then
      Submission.NotSent(SmtpFailure.Unsupported("SMTPUTF8", "an address beyond ASCII needs SMTPUTF8 (RFC 6531), which the server does not offer"))
    else
      try
        val prepared = MimeWriter.prepare(mail, options)
        val bytes    = MimeWriter.write(prepared, options.copy(utf8Headers = utf8))
        transaction(Envelope(Some(prepared.from), prepared.recipients), bytes, prepared.messageId)
      catch case e: MailException => Submission.NotSent(SmtpFailure.InvalidMessage(e.error))

  /** Submits a message already written to the envelope (8.7). Its `Message-ID` is read from its header, if any. */
  def send(envelope: Envelope, message: Array[Byte]): Submission =
    if envelope == null || message == null then throw IllegalArgumentException("envelope or message is null")
    transaction(envelope, message, Wire.messageIdOf(message))

  /** QUIT and close; the session is unusable afterwards. */
  def close(): Unit =
    if open then
      open = false
      try
        wire.command("QUIT", "QUIT")
        wire.reply("QUIT", settings.timeouts.read)
      catch case _: SmtpException => ()
    wire.close()

  private def needsUtf8(mail: Mail): Boolean =
    (Seq(mail.from) ++ mail.to ++ mail.cc ++ mail.bcc ++ mail.replyTo ++ mail.sender.toSeq).exists(m => m != null && !m.isAsciiAddress)

  private def transaction(envelope: Envelope, message: Array[Byte], messageId: Option[String]): Submission = boundary {
    def refuse(f: SmtpFailure): Nothing = break(Submission.NotSent(f))
    if !open then refuse(SmtpFailure.ConnectionLost("MAIL", "the session is closed"))
    val recipients = envelope.recipients.filter(_ != null).distinctBy(_.address).toVector
    if recipients.isEmpty then refuse(SmtpFailure.InvalidMessage(MailError.Invalid("envelope", "no recipient")))
    (envelope.from.toSeq ++ recipients).foreach { m =>
      Mailbox.check(m).left.foreach(reason => refuse(SmtpFailure.InvalidMessage(MailError.Invalid("envelope", s"${m.address}: $reason"))))
    }
    val utf8 = (envelope.from.toSeq ++ recipients).exists(!_.isAsciiAddress) || (message.exists(_ < 0) && headerHasUtf8(message))
    if utf8 && !ext.contains("SMTPUTF8") then
      refuse(SmtpFailure.Unsupported("SMTPUTF8", "the envelope or the header holds text beyond ASCII, and the server does not offer SMTPUTF8 (RFC 6531)"))
    val normalized = DotStuffing.normalize(message)
    val eightBit   = normalized.exists(_ < 0)
    if eightBit && !ext.contains("8BITMIME") then
      refuse(SmtpFailure.Unsupported("8BITMIME", "the message holds 8-bit octets, and the server does not offer 8BITMIME (RFC 6152)"))
    val size = normalized.length.toLong
    ext.get("SIZE").flatMap(_.trim.toLongOption).filter(l => l > 0 && size > l).foreach(limit => refuse(SmtpFailure.TooLarge(size, limit)))
    var ended = false
    try
      if dirty then
        wire.command("RSET", "RSET")
        val r = wire.reply("RSET", settings.timeouts.read)
        if r.code != 250 then throw SmtpException(SmtpFailure.Rejected("RSET", r))
        dirty = false
      dirty = true
      val params = Seq(
        if ext.contains("SIZE") then Some(s"SIZE=$size") else None,
        if eightBit then Some("BODY=8BITMIME") else None,
        if utf8 then Some("SMTPUTF8") else None
      ).flatten
      val mailCommand  = s"MAIL FROM:<${envelope.from.fold("")(_.address)}>" + params.map(" " + _).mkString
      val rcptCommands = recipients.map(r => s"RCPT TO:<${r.address}>")
      val (mailReply, rcptReplies) =
        if settings.pipelining && ext.contains("PIPELINING") then
          // RFC 2920 3.1: MAIL and every RCPT in one write; the replies in order. DATA waits for them (8.4).
          wire.commands((mailCommand +: rcptCommands).map(c => (c, c)), "MAIL")
          val m  = wire.reply("MAIL", settings.timeouts.read)
          val rs = recipients.map(_ => wire.reply("RCPT", settings.timeouts.read))
          (m, rs)
        else
          wire.command(mailCommand, mailCommand)
          val m = wire.reply("MAIL", settings.timeouts.read)
          if m.code != 250 then (m, Vector.empty)
          else
            (m, rcptCommands.map { c =>
              wire.command(c, c)
              wire.reply("RCPT", settings.timeouts.read)
            })
      if mailReply.code != 250 then break(closing(mailReply, Submission.NotSent(SmtpFailure.Rejected("MAIL", mailReply))))
      rcptReplies.find(_.code == 421).foreach(r => break(closing(r, Submission.NotSent(SmtpFailure.Rejected("RCPT", r)))))
      val rejected = recipients.zip(rcptReplies).filterNot((_, r) => r.code == 250 || r.code == 251)
      if rejected.length == recipients.length || (rejected.nonEmpty && !settings.sendPartial) then
        refuse(SmtpFailure.RecipientsRejected(rejected))
      wire.command("DATA", "DATA")
      val dataReply = wire.reply("DATA", settings.timeouts.read)
      if dataReply.code != 354 then break(closing(dataReply, Submission.NotSent(SmtpFailure.Rejected("DATA", dataReply))))
      val framed = DotStuffing.frame(normalized)
      wire.write(framed, 0, framed.length - 3, "message")
      // 8.5: from here on the server may complete the transaction; without its reply the outcome is unknown.
      ended = true
      wire.write(framed, framed.length - 3, 3, "end of data")
      val end = wire.reply("end of data", settings.timeouts.dataEnd)
      dirty = false
      if end.code == 250 then Submission.Accepted(messageId, end, rejected)
      else closing(end, Submission.NotSent(SmtpFailure.Rejected("end of data", end)))
    catch
      case e: SmtpException =>
        open = false
        wire.close()
        if ended then Submission.Unknown(e.failure) else Submission.NotSent(e.failure)
  }

  /** After a 421 the server closes the connection (RFC 5321 3.8): the session too. */
  private def closing(reply: SmtpReply, outcome: Submission): Submission =
    if reply.code == 421 then
      open = false
      wire.close()
    outcome

  /** Whether the header (up to the first empty line) holds octets beyond ASCII: raw UTF-8 (RFC 6532). */
  private def headerHasUtf8(message: Array[Byte]): Boolean =
    var i     = 0
    var found = false
    var end   = false
    while !found && !end && i < message.length do
      val b = message(i)
      if b < 0 then found = true
      else if b == '\n' && (i + 1 >= message.length || message(i + 1) == '\n' || (message(i + 1) == '\r' && i + 2 < message.length && message(i + 2) == '\n')) then end = true
      i += 1
    found

private[smtp] object SmtpSession:
  /** Greeting, EHLO, STARTTLS, EHLO again, AUTH (8.4). Throws an [[SmtpException]]. */
  def establish(settings: SmtpSettings, wire: Wire): SmtpSession =
    val greeting = wire.reply("greeting", settings.timeouts.read)
    if greeting.code != 220 then throw SmtpException(SmtpFailure.Rejected("greeting", greeting))
    val name = settings.clientName.orElse(wire.connection.localAddress).getOrElse("localhost")
    var ext  = hello(wire, name, settings)
    val tlsWanted = settings.security match
      case Security.StartTls          => true
      case Security.StartTlsIfOffered => ext.contains("STARTTLS")
      case _                          => false
    if tlsWanted && wire.connection.tls.isEmpty then
      if !ext.contains("STARTTLS") then throw SmtpException(SmtpFailure.TlsUnavailable)
      wire.command("STARTTLS", "STARTTLS")
      val r = wire.reply("STARTTLS", settings.timeouts.read)
      if r.code != 220 then throw SmtpException(SmtpFailure.Rejected("STARTTLS", r))
      // RFC 3207 6 (and CVE-2011-0411): what the server sent after its reply was sent in plain text and must not be
      // read as if it came over TLS.
      if wire.buffered then throw SmtpException(SmtpFailure.Protocol("the server sent data after its reply to STARTTLS"))
      wire.startTls(settings.timeouts.read)
      ext = hello(wire, name, settings)
    val mechanism = settings.credential.map(c => authenticate(wire, settings, ext, c))
    SmtpSession(settings, wire, ext, mechanism)

  private def hello(wire: Wire, name: String, settings: SmtpSettings): Map[String, String] =
    wire.command(s"EHLO $name", s"EHLO $name")
    val r = wire.reply("EHLO", settings.timeouts.read)
    if r.code == 250 then extensions(r)
    else if r.code == 500 || r.code == 502 then
      // RFC 5321 4.1.4: a server without EHLO; no extension, so no STARTTLS and no AUTH.
      wire.command(s"HELO $name", s"HELO $name")
      val h = wire.reply("HELO", settings.timeouts.read)
      if h.code != 250 then throw SmtpException(SmtpFailure.Rejected("HELO", h))
      Map.empty
    else throw SmtpException(SmtpFailure.Rejected("EHLO", r))

  /** The EHLO reply's lines after the first: keyword (upper case) and parameters. `AUTH=…`, the form of old Outlook
    * servers, counts as `AUTH`.
    */
  def extensions(r: SmtpReply): Map[String, String] =
    val out = scala.collection.mutable.LinkedHashMap[String, String]()
    r.lines.drop(1).foreach { line =>
      val l     = line.trim
      val space = l.indexOf(' ')
      val (k0, v) = if space < 0 then (l, "") else (l.substring(0, space), l.substring(space + 1).trim)
      val (k, params) =
        if k0.regionMatches(true, 0, "AUTH=", 0, 5) then ("AUTH", (k0.substring(5) + " " + v).trim) else (k0, v)
      val key = k.map(c => if c >= 'a' && c <= 'z' then (c - 32).toChar else c)
      if key.nonEmpty then
        out(key) = out.get(key) match
          case Some(old) if key == "AUTH" => (old + " " + params).trim
          case _                         => params
    }
    out.toMap

  /** AUTH (RFC 4954) with the best mechanism (9.3); the mechanism's name. */
  private def authenticate(wire: Wire, settings: SmtpSettings, ext: Map[String, String], credential: Credential): String =
    val offered   = ext.get("AUTH").map(_.split(' ').toVector.filter(_.nonEmpty)).getOrElse(Vector.empty)
    val encrypted = wire.connection.tls.isDefined || settings.plaintextPasswords
    val mechanism = Sasl.choose(settings.mechanisms, offered.toSet, credential, encrypted)
      .getOrElse(throw SmtpException(SmtpFailure.AuthUnavailable(offered)))
    val exchange =
      try mechanism.start(credential, settings.host, settings.port)
      catch case e: SaslException => throw SmtpException(SmtpFailure.AuthFailed(None, e.getMessage))
    val b64     = java.util.Base64.getEncoder
    val first   = exchange.initial.map(b => if b.isEmpty then "=" else b64.encodeToString(b))
    val command = s"AUTH ${mechanism.name}" + first.fold("")(" " + _)
    val redacted = s"AUTH ${mechanism.name}" + first.fold("")(_ => " ***")
    // RFC 4954 4: an initial response that would make the command longer than 12288 octets is sent after a 334.
    var pending =
      if command.length + 2 <= 12288 then
        wire.command(command, redacted)
        None
      else
        wire.command(s"AUTH ${mechanism.name}", s"AUTH ${mechanism.name}")
        first
    var done: Option[String] = None
    while done.isEmpty do
      val r = wire.reply("AUTH", settings.timeouts.read)
      if r.code == 235 then
        try exchange.success()
        catch case e: SaslException => throw SmtpException(SmtpFailure.AuthFailed(Some(r), e.getMessage))
        done = Some(mechanism.name)
      else if r.code == 334 then
        val answer = pending match
          case Some(initial) =>
            pending = None
            initial
          case None => respond(wire, exchange, r)
        wire.command(answer, "***")
      else throw SmtpException(SmtpFailure.AuthFailed(Some(r), s"${mechanism.name} refused"))
    done.get

  /** The answer to a 334 challenge, base64; on a challenge the mechanism refuses, `*` cancels (RFC 4954 4). */
  private def respond(wire: Wire, exchange: SaslExchange, r: SmtpReply): String =
    val text = r.lines.headOption.getOrElse("").trim
    val challenge =
      try Right(java.util.Base64.getDecoder.decode(text))
      catch case _: IllegalArgumentException => Left("the server's challenge is no base64")
    challenge.flatMap { c =>
      try Right(exchange.respond(c))
      catch case e: SaslException => Left(e.getMessage)
    } match
      case Right(answer) => java.util.Base64.getEncoder.encodeToString(answer)
      case Left(detail) =>
        wire.command("*", "*")
        val end = scala.util.Try(wire.reply("AUTH", 10_000)).toOption
        throw SmtpException(SmtpFailure.AuthFailed(end, detail))

/** The protocol's bytes over a [[Connection]] (8.4): commands out, replies in, each read with a deadline. */
private[smtp] final class Wire(val connection: Connection, timeouts: Timeouts, trace: Option[String => Unit] = None):
  private val in  = new Array[Byte](16384)
  private var pos = 0
  private var lim = 0

  def buffered: Boolean = pos < lim

  def startTls(timeout: Int): TlsInfo = io("TLS")(connection.startTls(timeout))

  /** One command; `shown` is what a transcript may show (AUTH's secrets left out). */
  def command(text: String, shown: String): Unit = commands(Seq((text, shown)), commandName(text))

  /** Several commands in one write (PIPELINING). */
  def commands(cs: Seq[(String, String)], phase: String): Unit =
    val b = new StringBuilder
    cs.foreach { (c, _) =>
      if c.exists(ch => ch == '\r' || ch == '\n' || ch == 0) then throw SmtpException(SmtpFailure.Protocol("a line break in a command"))
      b.append(c).append("\r\n")
    }
    trace.foreach(t => cs.foreach((_, shown) => t("C: " + shown)))
    val bytes = b.toString.getBytes(UTF_8)
    write(bytes, 0, bytes.length, phase)

  private def commandName(text: String): String =
    val space = text.indexOf(' ')
    val name  = if space < 0 then text else text.substring(0, space)
    if name.forall(c => c >= 'A' && c <= 'Z') && name.nonEmpty then name else "AUTH"

  /** Writes in pieces of 64 KiB, so that the write time-out applies to each (8.3). */
  def write(bytes: Array[Byte], from: Int, length: Int, phase: String): Unit =
    var at = from
    val to = from + length
    while at < to do
      val n = math.min(65536, to - at)
      io(phase)(connection.write(bytes, at, n, timeouts.write))
      at += n

  /** One reply, complete within `timeout` milliseconds. */
  def reply(phase: String, timeout: Int): SmtpReply =
    val deadline = System.nanoTime() + timeout.toLong * 1_000_000L
    val lines    = Vector.newBuilder[String]
    var code     = -1
    var last     = false
    var count    = 0
    while !last do
      val line = readLine(phase, deadline)
      trace.foreach(_("S: " + Wire.clean(line)))
      count += 1
      if count > 1000 then throw SmtpException(SmtpFailure.Protocol(s"a reply of more than 1000 lines ($phase)"))
      if line.length < 3 || !line.substring(0, 3).forall(c => c >= '0' && c <= '9') || line.charAt(0) < '2' || line.charAt(0) > '5' then
        throw SmtpException(SmtpFailure.Protocol(s"a malformed reply line ($phase): ${Wire.shown(line)}"))
      val c = line.substring(0, 3).toInt
      if code >= 0 && c != code then throw SmtpException(SmtpFailure.Protocol(s"a reply whose lines have different codes ($phase)"))
      code = c
      if line.length == 3 then last = true
      else
        line.charAt(3) match
          case ' ' => last = true
          case '-' => ()
          case _   => throw SmtpException(SmtpFailure.Protocol(s"a malformed reply line ($phase): ${Wire.shown(line)}"))
      lines += (if line.length > 4 then line.substring(4) else "")
    val texts    = lines.result()
    val enhanced = texts.headOption.flatMap(Wire.enhancedCode(_, code))
    val stripped = enhanced.fold(texts)(e => texts.map(t => if t.startsWith(e + " ") then t.substring(e.length + 1) else if t == e then "" else t))
    SmtpReply(code, enhanced, stripped)

  private def readLine(phase: String, deadline: Long): String =
    var line: String = null
    while line == null do
      var i = pos
      while i < lim && in(i) != '\n' do i += 1
      if i < lim then
        val end = if i > pos && in(i - 1) == '\r' then i - 1 else i
        line = String(in, pos, end - pos, UTF_8)
        pos = i + 1
      else
        if pos > 0 then
          System.arraycopy(in, pos, in, 0, lim - pos)
          lim -= pos
          pos = 0
        if lim == in.length then throw SmtpException(SmtpFailure.Protocol(s"a reply line longer than ${in.length} octets ($phase)"))
        val remaining = ((deadline - System.nanoTime()) / 1_000_000L).toInt
        if remaining <= 0 then throw SmtpException(SmtpFailure.Timeout(phase))
        val n = io(phase)(connection.read(in, lim, in.length - lim, remaining))
        if n < 0 then throw SmtpException(SmtpFailure.ConnectionLost(phase, "the server closed the connection"))
        lim += n
    line

  def close(): Unit =
    try connection.close()
    catch case NonFatal(_) => ()

  private def io[T](phase: String)(body: => T): T =
    try body
    catch
      case e: SmtpException => throw SmtpException(e.failure.at(phase))
      case NonFatal(e)      => throw SmtpException(SmtpFailure.ConnectionLost(phase, Wire.describe(e)))

private[smtp] object Wire:
  def describe(e: Throwable): String = s"${e.getClass.getSimpleName}: ${e.getMessage}"

  def clean(line: String): String = line.map(c => if c < ' ' || c == 0x7f then '?' else c)

  def shown(line: String): String = clean(if line.length > 80 then line.substring(0, 80) + "…" else line)

  /** RFC 3463: `class.subject.detail` at the start of the text, its class the reply's first digit. */
  def enhancedCode(text: String, code: Int): Option[String] =
    val space = text.indexOf(' ')
    val token = if space < 0 then text else text.substring(0, space)
    val parts = token.split('.')
    val ok = parts.length == 3 && parts(0).length == 1 && parts(0).charAt(0) == ('0' + code / 100).toChar &&
      parts.forall(p => p.nonEmpty && p.length <= 3 && p.forall(c => c >= '0' && c <= '9'))
    if ok then Some(token) else None

  /** The `Message-ID` of a message's header, unfolded, if it has one. */
  def messageIdOf(message: Array[Byte]): Option[String] =
    val text  = String(message, 0, math.min(message.length, 65536), ISO_8859_1)
    val lines = Vector.newBuilder[String]
    var from  = 0
    var end   = false
    while !end && from < text.length do
      val lf = text.indexOf('\n', from) match
        case -1 => text.length
        case k  => k
      val line = text.substring(from, if lf > from && text.charAt(lf - 1) == '\r' then lf - 1 else lf)
      if line.isEmpty then end = true else lines += line
      from = lf + 1
    val ls    = lines.result()
    val start = ls.indexWhere(_.regionMatches(true, 0, "Message-ID:", 0, 11))
    if start < 0 then None
    else
      val b = new StringBuilder(ls(start).substring(11))
      var k = start + 1
      while k < ls.length && (ls(k).charAt(0) == ' ' || ls(k).charAt(0) == '\t') do
        b.append(ls(k))
        k += 1
      Some(b.toString.trim).filter(_.nonEmpty)
