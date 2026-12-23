# Scala EE Mail

MIME messages and SMTP submission for Scala 3, in pure Scala on the JVM, Scala.js and Scala Native: a message with a
text and an HTML version, attachments and inline images and its own `Message-ID`, submitted to a relay over STARTTLS
or implicit TLS with AUTH and time-outs, and an outcome a retrying worker can act on without guessing.

Mail is a member of the [Scala EE family](https://docs.anjunar.com/en/start/family), Jakarta EE's concepts in Scala 3,
where it stands in for Jakarta Mail. The API is Scala's own: `Mail`, `Body` and `Mailbox` in place of `MimeMessage`
and `InternetAddress`, `SmtpClient` in place of `Session` and `Transport`, an outcome value in place of exceptions.

**Documentation: [docs.anjunar.com/en/guides/mail](https://docs.anjunar.com/en/guides/mail)**

The family's entry on GitHub, with a link to every library: [anjunar/scala-ee](https://github.com/anjunar/scala-ee)

## Adding it to a build

```scala
// build.sbt
libraryDependencies += "com.anjunar" %% "scala-ee-mail-smtp"    % "1.1.0"
libraryDependencies += "com.anjunar" %% "scala-ee-mail-testkit" % "1.1.0" % Test
```

`scala-ee-mail-smtp` brings `scala-ee-mail`, the messages. Mail needs no plug-in and none of the family's other
members. It needs Scala 3.9.0 or later; the family is built and checked with sbt 2.1.2 on JDK 25.

1.1.0 is the current release, on Maven Central under `com.anjunar`. The branch `master` builds the next version's
snapshot, which is not published: `sbt publishAllLocal` puts it into the local Ivy repository.

## A first example

```scala
import com.anjunar.scalaee.mail.{Body, Mail, Mailbox}
import com.anjunar.scalaee.mail.sasl.Credential
import com.anjunar.scalaee.mail.smtp.{Security, SmtpClient, SmtpSettings, Submission, Timeouts}
import com.anjunar.scalaee.mail.smtp.jvm.JsseConnector

val mail = Mail(
  from    = Mailbox("Notes", "noreply@example.org"),
  to      = Seq(Mailbox("ada@example.org")),
  subject = "Confirm your address",
  body    = Body.alternative(Body.text("Open https://example.org/confirm/42"), Body.html("""<p><a href="https://example.org/confirm/42">Confirm</a></p>"""))
).prepared() // Date and Message-ID fixed: store the mail, and every retry sends the same Message-ID

val client = SmtpClient(
  SmtpSettings("smtp.example.org", 587, Security.StartTls, Some(Credential.Password("noreply@example.org", secret)), Timeouts.all(10_000)),
  JsseConnector() // sockets and TLS from the JDK; the server's certificate and host name are checked
)

client.send(mail) match
  case Submission.Accepted(id, _, _)        => // the relay has it
  case Submission.NotSent(f) if f.transient => // nothing was delivered; try again later
  case Submission.NotSent(f)                => // nothing was delivered; it will not work as it is
  case Submission.Unknown(f)                => // the end of the message went out and no reply came: do not retry blindly
```

A password goes only over TLS (SCRAM-SHA-256 excepted, which never sends one). In a test the connector is the test
kit's, `TestSmtpServer(ServerConfig(...)).connector`: an SMTP server in memory that records what it received and goes
wrong on purpose where a test asks for it.

A mail that must go out if, and only if, a database's transaction commits is the work of
[Scala EE Transaction](https://github.com/anjunar/scala-ee-transaction): its `TransactionalMailer` keeps the mail in the
database until the relay has it, and tries again when the relay was away, also after a restart.

## Modules

| Artifact | Contents |
|---|---|
| `scala-ee-mail` | `Mail`, `Body`, `Mailbox`; writing and reading MIME (RFC 5322, 2045 to 2047, 2183, 2231, 6532) |
| `scala-ee-mail-smtp` | `SmtpClient`: STARTTLS, implicit TLS, AUTH (OAUTHBEARER, XOAUTH2, SCRAM-SHA-256, PLAIN, LOGIN), PIPELINING, SIZE, 8BITMIME, SMTPUTF8; `JsseConnector` on the JVM |
| `scala-ee-mail-testkit` | an SMTP server for tests: in memory on every platform, on a socket with TLS on the JVM, with injectable faults |

The published rows are the JVM's and Scala.js's; the Scala Native rows are built and checked
(architecture, section 11).

## Documentation

The family's documentation is one site, [docs.anjunar.com](https://docs.anjunar.com/en). It describes the 1.1 line.

* [Mail guide](https://docs.anjunar.com/en/guides/mail): a message, sending, outcomes, testing, reading a message, a
  queue that retries.
* [Transaction guide](https://github.com/anjunar/scala-ee-docs/blob/master/content/en/guides/transaction/index.md):
  a mail and the change it reports, together or not at all.
* [Tutorial, chapter 5](https://docs.anjunar.com/en/tutorial/accounts): registration and a new password by mail in a
  complete application.
* Reference: [modules](https://docs.anjunar.com/en/reference/modules).

In this repository:

| Document | For |
|---|---|
| [Architecture](docs/ARCHITECTURE.md) | the design, its decisions and the platforms |
| [Report](docs/m1/report.md) | the checks and their results |
| [Changelog](CHANGELOG.md), [release](docs/release.md) | what each release brings; the owner's steps to publish |

## Building from source

sbt 2.1.2, Scala 3.9.0, JDK 25, Node.js for Scala.js, clang for Scala Native. From PowerShell:

```powershell
sbt --server -batch "scalaEeMailTests/test; scalaEeMailTestsJS/test"
```

```powershell
sbt --server -batch "conformanceCheck; nativeLinkCheck; referenceCheck; pilotCheck; forbiddenApiCheck; apiCheck"
```

## Licence

MIT ([LICENSE](LICENSE)).
