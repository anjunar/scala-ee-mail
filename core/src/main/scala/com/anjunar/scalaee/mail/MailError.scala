package com.anjunar.scalaee.mail

/** What the message layer refuses (docs/ARCHITECTURE.md 6.5). Reading refuses only a message beyond its limits; it
  * forgives everything else and lists it as a [[mime.Defect]]. Writing refuses input that would make a wrong message:
  * a line break in a header value, an address that is not one, a header name that is not one.
  */
enum MailError:
  /** A fixed limit of the reader (header bytes, fields, depth, parts) was passed; `value` is the limit. */
  case LimitExceeded(limit: String, value: Long)

  /** Input the writer cannot put into a message as given: `what` names the place, `reason` says why. */
  case Invalid(what: String, reason: String)

/** The one exception of the message layer. The SMTP client does not throw it: its failures are values
  * (`smtp.Submission`).
  */
final class MailException(val error: MailError) extends RuntimeException(MailException.text(error), null, false, false)

object MailException:
  def raise(error: MailError): Nothing = throw MailException(error)

  def invalid(what: String, reason: String): Nothing = raise(MailError.Invalid(what, reason))

  private def text(error: MailError): String = error match
    case MailError.LimitExceeded(limit, value) => s"limit exceeded: $limit (at most $value)"
    case MailError.Invalid(what, reason)       => s"invalid $what: $reason"
