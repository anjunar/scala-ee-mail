# Scala EE Mail: architecture

Draft 0.2, 2026-12-08. A new member of the Scala EE family, decided by the owner on 2026-12-08 (14:20 local, "Sonst bin
ich mit allem einverstanden"; `ANJUNAR-STACK-PLAN.md` Q-AS3, item A-M1; audit finding F-AS17). Ids: decisions `ADR-MLn`,
open questions `Q-MLn`, findings `F-MLn`, requests to others `XR-MLn` (JMail's ids are `-Mn`; `ML` keeps them apart).

## 1. Purpose and scope

The Anjunar stack sends mail with Jakarta Mail on Angus Mail 2.0.5 (`features/mail/domain/…/SmtpMailTransport.scala`):
a confirmation or notification as `multipart/alternative` of a text and an HTML version, its own `Message-ID`, SMTP
submission with STARTTLS and AUTH, time-outs, and a worker (`MailWorker.scala`) that retries what failed. When the stack
moves to Scala EE, this member takes Jakarta Mail's place: MIME messages and SMTP submission in pure Scala 3, on the
JVM, Scala.js and Scala Native, with outcomes a retrying worker can act on without guessing (8.5).

The core is JMail's `mime` module (its reader, at JMail's `6fad691`), ported without change of behaviour but for the
fixes of 13, and a writer added to it. The SMTP client is JMail's phase 3, written here; its SASL mechanisms are JMail's
`protocol-sasl` without its beans.

**Only what submission needs.** Left out on purpose, each an addition later if an application needs it:

| Left out | Why / what happens instead |
|---|---|
| IMAP, POP3, folders, stores | JMail has them (`protocol-imap`); the stack only sends |
| A delivery agent (MX lookup, sending to the recipient's server on port 25) | Submission to the operator's or tenant's relay (RFC 6409), as the stack does today |
| A queue, retries, a scheduler | The application's: the stack's worker keeps its table; this member says which outcome may be retried (8.5) |
| `javax.mail`'s API (`Session`, `Transport`, `MimeMessage`, properties) | Scala types: `Mail`, `Body`, `SmtpSettings`, `SmtpClient`, `Submission` (5 to 8) |
| S/MIME, DKIM signing, `multipart/signed` | The relay signs (DKIM), as for the stack today |
| CRAM-MD5, DIGEST-MD5, NTLM, GSSAPI | Obsolete or Windows-only; OAUTHBEARER, XOAUTH2, SCRAM-SHA-256, PLAIN and LOGIN cover the providers (9.2) |
| DSN (`NOTIFY`, `RET`), `CHUNKING`/`BDAT`, `REQUIRETLS` | Nothing in the stack asks for them |
| Client certificates | `JsseConnector` takes an `SSLContext`, which may hold keys; nothing more is built for them |

## 2. The owner's rules, as they apply here

As in every member: the concepts and ergonomics of Jakarta EE, not its API (a Jakarta Mail user finds the message, its
parts, the transport and its properties in the same roles); Scala types in the API (`Option`, `Seq`, `Either`, no
`null`); closed world, no class-path scanning, no `java.lang.reflect`; the platforms the family builds for. The licence
is MIT. Nothing is pushed or published without the owner.

What does not apply: Scala EE Reflection. Nothing here is described or dispatched to (no beans, no annotations, no
application classes to call), so the member depends on no other member of the family (4.1), and the family's move to
Reflection 1.0.1 (F-AS13) does not touch it. A CDI integration is not needed either: the stack's transport is its own
bean and holds an `SmtpClient` (12.4).

## 3. What the stack uses, and where it goes

| Jakarta Mail in the stack | Scala EE Mail |
|---|---|
| `Session.getInstance(properties, authenticator)`; `mail.smtp.host`, `port`, `auth`, `starttls.enable`, `starttls.required`, `ssl.checkserveridentity` | `SmtpSettings(host, port, security, credential)` (8.1); `Security.StartTls` for `starttls.required`, `StartTlsIfOffered` for `enable` alone (8.2); the host name is always checked (7.3) |
| `mail.smtp.connectiontimeout`, `timeout`, `writetimeout` | `Timeouts(connect, read, write, dataEnd)`, `Timeouts.all(millis)` for one value (8.3) |
| `MimeMessage`, `setFrom`, `setRecipient(TO, …)`, `setSubject(subject, "UTF-8")` | `Mail(from, to, subject, body)` (6.1) |
| `MimeMultipart("alternative")` of `setText(text, "UTF-8")` and `setContent(html, "text/html; charset=UTF-8")` | `Body.alternative(Body.text(text), Body.html(html))` (6.2) |
| `updateMessageID()` overridden with the stored identifier | `Mail(messageId = Some(id))`, or `mail.prepared()` to generate and store one (6.6) |
| `InternetAddress(text, true).validate()` | `Mailbox(text)` or `Mailbox.parse(text): Either[String, Mailbox]` (6.3) |
| `transport.connect()`, `sendMessage(message, recipients)`, `close()` | `SmtpClient(settings, JsseConnector(…)).send(mail)` (8) |
| `SmtpConnectionFailure` around `connect()`, any other exception as "unknown" | `Submission.Accepted`, `NotSent(failure)` with `failure.transient`, `Unknown(failure)` (8.5) |
| `SmtpDestination.requirePublic(host)` before `connect()` | `JsseConnector(allowAddress = SmtpDestination.publicAddress)`: one resolution, checked, then connected (7.3) |

## 4. Modules

| Module | Artifact | Depends on | Platforms |
|---|---|---|---|
| `core/` | `scala-ee-mail` | the Scala library | JVM, Scala.js, Scala Native |
| `smtp/` | `scala-ee-mail-smtp` | the core | JVM (with `smtp.jvm.JsseConnector`), Scala.js, Scala Native |
| `testkit/` | `scala-ee-mail-testkit` | the core, smtp | JVM (with the socket server), Scala.js, Scala Native |
| `tests/` | not published | the above, MUnit, munit-scalacheck | JVM, Node.js, native image, Scala Native |
| `reference/` | not published | the above, Angus Mail 2.0.5 | JVM |
| `pilot/` | not published | the above, Angus Mail 2.0.5 | JVM |

### 4.1 Dependencies

The published modules depend on the Scala library and on each other, nothing else: no Jakarta API, no other member of
the family, no Scala EE Reflection (2). Angus Mail is a dependency of `reference/` and `pilot/` only. The forbidden-API
check (12.5) holds this for the class files, the sources and the resolved dependencies.

### 4.2 What the published code may use

The class files of the core, smtp and the testkit use no `java.lang.reflect`, no `ServiceLoader`, no locks, atomics or
`VarHandle`s, no `lazy val`, no files, no `java.net`, no `scala.Console` or `scala.io`, no `scala.scalajs` in shared
code, nothing of `jakarta.` or `javax.`. In memory `java.io.ByteArrayOutputStream` is allowed. The JVM connector and the
test kit's socket server (`smtp.jvm`, `testkit.jvm`) may in addition use sockets, TLS (`javax.net`), java.io's streams,
`java.security`'s digests, key stores and `SecureRandom`, and `java.util.concurrent`'s executors, threads and monitors.

### 4.3 Versions

Scala 3.9.0 (LTS), sbt 2.1.2, Scala.js 1.23.0, Scala Native 0.5.13, MUnit 1.2.0; GraalVM 25.0.4.1 for the native image
of the conformance program; Node.js for Scala.js. The version is `1.1.0-SNAPSHOT`, the family's line: the first
release is the family's 1.1 (`docs/release.md`).

### 4.4 Platforms

The core and smtp are shared sources; only the secure random source (9.4) and the JVM connector (7.3) differ by
platform. Shared code uses no `java.time` (`MailTime` and `MailDate` count milliseconds, `MailDate` formats and reads
RFC 5322 dates by hand) and no regular expressions (`String.split` takes one; the core splits by hand): both would
pull large parts of the JDK into Scala.js and Scala Native or behave differently there.

As in the siblings, `SCALA_EE_SCALA_VERSION` sets the Scala version of the whole build when it is loaded (the Scala Next
axis); MiMa compares only builds of the release's Scala version (12.6).

## 5. Reading (`com.anjunar.scalaee.mail.mime`)

The reader is JMail's. It is here because the writer is checked against it (12.1), the test server parses what it
receives (10.3), and an application that receives mail (bounces, replies) needs it.

### 5.1 The parser

`MimeParser.parse(bytes, charsets, limits, fallback)` reads a whole message into a `MimeMessage`: header fields as they
arrived, the tree of parts (multipart, `message/rfc822` and `message/global` inside), each part's body as offsets into
the bytes. It never throws for a malformed message: what it repairs is a `Defect` (a missing boundary, a header line
without colon, bad base64, …). A message beyond `MimeLimits` (header bytes, fields, depth, parts: JMail's B-M10) is
refused rather than read in part.

### 5.2 Header fields and text

`Headers.raw(name)` gives a field as characters: UTF-8 where it is valid (RFC 6532), the fallback charset
(`windows-1252`) otherwise; `text(name)` decodes RFC 2047 encoded words; `addresses(name)` reads address lists with the
obsolete syntax of RFC 5322 4.4 (groups flattened, routes dropped, a comment after a bare address as its name). Encoded
words are decoded inside quoted strings too, as mail programs do: senders put them there.

### 5.3 Parameters and file names

`ContentType` and `Disposition` read their parameters with RFC 2231 (continuations, charsets) and decode encoded words
in values, since Outlook and Thunderbird write file names as `filename="=?utf-8?B?…?="`. A value that looks like an
encoded word is therefore written by the writer in RFC 2231's form (6.3), so that it is read back as it was.

### 5.4 The message view

`MimeMessage` gives what a list and a reading pane need: `subject`, `from`, `to`, `cc`, `replyTo`, `messageId`, `date`,
`plainText` and `htmlText` (the first text of each kind outside attachments, `format=flowed` joined), `attachments`
(every part with the disposition `attachment`, and every part but a text, a multipart or a message with a file name:
an inline image with one counts), and `defects`.

## 6. Writing (`com.anjunar.scalaee.mail`, `mime.MimeWriter`)

`mail.toBytes(options)` writes RFC 5322 with MIME: every line ends in CRLF and is at most 998 octets; header lines are
folded at 78 characters where they can be. The same mail and the same `WriteOptions` give the same bytes on every
platform (the conformance program checks it, 12.2).

### 6.1 The mail

`Mail(from, to, cc, bcc, replyTo, sender, subject, body, date, messageId, inReplyTo, references, headers)`: immutable,
the fields of RFC 5322 3.6 a sender sets. `bcc` is checked and never written; it is part of the envelope only.
`recipients` is the envelope: `to`, `cc` and `bcc`, each address once. `headers` adds fields; a field the writer writes
itself (`Date`, `From`, `Content-Type`, …) is refused there.

### 6.2 The body

`Body.Text(text, subtype)`, `Body.Bytes(mimeType, data, filename, disposition, contentId, description)`,
`Body.Multipart(subtype, parts)`, `Body.Message(bytes)`. The helpers build the usual shapes: `alternative`, `mixed`,
`related(root, resources*)`, `attachment`, `inline` (a `cid:` resource), and `Body.of(text, html, inline,
attachments)`, the tree a mail program writes (`mixed` of `related` of `alternative`, every level with one part left
out).

### 6.3 Mailboxes, header text and parameters

`Mailbox(name, local, domain)`; `Mailbox.parse` reads `Name <a@b>` or a bare address, `Mailbox.check` what the writer
and the envelope accept: a dot-atom or quoted local part, a domain of labels or an address literal, no line breaks,
RFC 5321's lengths. Display names and unstructured text beyond printable ASCII, or text that looks like an encoded word,
are written as RFC 2047 encoded words (`B` or `Q`, whichever is shorter, UTF-8, never splitting a character);
parameter values beyond ASCII, longer than 60 characters, or holding `=?` in RFC 2231's form. With `utf8Headers`
(RFC 6532) text is written as raw UTF-8 instead, and an address beyond ASCII is allowed: only for a server with
SMTPUTF8 (8.6).

### 6.4 Charsets and transfer encodings

Text is always UTF-8, its line breaks CRLF. Its transfer encoding: `7bit` when every octet is ASCII without NUL and no
line is longer than 998 octets; otherwise `quoted-printable` when fewer octets lie beyond ASCII than within it (Jakarta
Mail's rule), `base64` when more do. Bytes are base64. The message ends with a line break: a text that ends with one
keeps it as its own; one that does not gets the message's last CRLF, which in `7bit` and quoted-printable is read as
part of the text and in base64 is not.

Reading uses the platform's charsets (`java.nio.charset`, on Scala.js and Scala Native those they implement) and the
built-in ones every platform has (UTF-8, windows-1252 by table, UTF-7); an unknown charset is read as windows-1252 and
reported. Text declared as ASCII or Latin-1 that is well-formed UTF-8 is read as UTF-8.

### 6.5 Refusals

Input that would make a wrong message is refused with `MailException(MailError.Invalid(what, reason))`: a line break in
a header value, a mailbox `Mailbox.check` refuses, a `Message-ID` that is not one, a field the writer owns. Limits are
`MailError.LimitExceeded`. The SMTP client turns both into `SmtpFailure.InvalidMessage` (8.5).

### 6.6 Date and Message-ID

What the mail does not set is generated: `Date` from `options.clock` (a `MailTime`: milliseconds and the sender's offset
in minutes), `Message-ID` as `<time in base 36>.<16 random letters and digits>@<domain>`, the domain from
`options.messageIdDomain` or `from`'s. Boundaries are `=_` and 24 random letters and digits (`=_` occurs neither in
base64 nor in quoted-printable). Both need to be unique, not secret: `options.random` is a shared `scala.util.Random`.

`mail.prepared(options)` returns the mail with both set. An application that retries stores the prepared mail (or its
`Message-ID`) before the first attempt, so that every attempt sends the same identifier and a recipient's program can
tell a duplicate (8.5). The stack does this already with its own identifier.

## 7. Connections

### 7.1 Why a seam

The SMTP client speaks to a `Connection`, not to a socket: the same client runs over the JDK's sockets, in memory
against the test server on every platform (10), and over whatever a Node.js or Native application brings. Only the JVM
has a connector in this member (ADR-ML3).

### 7.2 Connection and Connector

`Connector.connect(host, port, implicitTls, timeouts): Connection`. A `Connection` reads with a time-out, writes all
bytes (failing when a write makes no progress within its time-out), starts TLS for STARTTLS, reports its `TlsInfo`
(protocol, cipher suite, chain, SHA-256 fingerprint) and its local address. Failures of the network are an
`SmtpException` whose failure has an empty phase, which the client fills in.

### 7.3 The JVM connector

`smtp.jvm.JsseConnector(sslContext, allowAddress, resolve)`:

- TLS 1.3 and 1.2 only, with the `SSLContext`'s trust (by default the JDK's `cacerts`), the host name checked against
  the certificate as for HTTPS (RFC 6125, RFC 8314 5.5). A chain or name that does not check out is
  `Tls(detail, untrusted = true)`, a permanent failure.
- The host is resolved once (`resolve`, by default `InetAddress.getAllByName`), every address is checked with
  `allowAddress`, and the connection goes to a checked address: a name cannot resolve to an allowed address for the check
  and to another one for the connection (DNS rebinding). One refused address refuses the host: `NotAllowed(host,
  address)`, permanent. The addresses are tried in order, each with the connect time-out.
- Reads wait with the socket's time-out set to what is left of the reply's. Writes are watched by one daemon thread,
  which closes the TCP socket (under TLS too, whose socket can block on its own lock) when a write makes no progress
  within the write time-out.

## 8. SMTP submission (`com.anjunar.scalaee.mail.smtp`)

### 8.1 Settings

`SmtpSettings(host, port = 587, security = StartTls, credential, timeouts, clientName, mechanisms, sendPartial = false,
pipelining = true, plaintextPasswords = false, trace)`. `trace` receives the dialogue a line at a time with the
credentials of AUTH replaced by `***` (Jakarta Mail's `mail.debug`); `plaintextPasswords` allows PLAIN, LOGIN and the
bearer mechanisms without TLS, for tests against the loopback only.

### 8.2 Security

`ImplicitTls` (RFC 8314, port 465, the recommended mode), `StartTls` (required: without it nothing is sent, not even the
credential), `StartTlsIfOffered` (STARTTLS when the server offers it, plain text otherwise; a password or token is still
sent only over TLS, 9.3), `Plain` (tests and the loopback).

### 8.3 Time-outs

`connect` (each address), `read` (any reply from the greeting to the reply to DATA, and the TLS handshake), `write` (a
single write without progress), `dataEnd` (the reply to the end of the message; RFC 5321 4.5.3.2.6 sets 10 minutes
because the server may check the message first). A reply is waited for as a whole: a server that sends one byte at a
time cannot stretch the wait.

### 8.4 The dialogue

Greeting (`220`; anything else is `Rejected("greeting", …)`); `EHLO` with `clientName`, by default the connection's
local address as an address literal (`[192.0.2.7]`, RFC 5321 4.1.4), else `localhost`; `HELO` when the server answers
EHLO with 500 or 502 (then no extensions: no STARTTLS, no AUTH). STARTTLS: data the server sent after its `220` is a
`Protocol` failure (RFC 3207 6, the injection of CVE-2011-0411), then the handshake and EHLO again. AUTH with the
mechanism of 9.3, its exchange cancelled with `*` when the mechanism fails on the client's side. With `PIPELINING`
(RFC 2920) MAIL and every RCPT go in one write; DATA always waits for the replies to RCPT. After a failed transaction a
session sends `RSET` before the next mail. A session that fails in the dialogue but is still in step ends with `QUIT`
(RFC 5321 4.1.1.10); not after a 421, a time-out or a lost connection.

`client.send(mail)` opens a connection for one mail; `client.open()` gives an `SmtpSession` for one mail after another.

### 8.5 Outcomes

```scala
enum Submission:
  case Accepted(messageId: Option[String], reply: SmtpReply, rejected: Vector[(Mailbox, SmtpReply)])
  case NotSent(failure: SmtpFailure)   // nothing delivered, for certain: a retry is safe
  case Unknown(failure: SmtpFailure)   // the end of data went out, no reply came: never retried automatically
```

The client throws nothing but for programming errors (a `null` mail). `SmtpFailure` names what happened:
`Unreachable`, `NotAllowed`, `Timeout(phase)`, `ConnectionLost(phase, detail)`, `Tls(detail, untrusted)`,
`TlsUnavailable`, `AuthUnavailable(offered)`, `AuthFailed(reply, detail)`, `Rejected(phase, reply)`,
`RecipientsRejected(rejected)`, `TooLarge(size, limit)`, `Unsupported(extension, detail)`, `InvalidMessage(error)`,
`Protocol(detail)`. `failure.transient` says whether trying again later may succeed: a failure of the network, a 4xx
reply, a TLS failure that is not one of trust. Permanent: 5xx replies, refused credentials, a message the server will
never take, an untrusted certificate, a disallowed address, a missing STARTTLS or mechanism.

The line between `NotSent` and `Unknown` is the end of data: once its `.` has gone out, the server may have taken the
message, so a time-out or a lost connection there is `Unknown`. A retry would risk a duplicate; the same `Message-ID`
(6.6) lets the recipient's program recognize one.

Without `sendPartial` one refused recipient sends nothing (`RecipientsRejected`, transient only if every refusal is);
with it, the message goes to the others and `Accepted.rejected` lists the refused ones.

### 8.6 Extensions

`SIZE` (RFC 1870): the size is announced in MAIL, and a message larger than the server's limit is `TooLarge` before the
transaction starts. `8BITMIME` (RFC 6152): a message with 8-bit octets is sent with `BODY=8BITMIME`, and refused as
`Unsupported` where the server does not offer it (the writer writes 7-bit messages, so this concerns raw messages and
UTF-8 headers). `SMTPUTF8` (RFC 6531): an address beyond ASCII or a header with raw UTF-8 needs it; `send(mail)`
writes the message with `utf8Headers` only then, and only if the server offers it, otherwise `Unsupported`.
`ENHANCEDSTATUSCODES` (RFC 2034): the enhanced code of a reply is read into `SmtpReply.enhanced`.

### 8.7 The message on the wire

`send(envelope, bytes)` submits a message written elsewhere. Every line break is sent as CRLF: a lone CR or LF never
reaches the server, so no server can read `<LF>.<LF>` inside a message as its end (SMTP smuggling,
CVE-2023-51764/51765/51766). A line that starts with a dot is stuffed (RFC 5321 4.5.2); the end is `CRLF.CRLF`.

## 9. SASL (`com.anjunar.scalaee.mail.sasl`)

### 9.1 Credentials

`Credential.Password(user, password)` and `Credential.Token(user, token)` (an OAuth 2 access token). `toString` never
shows the secret.

### 9.2 Mechanisms

In the order of preference: `OAUTHBEARER` (RFC 7628), `XOAUTH2` (Google's and Microsoft's), `SCRAM-SHA-256` (RFC 5802,
RFC 7677, without channel binding), `PLAIN` (RFC 4616), `LOGIN`. SCRAM checks the server's signature: a server that
cannot prove that it knows the password ends the exchange, a `235` without that proof included. Its iteration count must
lie between 4096 (RFC 7677 4) and 1,000,000. A credential with NUL, `^A` or a line break is refused: it would make
another message than the one meant. SASLprep (RFC 4013) is not applied (Q-ML6).

### 9.3 Choosing, and the TLS rule

`Sasl.choose` takes the most preferred mechanism the server offers that accepts the credential over this connection.
PLAIN, LOGIN and the bearer mechanisms accept only an encrypted connection; SCRAM accepts any, since the password never
crosses it. A credential without a fitting mechanism is `AuthUnavailable(offered)`, before anything is sent: with
`StartTlsIfOffered` and a server without STARTTLS, a password goes nowhere (ADR-ML2, F-ML2).

### 9.4 Hashes and random numbers

SHA-256, HMAC-SHA-256 and PBKDF2 are built in (`sasl.Sha256`), the same on every platform; on the JVM the tests compare
them with the JDK's. SCRAM's client nonce needs a secure random source: `java.security.SecureRandom` on the JVM,
`crypto.getRandomValues` on Scala.js (browsers, Node.js 19 and later); Scala Native 0.5 has none, so there
`Sasl.mechanisms` leaves SCRAM out, and an application may build `ScramSha256(random)` with its own source.

## 10. The test kit (`com.anjunar.scalaee.mail.testkit`)

### 10.1 The server

`TestSmtpServer(ServerConfig(…))`: an SMTP server for tests with users and tokens in plain text, the extensions to offer
(STARTTLS, AUTH mechanisms before or after TLS, PIPELINING, 8BITMIME, SMTPUTF8, ENHANCEDSTATUSCODES, SIZE, EHLO at all),
`requireAuth`, SCRAM's salt, nonce and iteration count. `server.connector` gives connections in memory that run the
server's side in the caller's thread: a whole dialogue is deterministic on every platform.

### 10.2 Faults

`Fault.Reply(step, reply)` (a 4xx or 5xx instead of the normal reply), `Stall` (no reply), `Drop` (the connection
closes), `Deaf` (the command is handled, then nothing is read: writes block), `InjectAfterStartTls(bytes)`,
`TlsFails(untrusted)`, `Refuse`; each for a step (greeting, EHLO, STARTTLS, AUTH, MAIL, RCPT, DATA, end of data, RSET,
QUIT) and optionally only for commands whose argument contains a text.

### 10.3 What it received

`server.messages`: `Received(from, recipients, parameters, data, tls, user, bareLineEnds)` with the message without its
dot stuffing, and `message`, the message parsed (5); `server.transcripts`: every connection's dialogue (`C: …`, `S: …`),
credentials masked.

### 10.4 On a socket, with TLS (JVM)

`testkit.jvm.SmtpSocketServer(server, tls, implicitTls)` serves the same sessions on a loopback port, STARTTLS or
implicit TLS, one thread per connection. `TestTls` holds self-signed EC certificates for the test kit only
(`localhost`, `127.0.0.1`, `::1`; and `other.example` for the check of host names) and a client `SSLContext` that trusts
them. Their keys are public: they prove nothing outside a test.

## 11. Platforms

| | JVM | Scala.js | Scala Native |
|---|---|---|---|
| Reading and writing MIME | yes | yes | yes |
| SMTP client and SASL | yes | yes | yes, without SCRAM by default (9.4) |
| A connector | `JsseConnector` | the application's (Node.js `net`/`tls`), or the test kit's | the application's, or the test kit's |
| The test kit | in memory and on a socket with TLS | in memory | in memory |
| Unit tests | yes | Node.js | the conformance program only (12.2) |
| Published | yes | yes | no (Q-ML7, decided) |

## 12. Checks

`docs/m1/report.md` has the commands and the results of the last run.

### 12.1 Unit tests

`scalaEeMailTests/test` (JVM) and `scalaEeMailTestsJS/test` (Node.js): the reader (`MimeSpec`); the writer against the
reader with property checks over subjects, display names, texts, attachments, refusals, Bcc, `prepared`, Message-IDs
and line lengths (`WriterSpec`, `-Dmail.checks=n` sets the number of cases); the client against the test server
(`SmtpSpec`: dot stuffing, the client against the server for random messages, faults before and after the end of data,
reply parsing, redaction, session reuse, QUIT, SCRAM). JVM only: SHA-256, HMAC, PBKDF2 and base64 against the JDK's
(`JcaSpec`) and the JVM connector over sockets with TLS (`SocketSpec`: trust, host names, time-outs, DNS rebinding,
STARTTLS injection, sixteen clients at once).

### 12.2 Conformance

`conformanceCheck`: one program (`tests/src/main`, 47 scenarios of writing, reading, SASL and SMTP against the test
server in memory) run on the JVM, on Node.js (fastLinkJS and fullLinkJS) and as a native image; `nativeLinkCheck`: the
same program linked with Scala Native. Every log is compared with `tests/golden/` scenario by scenario. A scenario whose
log differs by platform on purpose has per-platform golden files (`<name>.<platform>.log`).
`SCALA_EE_UPDATE_GOLDEN=1` writes missing golden files (then reviewed by hand).

### 12.3 Reference: Angus Mail

`referenceCheck` (`reference/`, compared with `reference/golden/`): Angus Mail 2.0.5 reads six messages this library
writes (texts, alternatives, attachments with long and non-ASCII names, an embedded message, UTF-8 headers) and finds
the same subject, addresses, texts and attachment bytes; this library reads four messages Angus builds; 300 random
messages each way (with the stack's settings and with `mail.mime.allowutf8`); and Angus's client submits this library's
bytes to the test server unchanged, as this library's client does. Results in 13.

### 12.4 Pilot: the stack's transport

`pilotCheck` (`pilot/`, compared with `pilot/golden/`): the stack's transport as it is (`StackTransport.scala`, a copy
of `SmtpMailTransport`, its settings, its destination check and the worker's classification) and its port onto this
library (`ScalaEeTransport.scala`, the template for the move), each against the socket server with TLS in twelve
situations, with what the server saw, what arrived and the worker's outcome. The port's mapping: `Accepted` to `Sent`,
a transient `NotSent` to `RetryWait`, a permanent one to `Failed`, `Unknown` to `Unknown`. Results in 13.

### 12.5 Forbidden APIs

`forbiddenApiCheck`: the class files of the core, smtp and the testkit against 4.2 (with a self-test on a program that
must violate it), their sources against `jakarta.`, `javax.` (but `javax.net` and `javax.security.cert`),
`java.lang.reflect` and other members' packages, their resolved dependencies against 4.1.

### 12.6 API

`apiCheck`: MiMa and TASTy-MiMa as in the siblings, with a self-test on two fixture versions, each published module
against itself, and against the release `SCALA_EE_API_BASELINE` names (unset before 1.1). `api-check/exclusions.txt`
lists what is not API.

## 13. Findings

| Id | Finding | Where it goes |
|---|---|---|
| F-ML1 | **Stack: a refused password is retried.** Jakarta's `AuthenticationFailedException` comes from `connect()`, so the worker retries it five times (`RetryWait`); the port fails at once (`AuthFailed`, permanent) | The move (Q-ML3) |
| F-ML2 | **Stack: the password in plain text.** With `startTls` and not `startTlsRequired` (allowed in the operator's settings, not in a tenant's) and a server without STARTTLS, Jakarta sends `AUTH LOGIN` and the password without TLS; the port refuses (`AuthUnavailable`, 9.3) | Q-ML2 |
| F-ML3 | **Stack: certain outcomes become "unknown".** Every failure after `connect()` is `Unknown, never retried`: a 451 at MAIL, a 452 or 550 at RCPT, a dropped connection before DATA, a 554 at the end of data. The first three may be retried safely, the last two will never succeed; all wait for a person. The port tells them apart (8.5); only a missing reply after the end of data stays `Unknown` in both | The move (Q-ML3) |
| F-ML4 | **Stack: check, then connect.** `SmtpDestination.requirePublic` resolves the tenant's host, then Jakarta resolves it again to connect: a name can answer the check with a public address and the connection with a private one (DNS rebinding). Its refusal is `Unknown` too. The port resolves once and connects to the checked address (7.3); the refusal is `NotAllowed`, `Failed` | The move (Q-ML3) |
| F-ML5 | **Angus writes encoded-word look-alikes as they are.** A subject, display name or file name holding `=?utf-8?q?w?=` is written unchanged, so every reader decodes it, Angus's own included (54 of 59 such fields with the stack's settings, 84 of 86 with `allowutf8`). This library's writer encodes such text (6.3): 300 random messages read back by Angus without a difference | Nothing to do; the stack's texts do not hold `=?` |
| F-ML6 | **Reader: a space lost in a quoted name** (fixed here). A quoted display name lost its space before a period (`"x ."` read as `x.`): the obsolete phrase's rule (`John Q . Public`) was applied inside quotes too. JMail's `Addresses` has the same code | XR-ML1 |
| F-ML7 | **Reader: `writeBytes` does not link on Scala.js** (fixed here). `Parameters` used `ByteArrayOutputStream.writeBytes`, which Scala.js's java.io lacks; JMail's copy is JVM-only, so this matters to it only on Scala.js | XR-ML1 |
| F-ML8 | Angus and this library agree on everything else: Angus reads every message this library writes as written; this library reads Angus's four messages and 600 random ones (both Angus settings) without a difference; Angus's client sends this library's bytes unchanged | — |

## 14. Decisions and open questions

Decided here (clear design choices, the owner's rule of 2026-12-08):

| Id | Decision |
|---|---|
| ADR-ML1 | Three published modules (core, smtp, testkit), no dependency on another member, no Reflection, no CDI module (2, 4.1) |
| ADR-ML2 | Passwords and tokens only over TLS; SCRAM without (9.3). `plaintextPasswords` for tests only |
| ADR-ML3 | The connection is a seam (7.1); only the JVM has a connector in this member |
| ADR-ML4 | Outcomes as values, three of them, the line at the end of data (8.5); the client throws nothing |
| ADR-ML5 | Resolve once, check every address, connect to a checked one (7.3) |
| ADR-ML6 | No `java.time`, no regular expressions in shared code (4.4) |
| ADR-ML7 | Defaults as Jakarta Mail where it is safe: one refused recipient sends nothing (`sendPartial = false`), quoted-printable or base64 by Jakarta's rule (6.4); otherwise safer: the EHLO name is the local address literal, not a host name looked up |
| ADR-ML8 | `Message-ID` and `Date` generated where missing, `prepared()` to store them before the first attempt (6.6) |

The owner's questions. On 2026-12-08 (14:44 local, "Kläre so viel wie möglich selbst … nur wenn es wirklich harte
entscheidungen sind bitte fragen") the owner left them to this thread; the six below were decided as recommended in
`docs/m1/report.md`, two stay open:

| Id | Question | State |
|---|---|---|
| Q-ML1 | Publish `scala-ee-mail-testkit` with the core and smtp? | **Decided:** yes, JVM and Scala.js (`publishedProjects`) |
| Q-ML2 | Refuse passwords without TLS where Jakarta sends them (F-ML2)? | **Decided:** yes, as built (ADR-ML2) |
| Q-ML3 | The stack's move: the port of 12.4 with its mapping of outcomes and its address check (F-ML1, F-ML3, F-ML4)? | **Decided:** yes, in the plan's phase C (XR-ML2) |
| Q-ML4 | A submission over the owner's real provider before the release (no server here is independent of this code but Angus's client)? | Open: the owner's, with his own account, before the release (`docs/release.md` 3) |
| Q-ML5 | JMail on this core: its `mime` module replaced by `scala-ee-mail`, the two fixes of F-ML6 and F-ML7 (XR-ML1)? | Open: no JMail thread on 2026-12-08; raised with the owner when JMail is worked on next |
| Q-ML6 | SASLprep for SCRAM (only passwords beyond ASCII)? | **Decided:** not in 1.1 |
| Q-ML7 | The Scala Native rows: built and checked, not published, as in Scala EE Property? | **Decided:** yes |
| Q-ML8 | The repository on GitHub (`anjunar/scala-ee-mail`) and its first push? | **Decided:** at the family's 1.1 release, on the owner's word; local until then. **Changed 2026-12-09:** the owner had it created earlier, private for now; making it public is the owner's step before the release |

## 15. Phases

| Phase | Content | State |
|---|---|---|
| M1 | Plan item A-M1: the core from JMail's `mime` with a writer, SMTP submission with STARTTLS, AUTH and time-outs, SASL, the test kit, the checks of 12, the pilot of the stack's transport | done 2026-12-08 (`docs/m1/report.md`) |
| M2 | The stack's move (plan phase C): `ScalaEeTransport` of 12.4 into `features/mail`, the worker's mapping | decided (Q-ML3); with the stack's phase C |

## 16. Requests to others

| Id | To | Request |
|---|---|---|
| XR-ML1 | JMail | The fixes of F-ML6 (`Addresses.phrase`) and F-ML7 (`Parameters.writeBytes`) for its `mime` module, or the module replaced by this core (Q-ML5). Its F-AS13 (Reflection 1.0.0 pinned in `build.sbt` and `project/plugins.sbt`) and XR-M8 (the ORM's SQLite modules) are its own build's and stay with the JMail thread |
| XR-ML2 | The stack | The port of 12.4 at the move (Q-ML3) |
