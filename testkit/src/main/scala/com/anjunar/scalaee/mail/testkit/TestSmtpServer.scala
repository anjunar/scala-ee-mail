package com.anjunar.scalaee.mail.testkit

import com.anjunar.scalaee.mail.charset.MimeCharsets
import com.anjunar.scalaee.mail.mime.{MimeMessage, MimeParser}
import com.anjunar.scalaee.mail.sasl.{Sasl, Sha256}
import com.anjunar.scalaee.mail.smtp.{Connection, Connector, SmtpException, SmtpFailure, Timeouts, TlsInfo}

import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}

/** The steps of a submission at which a [[Fault]] can strike. */
enum Step:
  case Greeting, Ehlo, StartTls, Auth, Mail, Rcpt, Data, EndOfData, Rset, Quit

/** What the server does wrong on purpose (docs/ARCHITECTURE.md 10.2). `matching`: a part of the command's argument
  * (any case) the fault applies to; empty for every command of the step.
  */
enum Fault:
  /** Replies `reply` (`550 5.1.1 no such user`) instead of the normal reply. */
  case Reply(at: Step, reply: String, matching: String = "")

  /** Sends nothing more: the client's time-out has to end it. */
  case Stall(at: Step, matching: String = "")

  /** Closes the connection without a reply. */
  case Drop(at: Step, matching: String = "")

  /** Handles the command as usual, then reads nothing more: the client's writes block until their time-out (on a
    * socket; in memory the next write fails with a time-out at once).
    */
  case Deaf(at: Step, matching: String = "")

  /** Sends `bytes` right after its reply to STARTTLS, in the same write (the injection of RFC 3207 6). */
  case InjectAfterStartTls(bytes: String)

  /** The TLS handshake fails; `untrusted`: as for a certificate the client does not trust. In memory only. */
  case TlsFails(untrusted: Boolean)

  /** The connection is refused. In memory only. */
  case Refuse

/** How the test server behaves (10.1). Passwords and tokens are test values: the server checks them in plain text.
  * `authBeforeTls`: AUTH offered on a connection without TLS; `esmtp = false`: EHLO is refused with 502, as by a
  * server that knows only HELO; `sizeLimit` 0: no SIZE extension.
  */
final case class ServerConfig(
    domain: String = "mx.test",
    startTls: Boolean = true,
    authMechanisms: Seq[String] = Seq("PLAIN", "LOGIN", "SCRAM-SHA-256", "XOAUTH2", "OAUTHBEARER"),
    authBeforeTls: Boolean = false,
    users: Map[String, String] = Map.empty,
    tokens: Map[String, String] = Map.empty,
    requireAuth: Boolean = false,
    pipelining: Boolean = true,
    eightBitMime: Boolean = true,
    smtpUtf8: Boolean = true,
    enhancedStatusCodes: Boolean = true,
    sizeLimit: Long = 10L * 1024 * 1024,
    esmtp: Boolean = true,
    faults: Seq[Fault] = Nil,
    scramIterations: Int = 4096,
    scramSalt: Array[Byte] = Array.tabulate(16)(i => (i * 7 + 3).toByte),
    scramServerNonce: String = "testkit-server-nonce"
)

/** One message as the server received it (10.3): the envelope, the MAIL parameters, the message without its dot
  * stuffing, whether it came over TLS, the authenticated user. `bareLineEnds`: lines of DATA that ended in a lone LF
  * (a client must never send them, 8.7).
  */
final case class Received(
    from: String,
    recipients: Vector[String],
    parameters: Vector[String],
    data: Array[Byte],
    tls: Boolean,
    user: Option[String],
    bareLineEnds: Int
):
  def message: MimeMessage = MimeParser.parse(data, MimeCharsets.default)
  def text: String         = String(data, UTF_8)

/** An SMTP server for tests (docs/ARCHITECTURE.md 10) in memory: [[connector]] gives connections that run the
  * server's side in the caller's thread, so that a whole dialogue is deterministic on every platform. A reply the
  * server will never send (a [[Fault.Stall]]) ends the client's read at once with a time-out. On the JVM,
  * `testkit.jvm.SmtpSocketServer` serves the same sessions on a socket, with TLS.
  */
final class TestSmtpServer(val config: ServerConfig = ServerConfig()):
  private var received    = Vector.empty[Received]
  private var dialogues   = Vector.empty[Vector[String]]

  /** The messages accepted so far, in order. */
  def messages: Vector[Received] = received

  /** Every connection's dialogue (`C: …`, `S: …`), in order. */
  def transcripts: Vector[Vector[String]] = dialogues

  def clear(): Unit =
    received = Vector.empty
    dialogues = Vector.empty

  /** A session for a front end: the in-memory connector, the JVM's socket server. `record` and `transcript` receive
    * what the session collects; the socket server makes them safe for its threads.
    */
  def session(tls: Boolean, record: Received => Unit, transcript: Vector[String] => Unit): ServerSession =
    ServerSession(config, tls, record, transcript)

  /** Connections in memory. `localAddress` is `[127.0.0.1]`. */
  val connector: Connector = new Connector:
    def connect(host: String, port: Int, implicitTls: Boolean, timeouts: Timeouts): Connection =
      if config.faults.contains(Fault.Refuse) then throw SmtpException(SmtpFailure.Unreachable(s"$host:$port: connection refused (test)"))
      MemoryConnection(session(implicitTls, r => received :+= r, t => dialogues :+= t), implicitTls, config)

/** What a session wants its front end to do. */
enum Action:
  case Send(bytes: Array[Byte])
  case StartTls
  case Close
  case Stall
  case Deaf

/** The server's side of one connection (10.2), driven by the bytes of the client: [[greeting]] once, then
  * [[receive]] with whatever arrived. Not thread-safe: one front end drives it.
  */
final class ServerSession private[testkit] (
    config: ServerConfig,
    tlsFromStart: Boolean,
    record: Received => Unit,
    transcript: Vector[String] => Unit
):
  private var tls          = tlsFromStart
  private var finished     = false
  private var stalled      = false
  private val line         = new java.io.ByteArrayOutputStream()
  private val log          = Vector.newBuilder[String]
  private var helo         = Option.empty[String]
  private var user         = Option.empty[String]
  private var from         = Option.empty[String]
  private var params       = Vector.empty[String]
  private var rcpts        = Vector.empty[String]
  private var inData       = false
  private val data         = new java.io.ByteArrayOutputStream()
  private var bare         = 0
  private var auth: Option[AuthState] = None
  private val out          = Vector.newBuilder[Action]

  private enum AuthState:
    case Plain
    case LoginUser
    case LoginPassword(user: String)
    case XOAuth2Failed
    case BearerFailed
    case ScramFirst
    case ScramFinal(user: String, clientFirstBare: String, serverFirst: String, nonce: String)
    case ScramDone(user: String)

  def tlsActive: Boolean = tls

  /** The greeting (or the greeting's fault). */
  def greeting(): Vector[Action] =
    fault(Step.Greeting, "") match
      case Some(actions) => actions
      case None          => reply(s"220 ${config.domain} ESMTP test kit")
    flush()

  /** The client's bytes; the actions in order. After `StartTls` the front end starts TLS and calls [[tlsStarted]]. */
  def receive(bytes: Array[Byte], offset: Int, length: Int): Vector[Action] =
    var i = offset
    while i < offset + length && !finished && !stalled do
      val b = bytes(i)
      line.write(b)
      if b == '\n' then
        val raw = line.toByteArray
        line.reset()
        if inData then dataLine(raw) else command(raw)
        if pendingTls then i = offset + length // RFC 3207 4: what followed STARTTLS is discarded
      i += 1
    flush()

  /** The front end has started TLS: the session forgets what it knew (RFC 3207 4.2). */
  def tlsStarted(): Unit =
    pendingTls = false
    tls = true
    helo = None
    user = None
    resetTransaction()

  /** The front end closed the connection: the dialogue goes to the transcript. */
  def closed(): Unit =
    if !logged then
      logged = true
      transcript(log.result())

  private var pendingTls = false
  private var logged     = false

  private def flush(): Vector[Action] =
    val a = out.result()
    out.clear()
    if finished then closed()
    a

  private def reply(text: String): Unit =
    text.split("\r\n").foreach(l => log += s"S: $l")
    out += Action.Send((text + "\r\n").getBytes(UTF_8))

  private def replies(code: Int, lines: Seq[String]): Unit =
    reply(lines.zipWithIndex.map((l, i) => s"$code${if i < lines.length - 1 then "-" else " "}$l").mkString("\r\n"))

  private def enhanced(code: String, text: String): String =
    if config.enhancedStatusCodes then s"$code $text" else text

  /** The fault for the step, applied; None when there is none. */
  private def fault(step: Step, argument: String): Option[Vector[Action]] =
    val arg = argument.toLowerCase
    config.faults.collectFirst {
      case Fault.Reply(`step`, r, m) if arg.contains(m.toLowerCase) =>
        reply(r)
        Vector.empty
      case Fault.Stall(`step`, m) if arg.contains(m.toLowerCase) =>
        log += "S: (no reply)"
        stalled = true
        out += Action.Stall
        Vector.empty
      case Fault.Drop(`step`, m) if arg.contains(m.toLowerCase) =>
        log += "S: (connection closed)"
        finished = true
        out += Action.Close
        Vector.empty
    }

  /** A [[Fault.Deaf]] for the step of the command just handled. */
  private def deafAfter(verb: String, arg: String): Unit =
    val step = verb match
      case "EHLO" | "HELO" => Some(Step.Ehlo)
      case "STARTTLS"      => Some(Step.StartTls)
      case "AUTH"          => Some(Step.Auth)
      case "MAIL"          => Some(Step.Mail)
      case "RCPT"          => Some(Step.Rcpt)
      case "DATA"          => Some(Step.Data)
      case "RSET"          => Some(Step.Rset)
      case _               => None
    val a = arg.toLowerCase
    if !stalled && !finished && step.exists(s => config.faults.exists { case Fault.Deaf(`s`, m) => a.contains(m.toLowerCase); case _ => false }) then
      log += "S: (stops reading)"
      stalled = true
      out += Action.Deaf

  private def resetTransaction(): Unit =
    from = None
    params = Vector.empty
    rcpts = Vector.empty
    inData = false
    data.reset()
    bare = 0

  private def text(raw: Array[Byte]): String =
    val end = if raw.length >= 2 && raw(raw.length - 2) == '\r' then raw.length - 2 else raw.length - 1
    String(raw, 0, math.max(0, end), UTF_8)

  private def command(raw: Array[Byte]): Unit =
    val l = text(raw)
    auth match
      case Some(state) => authContinue(state, l)
      case None =>
        if raw.length > 1000 then
          log += s"C: (a line of ${raw.length} octets)"
          reply(s"500 ${enhanced("5.5.6", "line too long")}")
        else
          val space = l.indexOf(' ')
          val verb  = (if space < 0 then l else l.substring(0, space)).toUpperCase
          val arg   = if space < 0 then "" else l.substring(space + 1)
          log += (if verb == "AUTH" && arg.contains(' ') then s"C: AUTH ${arg.substring(0, arg.indexOf(' '))} ***" else s"C: $l")
          verb match
            case "EHLO"     => ehlo(arg, extended = true)
            case "HELO"     => ehlo(arg, extended = false)
            case "STARTTLS" => startTls()
            case "AUTH"     => authStart(arg)
            case "MAIL"     => mail(arg)
            case "RCPT"     => rcpt(arg)
            case "DATA"     => dataStart()
            case "RSET"     => if fault(Step.Rset, arg).isEmpty then { resetTransaction(); reply(s"250 ${enhanced("2.0.0", "OK")}") }
            case "NOOP"     => reply(s"250 ${enhanced("2.0.0", "OK")}")
            case "QUIT" =>
              if fault(Step.Quit, arg).isEmpty then
                reply(s"221 ${enhanced("2.0.0", "bye")}")
                finished = true
                out += Action.Close
            case _ => reply(s"500 ${enhanced("5.5.2", "command not recognized")}")
          deafAfter(verb, arg)

  private def extensions: Vector[String] =
    val auth = if config.authMechanisms.nonEmpty && (tls || config.authBeforeTls) then Some("AUTH " + config.authMechanisms.mkString(" ")) else None
    Vector(
      if config.pipelining then Some("PIPELINING") else None,
      if config.sizeLimit > 0 then Some(s"SIZE ${config.sizeLimit}") else None,
      if config.eightBitMime then Some("8BITMIME") else None,
      if config.smtpUtf8 then Some("SMTPUTF8") else None,
      if config.enhancedStatusCodes then Some("ENHANCEDSTATUSCODES") else None,
      if config.startTls && !tls then Some("STARTTLS") else None,
      auth
    ).flatten

  private def ehlo(arg: String, extended: Boolean): Unit =
    if fault(Step.Ehlo, arg).isEmpty then
      if arg.trim.isEmpty then reply(s"501 ${enhanced("5.5.4", "a domain or address literal is required")}")
      else if extended && !config.esmtp then reply("502 command not implemented")
      else
        helo = Some(arg.trim)
        resetTransaction()
        if extended then replies(250, s"${config.domain} greets ${arg.trim}" +: extensions)
        else reply(s"250 ${config.domain}")

  private def startTls(): Unit =
    if fault(Step.StartTls, "").isEmpty then
      if tls || !config.startTls then reply(s"503 ${enhanced("5.5.1", "TLS not available")}")
      else
        val injected = config.faults.collectFirst { case Fault.InjectAfterStartTls(b) => b }
        injected match
          case Some(extra) =>
            log += s"S: 220 ready to start TLS"
            log += s"S: (injected) ${extra.trim}"
            out += Action.Send(("220 ready to start TLS\r\n" + extra).getBytes(UTF_8))
          case None => reply(s"220 ${enhanced("2.0.0", "ready to start TLS")}")
        pendingTls = true
        out += Action.StartTls

  // --- AUTH (RFC 4954) -------------------------------------------------------------------------------------------

  private def b64(s: String): String         = java.util.Base64.getEncoder.encodeToString(s.getBytes(UTF_8))
  private def unb64(s: String): Option[String] =
    try Some(String(java.util.Base64.getDecoder.decode(s.trim), UTF_8))
    catch case _: IllegalArgumentException => None

  private def authStart(arg: String): Unit =
    if fault(Step.Auth, arg).isDefined then ()
    else if helo.isEmpty then reply(s"503 ${enhanced("5.5.1", "EHLO first")}")
    else if user.isDefined then reply(s"503 ${enhanced("5.5.1", "already authenticated")}")
    else if !(tls || config.authBeforeTls) then reply(s"538 ${enhanced("5.7.11", "encryption required for requested authentication mechanism")}")
    else
      val parts     = arg.trim.split(' ').filter(_.nonEmpty)
      val mechanism = parts.headOption.map(_.toUpperCase).getOrElse("")
      val initial   = parts.lift(1)
      if !config.authMechanisms.exists(_.equalsIgnoreCase(mechanism)) then reply(s"504 ${enhanced("5.5.4", "unrecognized authentication type")}")
      else
        mechanism match
          case "PLAIN" =>
            initial match
              case Some(i) => plain(i)
              case None =>
                auth = Some(AuthState.Plain)
                reply("334 ")
          case "LOGIN" =>
            initial match
              case Some(i) =>
                unb64(if i == "=" then "" else i) match
                  case Some(u) =>
                    auth = Some(AuthState.LoginPassword(u))
                    reply("334 " + b64("Password:"))
                  case None => reply(s"501 ${enhanced("5.5.2", "cannot decode")}")
              case None =>
                auth = Some(AuthState.LoginUser)
                reply("334 " + b64("Username:"))
          case "XOAUTH2"       => initial.fold { reply(s"501 ${enhanced("5.5.2", "an initial response is required")}") }(xoauth2)
          case "OAUTHBEARER"   => initial.fold { reply(s"501 ${enhanced("5.5.2", "an initial response is required")}") }(oauthBearer)
          case "SCRAM-SHA-256" =>
            initial match
              case Some(i) => scramFirst(i)
              case None =>
                auth = Some(AuthState.ScramFirst)
                reply("334 ")
          case _ => reply(s"504 ${enhanced("5.5.4", "unrecognized authentication type")}")

  private def authContinue(state: AuthState, l: String): Unit =
    log += "C: ***"
    auth = None
    if l == "*" then reply(s"501 ${enhanced("5.0.0", "authentication cancelled")}")
    else
      state match
        case AuthState.Plain     => plain(l)
        case AuthState.LoginUser =>
          unb64(l) match
            case Some(u) =>
              auth = Some(AuthState.LoginPassword(u))
              reply("334 " + b64("Password:"))
            case None => reply(s"501 ${enhanced("5.5.2", "cannot decode")}")
        case AuthState.LoginPassword(u) => unb64(l).fold(reply(s"501 ${enhanced("5.5.2", "cannot decode")}"))(p => check(u, p))
        case AuthState.XOAuth2Failed | AuthState.BearerFailed => reply(s"535 ${enhanced("5.7.8", "authentication credentials invalid")}")
        case AuthState.ScramFirst => scramFirst(l)
        case AuthState.ScramFinal(u, cfb, sf, nonce) => scramFinal(u, cfb, sf, nonce, l)
        case AuthState.ScramDone(u) =>
          if l.isEmpty then succeed(u) else reply(s"535 ${enhanced("5.7.8", "authentication failed")}")

  private def plain(response: String): Unit =
    unb64(if response == "=" then "" else response) match
      case Some(s) =>
        val parts = s.split("\u0000", -1)
        if parts.length == 3 then check(parts(1), parts(2)) else reply(s"501 ${enhanced("5.5.2", "malformed PLAIN response")}")
      case None => reply(s"501 ${enhanced("5.5.2", "cannot decode")}")

  private def check(u: String, p: String): Unit =
    if config.users.get(u).contains(p) then succeed(u) else reply(s"535 ${enhanced("5.7.8", "authentication credentials invalid")}")

  private def succeed(u: String): Unit =
    user = Some(u)
    reply(s"235 ${enhanced("2.7.0", "authentication successful")}")

  private def bearerError: String = b64("""{"status":"invalid_token","schemes":"bearer","scope":"https://mail.example/"}""")

  private def xoauth2(i: String): Unit =
    unb64(i) match
      case Some(s) =>
        val fields = s.split("\u0001").filter(_.nonEmpty).map(f => f.takeWhile(_ != '=') -> f.dropWhile(_ != '=').drop(1)).toMap
        val u      = fields.getOrElse("user", "")
        if fields.get("auth").contains("Bearer " + config.tokens.getOrElse(u, "\u0000")) then succeed(u)
        else
          auth = Some(AuthState.XOAuth2Failed)
          reply("334 " + bearerError)
      case None => reply(s"501 ${enhanced("5.5.2", "cannot decode")}")

  private def oauthBearer(i: String): Unit =
    unb64(i) match
      case Some(s) if s.startsWith("n,") =>
        val gs2    = s.substring(0, s.indexOf('\u0001') max 0)
        val u      = gs2.split(',').find(_.startsWith("a=")).map(_.drop(2).replace("=2C", ",").replace("=3D", "=")).getOrElse("")
        val fields = s.substring(gs2.length).split("\u0001").filter(_.nonEmpty).map(f => f.takeWhile(_ != '=') -> f.dropWhile(_ != '=').drop(1)).toMap
        if fields.get("auth").contains("Bearer " + config.tokens.getOrElse(u, "\u0000")) then succeed(u)
        else
          auth = Some(AuthState.BearerFailed)
          reply("334 " + bearerError)
      case _ => reply(s"501 ${enhanced("5.5.2", "malformed OAUTHBEARER response")}")

  private def attributes(message: String): Map[Char, String] =
    message.split(',').filter(a => a.length >= 2 && a.charAt(1) == '=').map(a => a.charAt(0) -> a.substring(2)).toMap

  private def scramFirst(i: String): Unit =
    unb64(i) match
      case Some(s) if s.startsWith("n,,") =>
        val bare  = s.substring(3)
        val a     = attributes(bare)
        val u     = a.getOrElse('n', "").replace("=2C", ",").replace("=3D", "=")
        val nonce = a.getOrElse('r', "") + config.scramServerNonce
        val first = s"r=$nonce,s=${java.util.Base64.getEncoder.encodeToString(config.scramSalt)},i=${config.scramIterations}"
        auth = Some(AuthState.ScramFinal(u, bare, first, nonce))
        reply("334 " + b64(first))
      case _ => reply(s"501 ${enhanced("5.5.2", "malformed SCRAM message")}")

  private def scramFinal(u: String, clientFirstBare: String, serverFirst: String, nonce: String, l: String): Unit =
    unb64(l) match
      case Some(s) =>
        val a            = attributes(s)
        val withoutProof = s.substring(0, math.max(0, s.lastIndexOf(",p=")))
        config.users.get(u) match
          case Some(password) if a.get('r').contains(nonce) && a.get('c').contains("biws") =>
            val salted      = Sha256.pbkdf2(password.getBytes(UTF_8), config.scramSalt, config.scramIterations, 32)
            val clientKey   = Sha256.hmac(salted, "Client Key".getBytes(UTF_8))
            val storedKey   = Sha256.digest(clientKey)
            val authMessage = s"$clientFirstBare,$serverFirst,$withoutProof".getBytes(UTF_8)
            val signature   = Sha256.hmac(storedKey, authMessage)
            val proof       = a.get('p').flatMap(p => scala.util.Try(java.util.Base64.getDecoder.decode(p)).toOption).getOrElse(Array.emptyByteArray)
            val recovered   = if proof.length == 32 then proof.indices.map(k => (proof(k) ^ signature(k)).toByte).toArray else Array.emptyByteArray
            if Sha256.same(Sha256.digest(recovered), storedKey) then
              val serverKey = Sha256.hmac(salted, "Server Key".getBytes(UTF_8))
              auth = Some(AuthState.ScramDone(u))
              reply("334 " + b64("v=" + java.util.Base64.getEncoder.encodeToString(Sha256.hmac(serverKey, authMessage))))
            else reply(s"535 ${enhanced("5.7.8", "authentication failed")}")
          case _ => reply(s"535 ${enhanced("5.7.8", "authentication failed")}")
      case None => reply(s"501 ${enhanced("5.5.2", "cannot decode")}")

  // --- The transaction ---------------------------------------------------------------------------------------------

  /** `FROM:<path> params` or `TO:<path> params`: the path and the parameters; None when malformed. */
  private def path(arg: String, keyword: String): Option[(String, Vector[String])] =
    if !arg.regionMatches(true, 0, keyword + ":", 0, keyword.length + 1) then None
    else
      val rest = arg.substring(keyword.length + 1).trim
      if !rest.startsWith("<") then None
      else
        // The path ends at the '>' outside a quoted local part.
        var i      = 1
        var quoted = false
        var end    = -1
        while end < 0 && i < rest.length do
          val c = rest.charAt(i)
          if c == '\\' && quoted then i += 1
          else if c == '"' then quoted = !quoted
          else if c == '>' && !quoted then end = i
          i += 1
        if end < 0 then None
        else Some((rest.substring(1, end), rest.substring(end + 1).trim.split(' ').filter(_.nonEmpty).toVector))

  private def mail(arg: String): Unit =
    if fault(Step.Mail, arg).isDefined then ()
    else if helo.isEmpty then reply(s"503 ${enhanced("5.5.1", "EHLO first")}")
    else if config.requireAuth && user.isEmpty then reply(s"530 ${enhanced("5.7.0", "authentication required")}")
    else if from.isDefined then reply(s"503 ${enhanced("5.5.1", "nested MAIL command")}")
    else
      path(arg, "FROM") match
        case None => reply(s"501 ${enhanced("5.5.4", "syntax: MAIL FROM:<address>")}")
        case Some((address, ps)) =>
          val size = ps.collectFirst { case p if p.toUpperCase.startsWith("SIZE=") => p.substring(5).toLongOption.getOrElse(-1L) }
          if address.exists(_ > 0x7f) && !ps.exists(_.equalsIgnoreCase("SMTPUTF8")) then
            reply(s"553 ${enhanced("5.6.7", "non-ASCII address without SMTPUTF8")}")
          else if size.exists(s => config.sizeLimit > 0 && s > config.sizeLimit) then
            reply(s"552 ${enhanced("5.3.4", "message size exceeds fixed limit")}")
          else
            from = Some(address)
            params = ps
            reply(s"250 ${enhanced("2.1.0", "sender OK")}")

  private def rcpt(arg: String): Unit =
    if fault(Step.Rcpt, arg).isDefined then ()
    else if from.isEmpty then reply(s"503 ${enhanced("5.5.1", "MAIL first")}")
    else
      path(arg, "TO") match
        case None => reply(s"501 ${enhanced("5.5.4", "syntax: RCPT TO:<address>")}")
        case Some((address, _)) =>
          if rcpts.length >= 100 then reply(s"452 ${enhanced("4.5.3", "too many recipients")}")
          else if address.exists(_ > 0x7f) && !params.exists(_.equalsIgnoreCase("SMTPUTF8")) then
            reply(s"553 ${enhanced("5.6.7", "non-ASCII address without SMTPUTF8")}")
          else
            rcpts :+= address
            reply(s"250 ${enhanced("2.1.5", "recipient OK")}")

  private def dataStart(): Unit =
    if fault(Step.Data, "").isDefined then ()
    else if from.isEmpty then reply(s"503 ${enhanced("5.5.1", "MAIL first")}")
    else if rcpts.isEmpty then reply(s"554 ${enhanced("5.5.1", "no valid recipients")}")
    else
      inData = true
      data.reset()
      bare = 0
      reply("354 end data with <CR><LF>.<CR><LF>")

  private def dataLine(raw: Array[Byte]): Unit =
    val crlf = raw.length >= 2 && raw(raw.length - 2) == '\r'
    if !crlf then bare += 1
    val content = java.util.Arrays.copyOf(raw, raw.length - (if crlf then 2 else 1))
    if content.length == 1 && content(0) == '.' then
      inData = false
      val bytes = data.toByteArray
      log += s"C: (message: ${bytes.length} octets)"
      log += "C: ."
      val summary = s"${from.getOrElse("")} ${rcpts.mkString(",")}"
      if fault(Step.EndOfData, summary).isEmpty then
        if config.sizeLimit > 0 && bytes.length > config.sizeLimit then reply(s"552 ${enhanced("5.3.4", "message size exceeds fixed limit")}")
        else
          record(Received(from.getOrElse(""), rcpts, params, bytes, tls, user, bare))
          reply(s"250 ${enhanced("2.0.0", "OK: queued")}")
      resetTransaction()
    else
      val unstuffed = if content.nonEmpty && content(0) == '.' then java.util.Arrays.copyOfRange(content, 1, content.length) else content
      data.write(unstuffed, 0, unstuffed.length)
      data.write('\r')
      data.write('\n')

/** A connection in memory (10.1): the server's session runs in the caller's thread. */
private final class MemoryConnection(session: ServerSession, implicitTls: Boolean, config: ServerConfig) extends Connection:
  private val inbound  = new java.io.ByteArrayOutputStream()
  private var pending  = Array.emptyByteArray
  private var at       = 0
  private var closed   = false
  private var stalled  = false
  private var wantsTls = false
  private var deaf     = false
  private var info: Option[TlsInfo] =
    if implicitTls then Some(MemoryConnection.tlsInfo) else None

  apply(session.greeting())

  private def apply(actions: Vector[Action]): Unit =
    actions.foreach {
      case Action.Send(b) =>
        inbound.write(b, 0, b.length)
      case Action.StartTls => wantsTls = true
      case Action.Close    => closed = true
      case Action.Stall    => stalled = true
      case Action.Deaf     => deaf = true
    }

  def read(buffer: Array[Byte], offset: Int, length: Int, timeoutMillis: Int): Int =
    if at >= pending.length && inbound.size > 0 then
      pending = inbound.toByteArray
      inbound.reset()
      at = 0
    if at < pending.length then
      val n = math.min(length, pending.length - at)
      System.arraycopy(pending, at, buffer, offset, n)
      at += n
      n
    else if closed then -1
    else throw SmtpException(SmtpFailure.Timeout(""))

  def write(buffer: Array[Byte], offset: Int, length: Int, timeoutMillis: Int): Unit =
    if closed then throw SmtpException(SmtpFailure.ConnectionLost("", "the server closed the connection"))
    if deaf then throw SmtpException(SmtpFailure.Timeout(""))
    if !stalled then apply(session.receive(buffer, offset, length))

  def startTls(timeoutMillis: Int): TlsInfo =
    if !wantsTls then throw SmtpException(SmtpFailure.Tls("the server did not start TLS", untrusted = false))
    config.faults.collectFirst { case Fault.TlsFails(untrusted) => untrusted }.foreach { untrusted =>
      closed = true
      session.closed()
      throw SmtpException(SmtpFailure.Tls(if untrusted then "certificate not trusted (test)" else "handshake failed (test)", untrusted))
    }
    wantsTls = false
    session.tlsStarted()
    info = Some(MemoryConnection.tlsInfo)
    info.get

  def tls: Option[TlsInfo] = info

  def localAddress: Option[String] = Some("[127.0.0.1]")

  def close(): Unit =
    closed = true
    session.closed()

private object MemoryConnection:
  val tlsInfo: TlsInfo = TlsInfo("TLSv1.3", "TLS_AES_128_GCM_SHA256 (in memory)", Nil, "")
