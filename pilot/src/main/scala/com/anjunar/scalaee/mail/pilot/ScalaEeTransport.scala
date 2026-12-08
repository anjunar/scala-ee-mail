package com.anjunar.scalaee.mail.pilot

import com.anjunar.scalaee.mail.{Body, Mail, MailException, Mailbox}
import com.anjunar.scalaee.mail.mime.WriteOptions
import com.anjunar.scalaee.mail.sasl.Credential
import com.anjunar.scalaee.mail.smtp.*
import com.anjunar.scalaee.mail.smtp.jvm.JsseConnector

import java.net.InetAddress
import javax.net.ssl.SSLContext

/** The stack's transport on scala-ee-mail, as the move would write it (docs/ARCHITECTURE.md 12.4): the same settings
  * and content, the same message (multipart/alternative of the text and the HTML, the stack's Message-ID), and an
  * outcome the worker can act on without guessing:
  *
  *   - `Sent` for [[Submission.Accepted]];
  *   - `RetryWait` for a transient [[Submission.NotSent]] (the relay has nothing; trying again may work);
  *   - `Failed` for a permanent one (a wrong password, a refused recipient, no STARTTLS where it is required);
  *   - `Unknown` only for [[Submission.Unknown]] (the end of the data was sent and no answer came).
  *
  * A tenant's host is resolved once, every address is checked as `SmtpDestination.publicAddress` checks it, and the
  * connection goes to a checked address (no window for DNS rebinding between the check and the connection). STARTTLS
  * that is wanted but not required (`startTls` without `startTlsRequired`) never lets a password go out in plain text.
  */
final class ScalaEeTransport(
    sslContext: SSLContext,
    resolve: String => Seq[InetAddress],
    clientName: Option[String],
    options: () => WriteOptions = () => WriteOptions()
):
  def send(settings: MailTransportSettings, content: MailContent, messageId: String): String =
    settings.problem match
      case Some(problem) => s"Failed ($problem)"
      case None =>
        if settings.tenantConfigured && !SmtpDestination.validName(settings.host.get) then "Failed (The SMTP host must be a public DNS name)"
        else
          try
            val mail = Mail(
              from = Mailbox(settings.username.get),
              to = Seq(Mailbox(content.to)),
              subject = content.subject,
              body = Body.alternative(Body.text(content.text), Body.html(content.html)),
              messageId = Some(messageId)
            )
            val security =
              if settings.startTlsRequired then Security.StartTls
              else if settings.startTls then Security.StartTlsIfOffered
              else Security.Plain
            val smtp = SmtpSettings(
              host = settings.host.get,
              port = settings.port,
              security = security,
              credential = if settings.smtpAuth then Some(Credential.Password(settings.username.get, settings.password.getOrElse(""))) else None,
              timeouts = Timeouts.all(settings.timeoutMillis),
              clientName = clientName
            )
            val allow: InetAddress => Boolean = if settings.tenantConfigured then SmtpDestination.publicAddress else _ => true
            SmtpClient(smtp, JsseConnector(sslContext, allow, resolve)).send(mail, options()) match
              case Submission.Accepted(_, _, _)            => "Sent"
              case Submission.NotSent(f) if f.transient    => s"RetryWait, Failed after the 5th attempt (${Show.short(f.toString)})"
              case Submission.NotSent(f)                   => s"Failed (${Show.short(f.toString)})"
              case Submission.Unknown(f)                   => s"Unknown, never retried (${Show.short(f.toString)})"
          catch case e: MailException => s"Failed (${Show.short(e.getMessage)})"
