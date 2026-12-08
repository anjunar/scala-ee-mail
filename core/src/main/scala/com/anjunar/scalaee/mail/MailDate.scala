package com.anjunar.scalaee.mail

import com.anjunar.scalaee.mail.charset.CharsetLabels.lower

/** Dates of mail as milliseconds since the epoch (UTC), without `java.time` (docs/ARCHITECTURE.md 4.4): the `Date` header
  * (RFC 5322 3.3, with the obsolete forms of 4.3: two-digit years, zone names, seconds missing) and the INTERNALDATE of
  * IMAP (RFC 3501 9, `17-Jul-1996 02:44:25 -0700`). Lenient as senders are: a missing weekday, a comment after the
  * zone, the day after the month, a missing zone (read as UTC).
  */
object MailDate:
  private val months = Vector("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")

  /** Zone names of RFC 5322 4.3 and two that mail still carries, in minutes east of UTC. */
  private val zones = Map(
    "ut" -> 0, "utc" -> 0, "gmt" -> 0, "z" -> 0,
    "est" -> -300, "edt" -> -240, "cst" -> -360, "cdt" -> -300,
    "mst" -> -420, "mdt" -> -360, "pst" -> -480, "pdt" -> -420,
    "cet" -> 60, "cest" -> 120)

  /** The `Date` header; None when it cannot be read. */
  def parse(value: String): Option[Long] =
    val tokens = split(withoutComments(value))
    val month  = tokens.indexWhere(t => monthOf(t) >= 0)
    if month < 0 then None
    else
      val m = monthOf(tokens(month))
      // "3 Jan 2023" or, as some senders write, "Jan 3 2023"
      val (day, year) =
        if month > 0 && isNumber(tokens(month - 1)) then (number(tokens(month - 1)), tokens.lift(month + 1).filter(isNumber).map(number))
        else (tokens.lift(month + 1).filter(isNumber).map(number).getOrElse(-1), tokens.lift(month + 2).filter(isNumber).map(number))
      val time = tokens.find(_.contains(':'))
      val zone = tokens.drop(month).find(t => t.length >= 2 && (t.charAt(0) == '+' || t.charAt(0) == '-') && t.drop(1).forall(_.isDigit))
        .orElse(tokens.drop(month).find(t => zones.contains(lower(t))))
      for
        y      <- year.map(fullYear)
        if day >= 1 && day <= 31
        (h, mi, s) <- time.flatMap(clock).orElse(Some((0, 0, 0)))
        offset <- zone.map(zoneOffset).getOrElse(Some(0))
      yield epochMillis(y, m + 1, day, h, mi, s, offset)

  /** IMAP's INTERNALDATE: `dd-Mon-yyyy hh:mm:ss +zzzz`, the day space-padded or not. */
  def internalDate(value: String): Option[Long] =
    val s     = value.trim
    val space = s.indexOf(' ')
    if space < 0 then None
    else
      val date = splitOn(s.substring(0, space), '-')
      val rest = split(s.substring(space + 1))
      val m    = if date.length == 3 then monthOf(date(1)) else -1
      if m < 0 || rest.length != 2 || !isNumber(date(0)) || !isNumber(date(2)) then None
      else
        for
          (h, mi, sec) <- clock(rest(0))
          offset       <- zoneOffset(rest(1))
        yield epochMillis(number(date(2)), m + 1, number(date(0)), h, mi, sec, offset)

  /** Days since 1970-01-01 of a date of the proleptic Gregorian calendar (H. Hinnant, "chrono-compatible low-level
    * date algorithms", days_from_civil).
    */
  def daysFromCivil(year: Int, month: Int, day: Int): Long =
    val y   = if month <= 2 then year - 1 else year
    val era = (if y >= 0 then y else y - 399) / 400
    val yoe = y - era * 400
    val doy = (153 * (if month > 2 then month - 3 else month + 9) + 2) / 5 + day - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    era.toLong * 146097 + doe - 719468

  def epochMillis(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int, offsetMinutes: Int): Long =
    ((daysFromCivil(year, month, day) * 24 + hour) * 60 + minute - offsetMinutes) * 60000L + second * 1000L

  /** The date of a day since 1970-01-01 (H. Hinnant, civil_from_days): year, month (1 to 12), day (1 to 31). */
  def civilFromDays(days: Long): (Int, Int, Int) =
    val z   = days + 719468
    val era = (if z >= 0 then z else z - 146096) / 146097
    val doe = z - era * 146097
    val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp  = (5 * doy + 2) / 153
    val d   = doy - (153 * mp + 2) / 5 + 1
    val m   = if mp < 10 then mp + 3 else mp - 9
    val y   = yoe + era * 400 + (if m <= 2 then 1 else 0)
    (y.toInt, m.toInt, d.toInt)

  private val dayNames = Vector("Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed") // 1970-01-01 was a Thursday
  private val monthNames = Vector("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

  /** The `Date` header of RFC 5322 3.3 for an instant seen at `offsetMinutes` east of UTC:
    * `Tue, 8 Dec 2026 14:05:09 +0100`. Seconds are always written, the zone as a number.
    */
  def format(epochMillis: Long, offsetMinutes: Int = 0): String =
    require(offsetMinutes > -24 * 60 && offsetMinutes < 24 * 60, "offset beyond a day")
    val local   = Math.floorDiv(epochMillis, 1000L) + offsetMinutes * 60L
    val days    = Math.floorDiv(local, 86400L)
    val seconds = Math.floorMod(local, 86400L).toInt
    val (y, m, d) = civilFromDays(days)
    val sign    = if offsetMinutes < 0 then "-" else "+"
    val off     = math.abs(offsetMinutes)
    def two(n: Int) = if n < 10 then "0" + n else n.toString
    val year    = if y >= 1000 then y.toString else ("000" + y).takeRight(4)
    s"${dayNames(Math.floorMod(days, 7L).toInt)}, $d ${monthNames(m - 1)} $year ${two(seconds / 3600)}:${two(seconds / 60 % 60)}:${two(seconds % 60)} $sign${two(off / 60)}${two(off % 60)}"

  private def withoutComments(s: String): String =
    val b     = new StringBuilder(s.length)
    var depth = 0
    s.foreach { c =>
      if c == '(' then depth += 1
      else if c == ')' && depth > 0 then depth -= 1
      else if depth == 0 then b.append(if c == ',' then ' ' else c)
    }
    b.toString

  private def split(s: String): Vector[String] =
    val out = Vector.newBuilder[String]
    var i   = 0
    while i < s.length do
      while i < s.length && s.charAt(i) <= ' ' do i += 1
      val start = i
      while i < s.length && s.charAt(i) > ' ' do i += 1
      if i > start then out += s.substring(start, i)
    out.result()

  /** Splits at a character, by hand: `split` of String and StringOps takes a regular expression (docs/ARCHITECTURE.md 4.4). */
  private def splitOn(s: String, c: Char): Vector[String] =
    val out  = Vector.newBuilder[String]
    var from = 0
    var at   = s.indexOf(c)
    while at >= 0 do
      out += s.substring(from, at)
      from = at + 1
      at = s.indexOf(c, from)
    out += s.substring(from)
    out.result()

  private def monthOf(token: String): Int =
    if token.length < 3 || !token.forall(_.isLetter) then -1 else months.indexOf(lower(token.substring(0, 3)))

  private def isNumber(t: String): Boolean = t.nonEmpty && t.length <= 4 && t.forall(c => c >= '0' && c <= '9')
  private def number(t: String): Int       = t.foldLeft(0)((n, c) => n * 10 + (c - '0'))

  /** RFC 5322 4.3: two digits below 50 are 20xx, others 19xx; three digits add 1900. */
  private def fullYear(y: Int): Int = if y < 50 then 2000 + y else if y < 1000 then 1900 + y else y

  private def clock(t: String): Option[(Int, Int, Int)] =
    val parts = splitOn(t, ':')
    if parts.length < 2 || parts.length > 3 || !parts.forall(p => p.nonEmpty && p.length <= 2 && p.forall(_.isDigit)) then None
    else
      val h = number(parts(0)); val m = number(parts(1)); val s = if parts.length == 3 then number(parts(2)) else 0
      if h > 23 || m > 59 || s > 60 then None else Some((h, m, math.min(s, 59)))

  private def zoneOffset(t: String): Option[Int] =
    if t.length == 5 && (t.charAt(0) == '+' || t.charAt(0) == '-') && t.drop(1).forall(_.isDigit) then
      val minutes = number(t.substring(1, 3)) * 60 + number(t.substring(3, 5))
      Some(if t.charAt(0) == '-' then -minutes else minutes)
    else zones.get(lower(t)).orElse(Some(0)) // military and unknown zones: RFC 5322 4.3 says read as UTC
