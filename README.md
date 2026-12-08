# Scala EE Mail

MIME messages and SMTP submission for Scala 3, without Jakarta Mail, on the JVM, Scala.js and Scala Native. The member
of the Scala EE family that takes Jakarta Mail's place in the Anjunar stack: a message with a text and an HTML version,
attachments and inline images, its own `Message-ID`, submitted over STARTTLS or implicit TLS with AUTH and time-outs,
and an outcome a retrying worker can act on without guessing.

```scala
import com.anjunar.scalaee.mail.{Body, Mail, Mailbox}
import com.anjunar.scalaee.mail.sasl.Credential
import com.anjunar.scalaee.mail.smtp.{Security, SmtpClient, SmtpSettings, Submission, Timeouts}
import com.anjunar.scalaee.mail.smtp.jvm.JsseConnector

val mail = Mail(
  from    = Mailbox("Anjunar", "noreply@example.org"),
  to      = Seq(Mailbox("ada@example.org")),
  subject = "Bestätigen Sie Ihre E-Mail-Adresse",
  body    = Body.alternative(Body.text("Grüße aus Köln!"), Body.html("<p>Grüße aus <b>Köln</b>!</p>"))
).prepared() // Date and Message-ID fixed: store the mail, and every retry sends the same Message-ID

val client = SmtpClient(
  SmtpSettings("smtp.example.org", 587, Security.StartTls,
    Some(Credential.Password("noreply@example.org", secret)), Timeouts.all(10_000)),
  JsseConnector())

client.send(mail) match
  case Submission.Accepted(id, _, _)        => // the relay has it
  case Submission.NotSent(f) if f.transient => // nothing was delivered; try again later
  case Submission.NotSent(f)                => // nothing was delivered; it will not work as it is
  case Submission.Unknown(f)                => // the end of the message went out and no reply came: do not retry blindly
```

Passwords go only over TLS (SCRAM-SHA-256 excepted, which never sends one); the server's certificate and host name are
checked; `JsseConnector(allowAddress = …)` resolves a host once and connects only to an address it checked.

## Modules

| Artifact | What | Platforms |
|---|---|---|
| `scala-ee-mail` | `Mail`, `Body`, `Mailbox`; writing and reading MIME (RFC 5322, 2045 to 2047, 2183, 2231, 6532) | JVM, Scala.js, Scala Native |
| `scala-ee-mail-smtp` | `SmtpClient`: STARTTLS, implicit TLS, AUTH (OAUTHBEARER, XOAUTH2, SCRAM-SHA-256, PLAIN, LOGIN), PIPELINING, SIZE, 8BITMIME, SMTPUTF8; `JsseConnector` on the JVM | JVM, Scala.js, Scala Native |
| `scala-ee-mail-testkit` | An SMTP server for tests: in memory on every platform, on a socket with TLS on the JVM, with injectable faults | JVM, Scala.js, Scala Native |

The published rows are the JVM's and Scala.js's; the Scala Native rows are built and checked
(`docs/ARCHITECTURE.md` 11).

```scala
libraryDependencies += "com.anjunar" %% "scala-ee-mail-smtp" % "1.1.0-SNAPSHOT"
libraryDependencies += "com.anjunar" %% "scala-ee-mail-testkit" % "1.1.0-SNAPSHOT" % Test
```

## Building

sbt 2.1.2, Scala 3.9.0. From PowerShell:

```powershell
sbt --server -batch "scalaEeMailTests/test; scalaEeMailTestsJS/test"
```

```powershell
sbt --server -batch "conformanceCheck; nativeLinkCheck; referenceCheck; pilotCheck; forbiddenApiCheck; apiCheck"
```

`publishAllLocal` puts the published modules into the local Ivy repository. `docs/ARCHITECTURE.md` describes the
design, `docs/m1/report.md` the checks and their results, `docs/release.md` the release.

## Status

`1.1.0-SNAPSHOT`, not released: the first release is the family's 1.1. MIT licence.
