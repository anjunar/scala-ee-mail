package com.anjunar.scalaee.mail.mime

import com.anjunar.scalaee.mail.Mailbox
import com.anjunar.scalaee.mail.charset.MimeCharsets

/** Address lists (RFC 5322 3.4 with the obsolete syntax of 4.4): mailboxes with and without display names, groups
  * (flattened to their members), routes in angle brackets (dropped), comments (a comment after a bare address is its
  * name, the old form), quoted local parts. Display names may hold encoded words, also inside quotes. Lenient: an
  * address without `@` keeps its text as the local part with an empty domain; a stray character is skipped.
  */
object Addresses:
  private enum Tok:
    case Atom(text: String)
    case Quoted(text: String)
    case Comment(text: String)
    case Special(c: Char)
    case Literal(text: String) // [domain literal]

  import Tok.*

  private val specials = "<>@,;:."

  private def tokens(s: String): Vector[Tok] =
    val out = Vector.newBuilder[Tok]
    var i   = 0
    while i < s.length do
      val c = s.charAt(i)
      if c == ' ' || c == '\t' || c == '\r' || c == '\n' then i += 1
      else if c == '"' then
        val b = new StringBuilder; i += 1
        while i < s.length && s.charAt(i) != '"' do
          if s.charAt(i) == '\\' && i + 1 < s.length then i += 1
          if s.charAt(i) != '\r' && s.charAt(i) != '\n' then b.append(s.charAt(i))
          i += 1
        i += 1
        out += Quoted(b.toString)
      else if c == '(' then
        val b = new StringBuilder; var depth = 1; i += 1
        while i < s.length && depth > 0 do
          val d = s.charAt(i)
          if d == '\\' && i + 1 < s.length then { i += 1; b.append(s.charAt(i)) }
          else if d == '(' then { depth += 1; b.append(d) }
          else if d == ')' then { depth -= 1; if depth > 0 then b.append(d) }
          else b.append(d)
          i += 1
        out += Comment(b.toString)
      else if c == '[' then
        val end = s.indexOf(']', i)
        val e   = if end < 0 then s.length else end + 1
        out += Literal(s.substring(i, e)); i = e
      else if specials.indexOf(c) >= 0 then { out += Special(c); i += 1 }
      else
        val start = i
        while i < s.length && " \t\r\n\"()<>@,;:[".indexOf(s.charAt(i)) < 0 do i += 1
        out += Atom(s.substring(start, i))
    out.result()

  /** Parses a field value (already as characters, encoded words not yet decoded). */
  def parse(value: String, cs: MimeCharsets): Vector[Mailbox] =
    val ts  = tokens(value)
    val out = Vector.newBuilder[Mailbox]
    var i   = 0
    val mailbox = scala.collection.mutable.ArrayBuffer[Tok]()
    var depth   = 0 // inside < >
    var inGroup = false
    def emit(): Unit =
      val m = mailbox.toVector
      mailbox.clear()
      one(m, cs).foreach(out += _)
    while i < ts.length do
      ts(i) match
        case Special('<') => depth += 1; mailbox += ts(i)
        case Special('>') => depth = math.max(0, depth - 1); mailbox += ts(i)
        case Special(',') if depth == 0 => emit()
        case Special(':') if depth == 0 && !inGroup && !hasAt(mailbox) =>
          mailbox.clear(); inGroup = true // the group's name
        case Special(';') if depth == 0 && inGroup => emit(); inGroup = false
        case t => mailbox += t
      i += 1
    emit()
    out.result()

  private def hasAt(b: scala.collection.mutable.ArrayBuffer[Tok]): Boolean =
    b.exists { case Special('@') | Special('<') => true; case _ => false }

  // Words joined by one space; a period of the obsolete phrase (`John Q . Public`, RFC 5322 4.1) joins the word before
  // it. The text of a quoted string stays as it is, its spaces included.
  private def phrase(ts: Seq[Tok], cs: MimeCharsets): Option[String] =
    val b = new StringBuilder
    ts.foreach {
      case Atom(t)                 => if b.nonEmpty then b.append(' '); b.append(t)
      case Quoted(t) if t.nonEmpty => if b.nonEmpty then b.append(' '); b.append(t)
      case Special('.')            => b.append('.')
      case _                       => ()
    }
    val text = HeaderText.decode(b.toString, cs).trim
    if text.isEmpty then None else Some(text)

  private def spec(ts: Seq[Tok]): Option[(String, String)] =
    // drop an obsolete route "@a,@b:" at the start
    val body = ts.lastIndexWhere { case Special(':') => true; case _ => false } match
      case -1 => ts
      case k  => ts.drop(k + 1)
    val parts = body.filter { case Comment(_) => false; case Special(',') => false; case _ => true }
    if parts.isEmpty then None
    else
      val at = parts.lastIndexWhere { case Special('@') => true; case _ => false }
      def text(xs: Seq[Tok]) = xs.map {
        case Atom(t)    => t
        case Quoted(t)  => if t.exists(c => c <= ' ' || "()<>@,;:\\\".[]".indexOf(c) >= 0) then "\"" + t + "\"" else t
        case Literal(t) => t
        case Special(c) => c.toString
        case Comment(_) => ""
      }.mkString
      if at < 0 then Some((text(parts), ""))
      else Some((text(parts.take(at)), text(parts.drop(at + 1))))

  private def one(ts: Vector[Tok], cs: MimeCharsets): Option[Mailbox] =
    if ts.forall { case Comment(_) => true; case _ => false } then None
    else
      val open = ts.indexWhere { case Special('<') => true; case _ => false }
      if open >= 0 then
        val close = ts.indexWhere({ case Special('>') => true; case _ => false }, open)
        val inner = if close < 0 then ts.drop(open + 1) else ts.slice(open + 1, close)
        spec(inner).filter(_._1.nonEmpty).map((l, d) => Mailbox(phrase(ts.take(open), cs), l, d))
      else
        val name = ts.collectFirst { case Comment(c) if c.trim.nonEmpty => HeaderText.decode(c.trim, cs) }
        spec(ts).filter(_._1.nonEmpty).map((l, d) => Mailbox(name, l, d))
