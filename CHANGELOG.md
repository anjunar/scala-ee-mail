# Changelog

## 2.0.0 (2026-12-28)

- Release the JVM and Scala.js mail libraries with the Scala EE 2.0 family.

## 1.1.0 (2026-12-13)

The first version, for the family's 1.1 (item A-M1 of the Anjunar stack plan).

* `scala-ee-mail`: `Mail`, `Body` (text, bytes, multipart, embedded message; `alternative`, `mixed`, `related`,
  attachments, inline resources) and `Mailbox`; the writer (header folding, RFC 2047 encoded words, RFC 2231
  parameters, 7bit, quoted-printable and base64, RFC 6532 UTF-8 headers, generated `Date`, `Message-ID` and boundaries,
  `prepared()` for retries); the reader from JMail's `mime` module (header fields, address lists, parameters, the part
  tree, texts and attachments, defects, limits).
* `scala-ee-mail-smtp`: SMTP submission (RFC 5321, RFC 6409) with implicit TLS and STARTTLS, AUTH with OAUTHBEARER,
  XOAUTH2, SCRAM-SHA-256, PLAIN and LOGIN (passwords only over TLS but for SCRAM), PIPELINING, SIZE, 8BITMIME,
  SMTPUTF8, time-outs for connecting, replies, writes and the end of data, outcomes `Accepted`, `NotSent` and `Unknown`
  with a failure that says whether a retry may succeed, defences against SMTP smuggling and STARTTLS injection; on the
  JVM `JsseConnector` (TLS 1.3 and 1.2, host name check, one resolution checked against `allowAddress`).
* `scala-ee-mail-testkit`: an SMTP server for tests, in memory on every platform and on a loopback socket with TLS on
  the JVM, with faults (replies, stalls, drops, deaf servers, STARTTLS injection, TLS failures).
