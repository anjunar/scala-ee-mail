# M1 report: scala-ee-mail from JMail's mime and SMTP submission

2026-12-08. Plan item A-M1 (`ANJUNAR-STACK-PLAN.md`, Q-AS3 decided by the owner at 14:20). `docs/ARCHITECTURE.md`
draft 0.1 describes the design; this report gives what was built, how it was checked, what was found, and what the
owner decides. The repository is local (`master`), nothing is pushed; the published modules are in the local Ivy
repository as `1.1.0-SNAPSHOT`.

## 1. What was built

| Part | Content |
|---|---|
| `scala-ee-mail` (core) | `Mail`, `Body`, `Mailbox`, `MailTime`; the writer (6); JMail's reader (5), ported from JMail `6fad691` with two fixes (F-ML6, F-ML7) |
| `scala-ee-mail-smtp` | `SmtpClient` and `SmtpSession` (8), SASL with OAUTHBEARER, XOAUTH2, SCRAM-SHA-256, PLAIN, LOGIN (9), the connection seam (7.2) and `JsseConnector` on the JVM (7.3) |
| `scala-ee-mail-testkit` | `TestSmtpServer` in memory with faults (10), `SmtpSocketServer` and `TestTls` on the JVM |
| `tests/` | 56 unit tests and properties on the JVM, 36 on Node.js; the conformance program, 47 scenarios, golden logs |
| `reference/` | Angus Mail 2.0.5 as the reference (12.3) |
| `pilot/` | The stack's transport and its port, side by side (12.4) |

## 2. Checks and results

All runs on Windows 11 with the build wrapper (`IdeaProjects\LOADRUN.lock` respected), JDK 25.0.4.1 (Oracle GraalVM),
Node.js v26.4.0. The summaries of the last run are in `docs/evidence/m1/`.

| Check | Command | Result |
|---|---|---|
| Unit tests, JVM | `scalaEeMailTests/testFull` | 6 suites, 56 tests, all passed |
| Unit tests, Node.js | `scalaEeMailTestsJS/testFull` | 4 suites, 36 tests, all passed |
| Properties with 5000 cases (JVM) | `JDK_JAVA_OPTIONS=-Dmail.checks=5000`, `testOnly …WriterSpec …SmtpSpec` | passed |
| Conformance | `conformanceCheck` | 47 scenarios, 1812 lines, identical on the JVM, fastLinkJS, fullLinkJS and the native image |
| Scala Native | `nativeLinkCheck` | identical to the golden files |
| Reference (Angus Mail) | `referenceCheck` | identical to `reference/golden/`; no `FAIL` (13: F-ML5, F-ML8) |
| Pilot | `pilotCheck` | identical to `pilot/golden/` (3) |
| Forbidden APIs | `forbiddenApiCheck` | core, smtp, testkit: 0 violations; self-test 6 violations as required; sources and dependencies clean |
| API | `apiCheck` | self-test 3 + 3 problems as required; each module against itself 0 |

Commands, from PowerShell in the repository (the wrapper adds the lock check):

```powershell
sbt --server -batch "scalaEeMailTests/testFull; scalaEeMailTestsJS/testFull"
```

```powershell
sbt --server -batch "conformanceCheck; nativeLinkCheck; referenceCheck; pilotCheck; forbiddenApiCheck; apiCheck"
```

## 3. The pilot: the stack's transport against its port

Both against the test kit's socket server with TLS; the stack's worker outcome for each (`MailWorker`: a failure of
`connect()` is `RetryWait`, `Failed` after the fifth attempt; any other failure `Unknown`, never retried).

| Situation | Stack (Jakarta Mail) | Port (scala-ee-mail) |
|---|---|---|
| Submission with STARTTLS and AUTH | Sent | Sent (821 octets, same structure, same Message-ID) |
| Wrong password (535) | RetryWait ×5 | Failed (`AuthFailed`) |
| STARTTLS required, not offered | RetryWait ×5 | Failed (`TlsUnavailable`) |
| STARTTLS wanted, not required, not offered (operator settings only) | Sent, **the password in plain text** | Failed (`AuthUnavailable`) |
| 421 at the greeting | RetryWait | RetryWait |
| 451 at MAIL | Unknown | RetryWait |
| 550 at RCPT | Unknown | Failed (`RecipientsRejected`) |
| 452 at RCPT | Unknown | RetryWait |
| Connection dropped at RCPT | Unknown | RetryWait |
| 554 at the end of data | Unknown | Failed |
| No reply after the end of data | Unknown | Unknown |
| Tenant host on the loopback | Unknown | Failed (`NotAllowed`, the address checked is the one connected to) |

Findings F-ML1 to F-ML4 of `docs/ARCHITECTURE.md` 13 come from this table. The port (`pilot/…/ScalaEeTransport.scala`)
is the template for the move: about 40 lines, the stack's settings and content unchanged.

## 4. Found and fixed on the way

- The writer ended a message with an extra empty line when its text ended with a line break (the message's last CRLF is
  now the text's own, 6.4).
- A quoted parameter value holding `=?` was read back as an encoded word: such values are written in RFC 2231's form.
- A quoted display name lost its space before a period (F-ML6, JMail's code), found by the random round trips with
  Angus.
- `ByteArrayOutputStream.writeBytes` does not link on Scala.js (F-ML7, JMail's code).
- The client closed without `QUIT` after a failure in the dialogue; now it says goodbye while the dialogue is in step.
- The write watchdog closed the TLS socket, which can block on its own lock; it closes the TCP socket under it.
- A host resolving to a disallowed address was `Unreachable` (transient); it is `NotAllowed` (permanent).

## 5. Decisions for the owner

Each with a recommendation. The owner left them to this thread on 2026-12-08 (14:44 local, "Kläre so viel wie möglich
selbst … nur wenn es wirklich harte entscheidungen sind bitte fragen"): Q-ML1 to Q-ML3 and Q-ML6 to Q-ML8 are decided
as recommended (`docs/ARCHITECTURE.md` 14, draft 0.2). Open: Q-ML4, the owner's own submission before the release, and
Q-ML5, which waits until JMail is worked on again.

| Id | Question | Recommendation |
|---|---|---|
| Q-ML1 | Publish `scala-ee-mail-testkit` (JVM, Scala.js) with the core and smtp? | Yes: the stack's tests and any application's need a server with faults; the siblings publish their test kits |
| Q-ML2 | Refuse passwords without TLS where Jakarta sends them (F-ML2)? | Yes, as built: `StartTlsIfOffered` without STARTTLS fails with `AuthUnavailable` rather than sending the password; `plaintextPasswords` stays for tests |
| Q-ML3 | The stack's move with the port of 12.4: its mapping of outcomes and the address check (F-ML1, F-ML3, F-ML4)? | Yes, in the plan's phase C: a wrong password and a refused recipient fail at once, 4xx is retried, only a missing reply after the end of data stays `Unknown`; one resolution for tenant hosts |
| Q-ML4 | A submission over a real provider before the release? | Yes, by the owner with his own account (one `sbt console` call, or the stack's confirmation mail after the move); no download of another test server |
| Q-ML5 | JMail on this core: its `mime` replaced by `scala-ee-mail`, or at least the fixes F-ML6 and F-ML7? | Ask the JMail thread (through the coordinator); this thread does not touch JMail. Its F-AS13 and XR-M8 stay there |
| Q-ML6 | SASLprep for SCRAM? | Not in 1.1: it matters only for passwords beyond ASCII that a server normalizes differently; PLAIN and LOGIN are the usual mechanisms anyway |
| Q-ML7 | Scala Native rows: built and checked, not published? | Yes, as in Scala EE Property (its Q-P14): no consumer, no MUnit, no SCRAM there |
| Q-ML8 | Create `anjunar/scala-ee-mail` on GitHub and push? | When the family's 1.1 is released; until then local only |

## 6. Not done here

- No server independent of this code but Angus's client and the stack's own Jakarta transport has seen this library's
  client (Q-ML4).
- No change to JMail, the stack or another member: the requests are XR-ML1 and XR-ML2.
