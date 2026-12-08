package com.anjunar.scalaee.mail.charset

/** The names mail uses for character sets, mapped to the set a mail client should decode with. Follows the WHATWG
  * Encoding Standard where it differs from IANA (a label for Latin-1 or ASCII decodes as windows-1252, `gb2312` as GBK,
  * `ks_c_5601-1987` as windows-949), because senders mislabel exactly that way. The result is a canonical lower-case
  * name; a backend resolves it to its own decoder. Unknown labels come back cleaned but unchanged.
  */
object CharsetLabels:
  private val aliases: Map[String, String] = Map(
    "utf8" -> "utf-8", "unicode-1-1-utf-8" -> "utf-8", "x-unicode20utf8" -> "utf-8",
    "ascii" -> "windows-1252", "us-ascii" -> "windows-1252", "ansi_x3.4-1968" -> "windows-1252", "iso646-us" -> "windows-1252",
    "iso-8859-1" -> "windows-1252", "iso8859-1" -> "windows-1252", "iso_8859-1" -> "windows-1252", "latin1" -> "windows-1252",
    "l1" -> "windows-1252", "cp1252" -> "windows-1252", "x-cp1252" -> "windows-1252", "cp819" -> "windows-1252",
    "iso-8859-9" -> "windows-1254", "latin5" -> "windows-1254", "iso-8859-11" -> "windows-874", "tis-620" -> "windows-874",
    "iso-8859-15" -> "iso-8859-15", "latin9" -> "iso-8859-15", "latin-9" -> "iso-8859-15",
    "iso-8859-2" -> "iso-8859-2", "latin2" -> "iso-8859-2",
    "gb2312" -> "gbk", "gb_2312-80" -> "gbk", "x-gbk" -> "gbk", "chinese" -> "gbk", "csgb2312" -> "gbk", "euc-cn" -> "gbk",
    "gb18030" -> "gb18030",
    "ks_c_5601-1987" -> "windows-949", "ks_c_5601-1989" -> "windows-949", "euc-kr" -> "windows-949", "korean" -> "windows-949",
    "shift_jis" -> "shift_jis", "sjis" -> "shift_jis", "x-sjis" -> "shift_jis", "ms932" -> "shift_jis", "windows-31j" -> "shift_jis",
    "big5" -> "big5", "big5-hkscs" -> "big5", "x-x-big5" -> "big5",
    "koi8-r" -> "koi8-r", "koi8_r" -> "koi8-r", "koi8-u" -> "koi8-u",
    "utf-16" -> "utf-16le", "unicode" -> "utf-16le", "ucs-2" -> "utf-16le",
    "x-user-defined" -> "windows-1252", "unknown-8bit" -> "windows-1252", "x-unknown" -> "windows-1252", "unknown" -> "windows-1252"
  )

  /** Lower case, quotes and surrounding spaces removed, aliases resolved. */
  def canonical(label: String): String =
    val cleaned = lower(label.trim.stripPrefix("\"").stripSuffix("\"").trim)
    aliases.getOrElse(cleaned, cleaned)

  /** ASCII lower case, independent of the default locale. */
  def lower(s: String): String =
    val b = new StringBuilder(s.length)
    var i = 0
    while i < s.length do
      val c = s.charAt(i)
      b.append(if c >= 'A' && c <= 'Z' then (c + 32).toChar else c)
      i += 1
    b.toString
