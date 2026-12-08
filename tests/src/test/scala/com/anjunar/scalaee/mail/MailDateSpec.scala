package com.anjunar.scalaee.mail


class MailDateSpec extends munit.FunSuite:
  // 2026-12-08T09:00:00Z
  private val nineUtc = 1796720400000L

  test("days from the civil calendar") {
    assert(MailDate.daysFromCivil(1970, 1, 1) == 0)
    assert(MailDate.daysFromCivil(2000, 3, 1) == 11017)
    assert(MailDate.daysFromCivil(1969, 12, 31) == -1)
    assert(MailDate.epochMillis(2026, 12, 8, 9, 0, 0, 0) == nineUtc)
  }

  test("the Date header in its usual and obsolete forms (RFC 5322 3.3, 4.3)") {
    assert(MailDate.parse("Tue, 08 Dec 2026 10:00:00 +0100").contains(nineUtc))
    assert(MailDate.parse("8 Dec 2026 10:00:00 +0100 (CET)").contains(nineUtc))
    assert(MailDate.parse("Tue,  8 Dec 2026 04:00:00 -0500").contains(nineUtc))
    assert(MailDate.parse("Tue, 8 Dec 26 09:00:00 GMT").contains(nineUtc))
    assert(MailDate.parse("Tue, 8 Dec 2026 01:00:00 PST").contains(nineUtc))
    assert(MailDate.parse("Dec 8 2026 09:00:00").contains(nineUtc))
    assert(MailDate.parse("Tue, 08 Dec 2026 09:00 +0000").contains(nineUtc))
    assert(MailDate.parse("Sun, 1 Jan 1995 00:00:00 +0000").contains(788918400000L))
    assert(MailDate.parse("no date").isEmpty)
    assert(MailDate.parse("").isEmpty)
  }

  test("IMAP's INTERNALDATE (RFC 3501 9)") {
    assert(MailDate.internalDate("08-Dec-2026 10:00:00 +0100").contains(nineUtc))
    assert(MailDate.internalDate(" 8-Dec-2026 09:00:00 +0000").contains(nineUtc))
    assert(MailDate.internalDate("08-Foo-2026 10:00:00 +0100").isEmpty)
  }
