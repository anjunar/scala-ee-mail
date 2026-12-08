package com.anjunar.scalaee.mail.smtp

import com.anjunar.scalaee.mail.{MailError, Mailbox}
import com.anjunar.scalaee.mail.sasl.{Credential, Sasl, SaslMechanism}

/** A reply of the server (RFC 5321 4.2): its code, the enhanced status code where the server sends one (RFC 3463,
  * `5.7.8`), and its lines without the code.
  */
final case class SmtpReply(code: Int, enhanced: Option[String], lines: Vector[String]):
  def positive: Boolean  = code >= 200 && code < 400
  def transient: Boolean = code >= 400 && code < 500
  def permanent: Boolean = code >= 500
  def text: String       = lines.mkString(" ")

  override def toString: String = s"$code${enhanced.fold("")(" " + _)} ${text}".trim

/** How the connection is secured (docs/ARCHITECTURE.md 8.2). */
enum Security:
  /** TLS from the first byte (RFC 8314, port 465): the recommended mode. */
  case ImplicitTls

  /** STARTTLS (RFC 3207, port 587), required: without it nothing is sent, not even the credential. */
  case StartTls

  /** STARTTLS when the server offers it, plain text otherwise. Passwords and tokens are still sent only over TLS
    * (9.3); without TLS a mail can be sent only without authentication.
    */
  case StartTlsIfOffered

  /** Never TLS: for tests and the loopback. */
  case Plain

/** Milliseconds (docs/ARCHITECTURE.md 8.3). `connect`: to establish the TCP connection (each address); `read`: the
  * longest wait for any reply, from the greeting to the reply to DATA, and for the TLS handshake; `write`: the
  * longest a single write may block; `dataEnd`: the longest wait for the reply to the end of the message, which RFC
  * 5321 4.5.3.2.6 sets at 10 minutes because the server may check the message before it answers. A reply is waited
  * for as a whole: a server that sends one byte at a time cannot stretch the wait beyond these limits.
  */
final case class Timeouts(connect: Int = 30_000, read: Int = 60_000, write: Int = 60_000, dataEnd: Int = 600_000):
  require(connect > 0 && read > 0 && write > 0 && dataEnd > 0, "time-outs must be positive")

object Timeouts:
  /** The same limit for everything, as Jakarta Mail's `mail.smtp.connectiontimeout`, `timeout` and `writetimeout`
    * give it when an application sets all three to one value.
    */
  def all(millis: Int): Timeouts = Timeouts(millis, millis, millis, millis)

/** What the TLS layer negotiated: protocol, cipher suite, the server's certificate chain as DER, the SHA-256
  * fingerprint of its first certificate (hex with colons). In memory (the test kit) the chain is empty.
  */
final case class TlsInfo(protocol: String, cipherSuite: String, chain: Seq[Array[Byte]], fingerprint: String)

/** Why a mail was not accepted (docs/ARCHITECTURE.md 8.5). `phase` names the step: `connect`, `greeting`, `EHLO`,
  * `STARTTLS`, `TLS`, `AUTH`, `MAIL`, `RCPT`, `DATA`, `message`, `end of data`.
  */
enum SmtpFailure:
  /** The host could not be resolved or refused the connection. */
  case Unreachable(detail: String)

  /** The host resolves to an address the connector does not allow (`allowAddress`, 7.3): a setting to correct, not a
    * failure to wait out.
    */
  case NotAllowed(host: String, address: String)

  /** No complete reply (or no progress of a write) within the time-out of the phase. */
  case Timeout(phase: String)

  /** The connection broke or the server closed it. */
  case ConnectionLost(phase: String, detail: String)

  /** The TLS handshake failed; `untrusted`: the certificate chain or the host name did not check out. */
  case Tls(detail: String, untrusted: Boolean)

  /** `Security.StartTls` and the server does not offer STARTTLS. */
  case TlsUnavailable

  /** A credential was given and no mechanism the server offers fits it over this connection (9.3). */
  case AuthUnavailable(offered: Vector[String])

  /** The server refused the credential (`reply`), or the exchange failed on the client's side (`detail`). */
  case AuthFailed(reply: Option[SmtpReply], detail: String)

  /** A reply of 4xx or 5xx to a command. */
  case Rejected(phase: String, reply: SmtpReply)

  /** Recipients the server refused; without `sendPartial` one is enough to send nothing. */
  case RecipientsRejected(rejected: Vector[(Mailbox, SmtpReply)])

  /** The message is larger than the server's `SIZE` limit (RFC 1870). */
  case TooLarge(size: Long, limit: Long)

  /** The message needs an extension the server does not offer: `SMTPUTF8` (RFC 6531) or `8BITMIME` (RFC 6152). */
  case Unsupported(extension: String, detail: String)

  /** The mail could not be written (the writer's [[MailError]]), or the envelope holds no recipient. */
  case InvalidMessage(error: MailError)

  /** The server broke the protocol: a malformed reply, data after the reply to STARTTLS (RFC 3207 6). */
  case Protocol(detail: String)

  /** Whether trying again later may succeed: a failure of the network, a 4xx reply. Permanent: 5xx replies, refused
    * credentials, a message the server will never take, a certificate that does not check out.
    */
  def transient: Boolean = this match
    case Unreachable(_) | Timeout(_) | ConnectionLost(_, _) => true
    case Tls(_, untrusted)                                   => !untrusted
    case AuthFailed(reply, _)                                => reply.exists(_.transient)
    case Rejected(_, reply)                                  => reply.transient
    case RecipientsRejected(rejected)                        => rejected.forall(_._2.transient)
    case _                                                   => false

  /** The same failure in another phase, where the connection did not know it. */
  private[smtp] def at(phase: String): SmtpFailure = this match
    case Timeout("")              => Timeout(phase)
    case ConnectionLost("", d)    => ConnectionLost(phase, d)
    case other                    => other

/** Thrown by a [[Connection]] or a [[Connector]] for the failures of the network; the client makes a [[Submission]]
  * of it. The client itself throws nothing.
  */
final class SmtpException(val failure: SmtpFailure) extends RuntimeException(failure.toString, null, false, false)

/** The outcome of one submission (docs/ARCHITECTURE.md 8.5), the distinction an application's retry needs. */
enum Submission:
  /** The server took responsibility for the message (`250` after its end). `messageId`: the message's `Message-ID`
    * (none for a message written elsewhere without one); `rejected`: recipients the server refused,
    * with `sendPartial` only.
    */
  case Accepted(messageId: Option[String], reply: SmtpReply, rejected: Vector[(Mailbox, SmtpReply)])

  /** The server did not accept the message, for certain: nothing was delivered. Trying again is safe;
    * `failure.transient` says whether it may succeed.
    */
  case NotSent(failure: SmtpFailure)

  /** The end of the message was (or may have been) sent, and no reply came: the server may have accepted it. Never
    * retried automatically: a retry may deliver the message twice.
    */
  case Unknown(failure: SmtpFailure)

  def accepted: Boolean = this.isInstanceOf[Accepted]

/** The SMTP envelope (RFC 5321 3.3): the reverse path (None: the null path `<>`, for bounces) and the recipients. */
final case class Envelope(from: Option[Mailbox], recipients: Seq[Mailbox])

/** A byte stream to a server (docs/ARCHITECTURE.md 7.2). One caller at a time; failures of the network as an
  * [[SmtpException]] whose failure has an empty phase (`Timeout("")`, `ConnectionLost("", detail)`), which the client
  * fills in.
  */
trait Connection:
  /** Reads up to `length` bytes, waiting at most `timeoutMillis`; -1 at the end of the stream. */
  def read(buffer: Array[Byte], offset: Int, length: Int, timeoutMillis: Int): Int

  /** Writes all `length` bytes, failing when a write makes no progress for `timeoutMillis`. */
  def write(buffer: Array[Byte], offset: Int, length: Int, timeoutMillis: Int): Unit

  /** Starts TLS on the connection (STARTTLS): the handshake, the check of the chain and of the host name. */
  def startTls(timeoutMillis: Int): TlsInfo

  def tls: Option[TlsInfo]

  /** The local end as an address literal (`[192.0.2.7]`, `[IPv6:…]`), the EHLO argument of a client without a name
    * (RFC 5321 4.1.4); None where the connection has no address.
    */
  def localAddress: Option[String]

  def close(): Unit

/** Opens connections (docs/ARCHITECTURE.md 7.2). The JVM's is `smtp.jvm.JsseConnector`; the test kit's runs in memory. */
trait Connector:
  def connect(host: String, port: Int, implicitTls: Boolean, timeouts: Timeouts): Connection

/** Where and how to submit (docs/ARCHITECTURE.md 8.1).
  *
  *   - `clientName`: the EHLO argument; by default the connection's local address as an address literal, else
  *     `localhost` (8.4).
  *   - `mechanisms`: the SASL mechanisms to choose from (9.2).
  *   - `sendPartial`: send to the recipients the server accepts even when it refuses some (Jakarta Mail's
  *     `mail.smtp.sendpartial`); by default one refused recipient sends nothing.
  *   - `pipelining`: MAIL and RCPT in one round trip where the server offers PIPELINING (RFC 2920); DATA always waits
  *     for the replies to RCPT (8.4).
  *   - `plaintextPasswords`: PLAIN, LOGIN and the bearer mechanisms without TLS; for tests against the loopback only.
  *   - `trace`: receives the dialogue, a line at a time (`C: EHLO …`, `S: 250 …`), the credentials of AUTH replaced by
  *     `***` (Jakarta Mail's `mail.debug`).
  */
final case class SmtpSettings(
    host: String,
    port: Int = 587,
    security: Security = Security.StartTls,
    credential: Option[Credential] = None,
    timeouts: Timeouts = Timeouts(),
    clientName: Option[String] = None,
    mechanisms: Seq[SaslMechanism] = Sasl.mechanisms,
    sendPartial: Boolean = false,
    pipelining: Boolean = true,
    plaintextPasswords: Boolean = false,
    trace: Option[String => Unit] = None
):
  require(host != null && host.nonEmpty && !host.exists(c => c <= ' ' || c == 0x7f), "a host name")
  require(port > 0 && port < 65536, "a port between 1 and 65535")
  clientName.foreach(n =>
    require(n.nonEmpty && n.length <= 255 && n.forall(c => c > ' ' && c < 0x7f), "a client name of printable ASCII without spaces")
  )
