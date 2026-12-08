package com.anjunar.scalaee.mail.pilot

import jakarta.mail.{Authenticator, Message, PasswordAuthentication, Session}
import jakarta.mail.internet.{InternetAddress, MimeBodyPart, MimeMessage, MimeMultipart}

import java.net.InetAddress
import java.util

// The stack's mail transport as it is on 2026-12-08 (anjunar-stack, features/mail/domain: SmtpMailTransport,
// MailTransportSettings, SmtpDestination, MailContent and the classification of MailWorker), copied for the pilot
// (docs/ARCHITECTURE.md 12.4) without its CDI annotation. `extra` holds only what the pilot needs to reach the test
// server: the test kit's trust store and a fixed EHLO name.

/** MailTransportSettings of the stack. */
final case class MailTransportSettings(
    enabled: Boolean,
    host: Option[String],
    port: Int,
    username: Option[String],
    password: Option[String],
    smtpAuth: Boolean,
    startTls: Boolean,
    startTlsRequired: Boolean,
    timeoutMillis: Int,
    tenantConfigured: Boolean
):
  def problem: Option[String] =
    if !enabled then Some("Mail delivery is disabled")
    else if host.isEmpty then Some("Mail delivery is enabled but no SMTP host is set")
    else if username.isEmpty then Some("Mail delivery is enabled but no SMTP user (sender address) is set")
    else if smtpAuth && password.isEmpty then Some("Mail delivery needs an SMTP password")
    else None

/** MailContent of the stack. */
final case class MailContent(to: String, subject: String, text: String, html: String)

/** SmtpDestination of the stack: tenant-controlled destinations must stay on public networks. */
object SmtpDestination:
  def validName(host: String): Boolean =
    host != null && host.length <= 255 && host.contains(".") && !host.contains("..") &&
      host.matches("[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?") && !host.toLowerCase.endsWith(".local") &&
      !host.toLowerCase.endsWith(".localhost")

  def requirePublic(host: String): Unit =
    if !validName(host) then throw IllegalArgumentException("The SMTP host must be a public DNS name")
    val addresses = InetAddress.getAllByName(host)
    if addresses.isEmpty || addresses.exists(address => !publicAddress(address)) then
      throw IllegalArgumentException("The SMTP host must resolve only to public addresses")

  def publicAddress(address: InetAddress): Boolean =
    val bytes = address.getAddress
    if address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress ||
      address.isMulticastAddress
    then false
    else if bytes.length == 4 then
      val first  = bytes(0) & 0xff
      val second = bytes(1) & 0xff
      first != 0 && first < 224 && !(first == 100 && second >= 64 && second <= 127) && !(first == 192 && second == 0 && bytes(2) == 0) &&
      !(first == 198 && (second == 18 || second == 19))
    else
      val first = bytes(0) & 0xff
      first != 0xfc && first != 0xfd

final case class SmtpConnectionFailure(cause: Exception) extends RuntimeException(cause)

/** SmtpMailTransport of the stack. */
final class StackTransport(extra: util.Properties):
  def send(settings: MailTransportSettings, content: MailContent, messageId: String): Unit =
    settings.problem.foreach(problem => throw IllegalStateException(problem))
    if settings.tenantConfigured then SmtpDestination.requirePublic(settings.host.get)
    val message   = newMessage(settings, content, messageId)
    val transport = message.getSession.getTransport("smtp")
    try
      try transport.connect()
      catch case error: Exception => throw SmtpConnectionFailure(error)
      transport.sendMessage(message, message.getAllRecipients)
    finally transport.close()

  def newMessage(settings: MailTransportSettings, content: MailContent, messageId: String): MimeMessage =
    val message = new MimeMessage(session(settings)):
      override protected def updateMessageID(): Unit = setHeader("Message-ID", messageId)
    val from = InternetAddress(settings.username.get, true)
    from.validate()
    val to = InternetAddress(content.to, true)
    to.validate()
    message.setFrom(from)
    message.setRecipient(Message.RecipientType.TO, to)
    message.setSubject(content.subject, "UTF-8")
    val plain = MimeBodyPart()
    plain.setText(content.text, "UTF-8")
    val html = MimeBodyPart()
    html.setContent(content.html, "text/html; charset=UTF-8")
    val alternatives = MimeMultipart("alternative")
    alternatives.addBodyPart(plain)
    alternatives.addBodyPart(html)
    message.setContent(alternatives)
    message.saveChanges()
    message

  private def session(settings: MailTransportSettings): Session =
    val properties = util.Properties()
    properties.put("mail.smtp.host", settings.host.getOrElse(""))
    properties.put("mail.smtp.port", settings.port.toString)
    properties.put("mail.smtp.auth", settings.smtpAuth.toString)
    properties.put("mail.smtp.starttls.enable", settings.startTls.toString)
    properties.put("mail.smtp.starttls.required", settings.startTlsRequired.toString)
    properties.put("mail.smtp.ssl.checkserveridentity", "true")
    properties.put("mail.smtp.connectiontimeout", settings.timeoutMillis.toString)
    properties.put("mail.smtp.timeout", settings.timeoutMillis.toString)
    properties.put("mail.smtp.writetimeout", settings.timeoutMillis.toString)
    properties.putAll(extra)
    Session.getInstance(
      properties,
      new Authenticator:
        override protected def getPasswordAuthentication: PasswordAuthentication =
          PasswordAuthentication(settings.username.getOrElse(""), settings.password.getOrElse(""))
    )

/** MailWorker's classification of what `send` did (the stack's MailWorker, 2026-12-08). */
object StackOutcome:
  def of(body: => Unit): String =
    try
      body
      "Sent"
    catch
      case e: SmtpConnectionFailure => s"RetryWait, Failed after the 5th attempt (${e.cause.getClass.getSimpleName}: ${Show.short(e.cause.getMessage)})"
      case scala.util.control.NonFatal(e) => s"Unknown, never retried (${e.getClass.getSimpleName}: ${Show.short(e.getMessage)})"
