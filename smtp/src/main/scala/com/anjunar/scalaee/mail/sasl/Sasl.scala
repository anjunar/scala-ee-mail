package com.anjunar.scalaee.mail.sasl

import java.nio.charset.StandardCharsets.UTF_8

// SASL for SMTP (docs/ARCHITECTURE.md 9), ported from JMail's protocol-sasl without its beans: OAUTHBEARER and XOAUTH2
// for tokens; SCRAM-SHA-256, PLAIN and LOGIN for passwords, PLAIN and LOGIN and the token mechanisms only over TLS. No
// CRAM-MD5, no DIGEST-MD5. Messages are bytes; the SMTP client encodes them in base64 (RFC 4954).

/** What the client authenticates with (9.1). `toString` never shows the secret. */
enum Credential:
  /** A user name and a password, for SCRAM-SHA-256, PLAIN and LOGIN. */
  case Password(user: String, password: String)

  /** A user name and an OAuth 2 bearer token, for OAUTHBEARER (RFC 7628) and XOAUTH2. */
  case Token(user: String, token: String)

  override def toString: String = this match
    case Password(u, _) => s"Password($u, ***)"
    case Token(u, _)    => s"Token($u, ***)"

/** A mechanism refused or could not finish an exchange: a server that does not know the password (SCRAM), a message
  * that is not one of the mechanism's, a credential with characters the mechanism cannot carry. The SMTP client cancels
  * the exchange and reports it as `SmtpFailure.AuthFailed` (8.5).
  */
final class SaslException(message: String) extends RuntimeException(message, null, false, false)

/** One exchange (RFC 4422 3): the client's initial response, then an answer to each challenge of the server. */
trait SaslExchange:
  /** The first message of the client; None for a mechanism that waits for the server's first challenge (LOGIN). */
  def initial: Option[Array[Byte]]

  /** The answer to a challenge. SCRAM checks the server's signature in its last challenge and throws a
    * [[SaslException]] when it is wrong.
    */
  def respond(challenge: Array[Byte]): Array[Byte]

  /** The server reported success (SMTP 235). SCRAM throws a [[SaslException]] unless it has verified the server's
    * signature: a server that cannot prove it knows the password is not trusted with the message.
    */
  def success(): Unit = ()

/** A SASL mechanism (9.2). Immutable: `start` makes the exchange, which holds the state of one authentication. */
trait SaslMechanism:
  /** The name the server announces in its `AUTH` extension (`PLAIN`). */
  def name: String

  /** Higher is preferred among the mechanisms the server offers and the credential fits. */
  def preference: Int

  /** Whether the mechanism can use the credential; `encrypted`: the connection runs over TLS. */
  def accepts(credential: Credential, encrypted: Boolean): Boolean

  /** An exchange for the credential, with the server at `host` and `port` (OAUTHBEARER names them). */
  def start(credential: Credential, host: String, port: Int): SaslExchange

object Sasl:
  /** The mechanisms of 9.2 in their order of preference: OAUTHBEARER, XOAUTH2, SCRAM-SHA-256 (where the platform has a
    * secure random source, 9.4), PLAIN, LOGIN.
    */
  val mechanisms: Seq[SaslMechanism] =
    Seq(OAuthBearer, XOAuth2) ++ SecureRandomSource.bytes.map(r => ScramSha256(r)).toSeq ++ Seq(Plain, Login)

  /** The best mechanism the server offers (names in any case) for the credential, or None (9.3). */
  def choose(mechanisms: Seq[SaslMechanism], offered: Set[String], credential: Credential, encrypted: Boolean): Option[SaslMechanism] =
    val upper = offered.map(upperAscii)
    mechanisms.filter(m => upper.contains(upperAscii(m.name)) && m.accepts(credential, encrypted)).sortBy(-_.preference).headOption

  /** RFC 5802 5.1: `=` and `,` in a user name. */
  def saslName(user: String): String =
    val b = new StringBuilder
    user.foreach {
      case '=' => b ++= "=3D"
      case ',' => b ++= "=2C"
      case c   => b += c
    }
    b.toString

  private[sasl] def upperAscii(s: String): String = s.map(c => if c >= 'a' && c <= 'z' then (c - 32).toChar else c)

  private[sasl] def failed(detail: String): Nothing = throw SaslException(detail)

  /** Refuses NUL, the separators of PLAIN and of the bearer formats (^A), and line breaks: a credential that holds
    * them would make another message than the one meant (9.2).
    */
  private[sasl] def clean(what: String, s: String): String =
    if s == null then failed(s"$what is null")
    if s.exists(c => c == 0 || c == 1 || c == '\r' || c == '\n') then failed(s"$what holds a control character the mechanism cannot carry")
    s

/** PLAIN (RFC 4616): `\0user\0password`. Only over TLS. */
object Plain extends SaslMechanism:
  def name: String    = "PLAIN"
  def preference: Int = 20
  def accepts(credential: Credential, encrypted: Boolean): Boolean = encrypted && credential.isInstanceOf[Credential.Password]

  def start(credential: Credential, host: String, port: Int): SaslExchange = credential match
    case Credential.Password(user, password) =>
      val message = s"\u0000${Sasl.clean("the user name", user)}\u0000${Sasl.clean("the password", password)}".getBytes(UTF_8)
      new SaslExchange:
        def initial: Option[Array[Byte]]                = Some(message)
        def respond(challenge: Array[Byte]): Array[Byte] = Array.emptyByteArray
    case _ => Sasl.failed("PLAIN needs a password")

/** LOGIN (draft-murchison-sasl-login-00): the user name, then the password, each on request. Only over TLS. */
object Login extends SaslMechanism:
  def name: String    = "LOGIN"
  def preference: Int = 10
  def accepts(credential: Credential, encrypted: Boolean): Boolean = encrypted && credential.isInstanceOf[Credential.Password]

  def start(credential: Credential, host: String, port: Int): SaslExchange = credential match
    case Credential.Password(user, password) =>
      val u = Sasl.clean("the user name", user).getBytes(UTF_8)
      val p = Sasl.clean("the password", password).getBytes(UTF_8)
      new SaslExchange:
        private var step                                 = 0
        def initial: Option[Array[Byte]]                = None
        def respond(challenge: Array[Byte]): Array[Byte] =
          step += 1
          step match
            case 1 => u
            case 2 => p
            case _ => Sasl.failed("LOGIN: a third challenge")
    case _ => Sasl.failed("LOGIN needs a password")

/** XOAUTH2 (Google, Microsoft): `user=…^Aauth=Bearer …^A^A`. A failure comes as a challenge with a JSON text, which
  * the client answers with an empty response (the server then replies 535). Only over TLS.
  */
object XOAuth2 extends SaslMechanism:
  def name: String    = "XOAUTH2"
  def preference: Int = 90
  def accepts(credential: Credential, encrypted: Boolean): Boolean = encrypted && credential.isInstanceOf[Credential.Token]

  def start(credential: Credential, host: String, port: Int): SaslExchange = credential match
    case Credential.Token(user, token) =>
      val message = s"user=${Sasl.clean("the user name", user)}\u0001auth=Bearer ${Sasl.clean("the token", token)}\u0001\u0001".getBytes(UTF_8)
      new SaslExchange:
        def initial: Option[Array[Byte]]                = Some(message)
        def respond(challenge: Array[Byte]): Array[Byte] = Array.emptyByteArray
    case _ => Sasl.failed("XOAUTH2 needs a token")

/** OAUTHBEARER (RFC 7628): a GS2 header, host, port and the bearer token. A failure comes as a challenge with a JSON
  * text, which the client answers with `^A` (RFC 7628 3.2.3). Only over TLS.
  */
object OAuthBearer extends SaslMechanism:
  def name: String    = "OAUTHBEARER"
  def preference: Int = 100
  def accepts(credential: Credential, encrypted: Boolean): Boolean = encrypted && credential.isInstanceOf[Credential.Token]

  def start(credential: Credential, host: String, port: Int): SaslExchange = credential match
    case Credential.Token(user, token) =>
      val message =
        s"n,a=${Sasl.saslName(Sasl.clean("the user name", user))},\u0001host=${Sasl.clean("the host", host)}\u0001port=$port\u0001auth=Bearer ${Sasl.clean("the token", token)}\u0001\u0001"
          .getBytes(UTF_8)
      new SaslExchange:
        def initial: Option[Array[Byte]]                = Some(message)
        def respond(challenge: Array[Byte]): Array[Byte] = Array[Byte](1)
    case _ => Sasl.failed("OAUTHBEARER needs a token")

/** SCRAM-SHA-256 (RFC 5802, RFC 7677) without channel binding. The server proves that it knows the password too: a
  * wrong or missing signature ends the exchange with a [[SaslException]]. Passwords are used as their UTF-8 bytes;
  * SASLprep (RFC 4013) is not applied, which matters only for passwords beyond ASCII (Q-ML6). Allowed without TLS:
  * the password never crosses the connection. `random` gives the client nonce's bytes (18, as base64 24 characters).
  */
final class ScramSha256(random: Int => Array[Byte]) extends SaslMechanism:
  def name: String    = "SCRAM-SHA-256"
  def preference: Int = 50
  def accepts(credential: Credential, encrypted: Boolean): Boolean = credential.isInstanceOf[Credential.Password]

  def start(credential: Credential, host: String, port: Int): SaslExchange =
    exchange(credential, java.util.Base64.getEncoder.withoutPadding.encodeToString(random(18)))

  /** With a given client nonce: the test vectors of RFC 7677 use one. */
  def exchange(credential: Credential, clientNonce: String): SaslExchange = credential match
    case Credential.Password(user, password) =>
      if clientNonce.isEmpty || clientNonce.exists(c => c <= ' ' || c > '~' || c == ',') then Sasl.failed("SCRAM: a client nonce of printable characters but ','")
      ScramExchange(Sasl.clean("the user name", user), Sasl.clean("the password", password), clientNonce)
    case _ => Sasl.failed("SCRAM-SHA-256 needs a password")

private final class ScramExchange(user: String, password: String, clientNonce: String) extends SaslExchange:
  private val b64             = java.util.Base64.getEncoder
  private val clientFirstBare = s"n=${Sasl.saslName(user)},r=$clientNonce"
  private var serverSignature = Option.empty[Array[Byte]]
  private var verified        = false

  def initial: Option[Array[Byte]] = Some(("n,," + clientFirstBare).getBytes(UTF_8))

  def respond(challenge: Array[Byte]): Array[Byte] =
    val text = String(challenge, UTF_8)
    if verified then Sasl.failed("SCRAM: a challenge after the server's signature")
    serverSignature match
      case None    => clientFinal(text)
      case Some(_) =>
        verify(text)
        Array.emptyByteArray

  override def success(): Unit =
    if !verified then Sasl.failed("SCRAM: the server reported success without proving that it knows the password")

  private def attributes(message: String): Map[Char, String] =
    val out  = Map.newBuilder[Char, String]
    var from = 0
    while from < message.length do
      val comma = message.indexOf(',', from) match
        case -1 => message.length
        case k  => k
      if comma - from >= 2 && message.charAt(from + 1) == '=' then out += message.charAt(from) -> message.substring(from + 2, comma)
      from = comma + 1
    out.result()

  private def base64(what: String, s: String): Array[Byte] =
    try java.util.Base64.getDecoder.decode(s)
    catch case _: IllegalArgumentException => Sasl.failed(s"SCRAM: the $what is no base64")

  private def clientFinal(serverFirst: String): Array[Byte] =
    val a = attributes(serverFirst)
    a.get('e').foreach(e => Sasl.failed(s"SCRAM: $e"))
    if a.contains('m') then Sasl.failed("SCRAM: an extension the client does not know (m=)")
    val nonce      = a.getOrElse('r', Sasl.failed("SCRAM: no nonce"))
    val salt       = a.get('s').map(base64("salt", _)).getOrElse(Sasl.failed("SCRAM: no salt"))
    val iterations = a.get('i').flatMap(_.toIntOption).getOrElse(Sasl.failed("SCRAM: no iteration count"))
    if !nonce.startsWith(clientNonce) || nonce.length == clientNonce.length then Sasl.failed("SCRAM: the server's nonce does not extend ours")
    if iterations < 4096 || iterations > 1_000_000 then Sasl.failed(s"SCRAM: iteration count $iterations (RFC 7677 4: at least 4096)")
    val salted          = Sha256.pbkdf2(password.getBytes(UTF_8), salt, iterations, 32)
    val clientKey       = Sha256.hmac(salted, "Client Key".getBytes(UTF_8))
    val storedKey       = Sha256.digest(clientKey)
    val withoutProof    = s"c=${b64.encodeToString("n,,".getBytes(UTF_8))},r=$nonce"
    val authMessage     = s"$clientFirstBare,$serverFirst,$withoutProof".getBytes(UTF_8)
    val clientSignature = Sha256.hmac(storedKey, authMessage)
    val proof           = clientKey.indices.map(i => (clientKey(i) ^ clientSignature(i)).toByte).toArray
    val serverKey       = Sha256.hmac(salted, "Server Key".getBytes(UTF_8))
    serverSignature = Some(Sha256.hmac(serverKey, authMessage))
    s"$withoutProof,p=${b64.encodeToString(proof)}".getBytes(UTF_8)

  private def verify(serverFinal: String): Unit =
    val a = attributes(serverFinal)
    a.get('e').foreach(e => Sasl.failed(s"SCRAM: $e"))
    val v = a.get('v').map(base64("server signature", _)).getOrElse(Sasl.failed("SCRAM: no server signature"))
    if !serverSignature.exists(Sha256.same(_, v)) then Sasl.failed("SCRAM: the server's signature is wrong")
    verified = true
