package com.anjunar.scalaee.mail

import com.anjunar.scalaee.mail.mime.{MimeWriter, WriteOptions}

/** An instant as a mail's `Date` shows it: milliseconds since the epoch and the offset of the sender's zone in minutes
  * east of UTC (docs/ARCHITECTURE.md 6.6). The core has no `java.time` (4.4); an application converts at its edge:
  * `MailTime(instant.toEpochMilli, zone.getRules.getOffset(instant).getTotalSeconds / 60)`.
  */
final case class MailTime(epochMillis: Long, offsetMinutes: Int = 0)

object MailTime:
  /** Now, in UTC. */
  def now(): MailTime = MailTime(System.currentTimeMillis(), 0)

/** A message to write and send (docs/ARCHITECTURE.md 6.1): the fields of RFC 5322 3.6 a sender sets, and a [[Body]].
  * Immutable; `copy` makes variants. What is not set is generated when the message is written: `Date` from the clock,
  * `Message-ID` from the clock, a random number and the domain of `from` (6.6). `bcc` never appears in the written
  * message; it is part of the envelope only (RFC 5322 3.6.3, RFC 6409 8.1).
  *
  * {{{
  * val mail = Mail(
  *   from    = Mailbox("Anjunar", "noreply@example.org"),
  *   to      = Seq(Mailbox("ada@example.org")),
  *   subject = "Willkommen",
  *   body    = Body.alternative(Body.text("Hallo"), Body.html("<p>Hallo</p>")))
  * val bytes = mail.toBytes()
  * }}}
  */
final case class Mail(
    from: Mailbox,
    to: Seq[Mailbox] = Nil,
    cc: Seq[Mailbox] = Nil,
    bcc: Seq[Mailbox] = Nil,
    replyTo: Seq[Mailbox] = Nil,
    sender: Option[Mailbox] = None,
    subject: String = "",
    body: Body = Body.text(""),
    date: Option[MailTime] = None,
    messageId: Option[String] = None,
    inReplyTo: Seq[String] = Nil,
    references: Seq[String] = Nil,
    headers: Seq[(String, String)] = Nil
):
  /** Every recipient of the envelope: `to`, `cc` and `bcc`, each address once, in that order. */
  def recipients: Seq[Mailbox] =
    val seen = scala.collection.mutable.HashSet[String]()
    (to ++ cc ++ bcc).filter(m => seen.add(m.address))

  /** The message as bytes of RFC 5322 with MIME, lines ending in CRLF (6). */
  def toBytes(options: WriteOptions = WriteOptions()): Array[Byte] = MimeWriter.write(this, options)

  /** This mail with `date` and `messageId` set where they are missing (6.6): store it before the first attempt, and
    * every retry sends the same `Message-ID` (8.5).
    */
  def prepared(options: WriteOptions = WriteOptions()): Mail = MimeWriter.prepare(this, options)

/** The content of a message (docs/ARCHITECTURE.md 6.2): a text, bytes of a type, a multipart of other bodies, or an
  * embedded message. The helpers build the usual shapes; [[Body.of]] builds the whole tree a mail program builds from
  * a text, an HTML text, inline images and attachments.
  */
sealed trait Body

object Body:
  /** A text, written as UTF-8 with its line breaks as CRLF; `subtype` is `plain` or `html` (or any other `text/…`). */
  final case class Text(text: String, subtype: String = "plain") extends Body

  /** Bytes of a MIME type (`image/png`, `application/pdf`; parameters allowed), written in base64. `disposition` is
    * `attachment`, `inline` or none; `contentId` makes the part addressable as `cid:` from HTML (RFC 2392), with or
    * without its angle brackets. The array is not copied: do not change it after handing it over.
    */
  final case class Bytes(
      mimeType: String,
      data: Array[Byte],
      filename: Option[String] = None,
      disposition: Option[String] = None,
      contentId: Option[String] = None,
      description: Option[String] = None
  ) extends Body

  /** `multipart/<subtype>` of the parts, in their order (RFC 2046 5.1). For `related` the first part is the root. */
  final case class Multipart(subtype: String, parts: Seq[Body]) extends Body

  /** A whole message as a part (`message/rfc822`, RFC 2046 5.2.1), for a message forwarded as an attachment. */
  final case class Message(bytes: Array[Byte], filename: Option[String] = None) extends Body

  def text(text: String): Text = Text(text, "plain")
  def html(html: String): Text = Text(html, "html")

  /** A file for the reader to save. */
  def attachment(filename: String, mimeType: String, data: Array[Byte]): Bytes =
    Bytes(mimeType, data, Some(filename), Some("attachment"))

  /** A resource the HTML refers to as `cid:<contentId>`, an embedded image for instance. */
  def inline(contentId: String, mimeType: String, data: Array[Byte], filename: Option[String] = None): Bytes =
    Bytes(mimeType, data, filename, Some("inline"), Some(contentId))

  def alternative(parts: Body*): Multipart  = Multipart("alternative", parts)
  def mixed(parts: Body*): Multipart        = Multipart("mixed", parts)
  def related(root: Body, resources: Body*): Multipart = Multipart("related", root +: resources)

  /** The tree a mail program writes (6.2): `mixed` of the message's main part and its attachments; the main part
    * `related` of the text and its inline resources; the text `alternative` of the plain and the HTML text. Every
    * level that would hold a single part is left out, so `of(text = Some("Hallo"))` is just the text.
    */
  def of(text: Option[String] = None, html: Option[String] = None, inline: Seq[Bytes] = Nil, attachments: Seq[Body] = Nil): Body =
    val texts = text.map(Body.text).toSeq ++ html.map(Body.html).toSeq
    val main0: Body = texts match
      case Seq()  => Body.text("")
      case Seq(t) => t
      case ts     => Multipart("alternative", ts)
    val main = if inline.isEmpty then main0 else Multipart("related", main0 +: inline)
    if attachments.isEmpty then main else Multipart("mixed", main +: attachments)
