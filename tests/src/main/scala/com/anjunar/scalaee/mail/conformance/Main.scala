package com.anjunar.scalaee.mail.conformance

import com.anjunar.scalaee.mail.{MailTime, Mailbox}
import com.anjunar.scalaee.mail.mime.WriteOptions

import java.nio.charset.StandardCharsets.UTF_8

/** The conformance program (docs/ARCHITECTURE.md 12.2): one section per scenario, `=== <name>` and its log, compared
  * with tests/golden/ on the JVM, on Node.js (fastLinkJS, fullLinkJS), as a native image and linked with Scala Native.
  * Everything runs in memory with a fixed clock and fixed random numbers, so that every platform prints the same; a
  * scenario whose result depends on the platform says so in its first line (`[per-platform]`). A line with `FAIL`
  * marks an expectation that was not met. Text is printed as ASCII: everything else escaped (`\u{e4}`), so that the
  * console's encoding cannot change a log.
  */
object Main:
  def main(args: Array[String]): Unit =
    val all = WriterScenarios.all ++ ReaderScenarios.all ++ SaslScenarios.all ++ SmtpScenarios.all
    val only = args.toSet
    all.filter((name, _) => only.isEmpty || only.contains(name)).foreach { (name, body) =>
      println(s"=== $name")
      try body()
      catch case e: Throwable => println(s"FAIL exception ${e.getClass.getName}: ${Show.text(String.valueOf(e.getMessage))}")
    }

/** Printing in ASCII. */
object Show:
  def text(s: String): String =
    val b = new StringBuilder
    var i = 0
    while i < s.length do
      val cp = s.codePointAt(i)
      if cp == '\r' then b.append("\\r")
      else if cp == '\n' then b.append("\\n")
      else if cp == '\t' then b.append("\\t")
      else if cp == '\\' then b.append("\\\\")
      else if cp >= 0x20 && cp < 0x7f then b.append(cp.toChar)
      else b.append("\\u{").append(Integer.toHexString(cp)).append('}')
      i += Character.charCount(cp)
    b.toString

  /** Bytes as lines (split at CRLF), each line shown; a line break that is not CRLF shows as `\n` or `\r`. */
  def lines(bytes: Array[Byte]): Vector[String] =
    val s   = String(bytes, UTF_8)
    val out = Vector.newBuilder[String]
    var from = 0
    var at   = s.indexOf("\r\n")
    while at >= 0 do
      out += text(s.substring(from, at))
      from = at + 2
      at = s.indexOf("\r\n", from)
    if from < s.length then out += text(s.substring(from)) + " (no CRLF at the end)"
    out.result()

  def print(prefix: String, bytes: Array[Byte]): Unit = lines(bytes).foreach(l => println(prefix + l))

  def check(what: String, ok: Boolean, detail: => String = ""): Unit =
    println(if ok then s"ok $what" else s"FAIL $what${if detail.isEmpty then "" else ": " + text(detail)}")

object Fixed:
  /** 2026-12-08 09:00:00 UTC, shown in +01:00. */
  val time: MailTime = MailTime(1796720400000L, 60)

  /** A clock that never moves and random numbers that repeat, as `java.util.Random` (the same algorithm everywhere)
    * gives them for seed 42.
    */
  def options(utf8Headers: Boolean = false): WriteOptions =
    WriteOptions(utf8Headers = utf8Headers, clock = () => time, random = scala.util.Random(42))

  val ada: Mailbox      = Mailbox("Ada Lovelace", "ada@example.org")
  val grace: Mailbox    = Mailbox("grace@example.org")
  val noreply: Mailbox  = Mailbox("Anjunar", "noreply@anjunar.example")
