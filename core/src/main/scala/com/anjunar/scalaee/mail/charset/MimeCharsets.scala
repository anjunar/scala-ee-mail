package com.anjunar.scalaee.mail.charset

import java.nio.charset.StandardCharsets

/** The character sets MIME needs, on every runtime (docs/ARCHITECTURE.md 6.4): UTF-8, windows-1252 (which
  * also reads ASCII and Latin-1 labels) and UTF-7 are built in, since Scala Native has few sets of its own and the JDK has no UTF-7; everything else
  * goes to the platform's [[Charsets]]. An unknown set falls back to windows-1252, as mail clients do, and the caller
  * learns that it fell back.
  */
final class MimeCharsets(platform: Charsets):
  /** The text, and whether the named set was unknown and windows-1252 was used instead. */
  def decode(bytes: Array[Byte], offset: Int, length: Int, label: String): (String, Boolean) =
    CharsetLabels.canonical(label) match
      case "utf-8"        => (String(bytes, offset, length, StandardCharsets.UTF_8), false)
      case "windows-1252" => (MimeCharsets.cp1252(bytes, offset, length), false)
      case "utf-7"        => (MimeCharsets.utf7(bytes, offset, length), false)
      case other =>
        platform.decode(bytes, offset, length, other) match
          case Some(text) => (text, false)
          case None       => (MimeCharsets.cp1252(bytes, offset, length), true)

  def text(bytes: Array[Byte], label: String): String = decode(bytes, 0, bytes.length, label)._1

object MimeCharsets:
  /** The built-in sets and the platform's ([[Charsets.platform]]). */
  val default: MimeCharsets = MimeCharsets(Charsets.platform)

  /** Only the sets built in here, and UTF-16 (for tests: the same on every platform). */
  val builtin: MimeCharsets = MimeCharsets(new Charsets:
    def decode(bytes: Array[Byte], offset: Int, length: Int, charset: String) =
      CharsetLabels.canonical(charset) match
        case "utf-16le" => Some(String(bytes, offset, length, StandardCharsets.UTF_16LE))
        case "utf-16be" => Some(String(bytes, offset, length, StandardCharsets.UTF_16BE))
        case _          => None
    def encode(text: String, charset: String) = None)

  private val high: Array[Char] = Array(
    '€', '�', '‚', 'ƒ', '„', '…', '†', '‡', 'ˆ', '‰', 'Š', '‹', 'Œ', '�', 'Ž', '�',
    '�', '‘', '’', '“', '”', '•', '–', '—', '˜', '™', 'š', '›', 'œ', '�', 'ž', 'Ÿ')

  /** windows-1252 by table: 0x80 to 0x9F are its own, the rest is Latin-1. */
  def cp1252(bytes: Array[Byte], offset: Int, length: Int): String =
    val out = new Array[Char](length)
    var i   = 0
    while i < length do
      val b = bytes(offset + i) & 0xff
      out(i) = if b >= 0x80 && b < 0xa0 then high(b - 0x80) else b.toChar
      i += 1
    String(out)

  /** Whether the bytes are well-formed UTF-8 (RFC 3629: no overlong forms, no surrogates, at most U+10FFFF). */
  def isUtf8(bytes: Array[Byte], offset: Int, length: Int): Boolean =
    var i   = offset
    val end = offset + length
    var ok  = true
    while ok && i < end do
      val b = bytes(i) & 0xff
      val n =
        if b < 0x80 then 0
        else if b >= 0xc2 && b <= 0xdf then 1
        else if b >= 0xe0 && b <= 0xef then 2
        else if b >= 0xf0 && b <= 0xf4 then 3
        else -1
      if n < 0 || i + n >= end && n > 0 then ok = false
      else if n > 0 then
        var k = 1
        while ok && k <= n do
          if (bytes(i + k) & 0xc0) != 0x80 then ok = false
          k += 1
        if ok then
          val b1 = bytes(i + 1) & 0xff
          if (b == 0xe0 && b1 < 0xa0) || (b == 0xed && b1 >= 0xa0) || (b == 0xf0 && b1 < 0x90) || (b == 0xf4 && b1 >= 0x90) then ok = false
      i += n + 1
    ok

  private val b64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

  /** UTF-7 (RFC 2152): `+` starts modified base64 of UTF-16, `-` or any non-base64 character ends it, `+-` is `+`. */
  def utf7(bytes: Array[Byte], offset: Int, length: Int): String =
    val out = new StringBuilder(length)
    var i   = offset
    val end = offset + length
    while i < end do
      val c = (bytes(i) & 0xff).toChar
      if c != '+' then { out.append(c); i += 1 }
      else if i + 1 < end && bytes(i + 1) == '-' then { out.append('+'); i += 2 }
      else
        i += 1
        var bits = 0; var acc = 0
        while i < end && b64.indexOf((bytes(i) & 0xff).toChar) >= 0 do
          acc = (acc << 6) | b64.indexOf((bytes(i) & 0xff).toChar); bits += 6
          if bits >= 16 then
            bits -= 16
            out.append(((acc >>> bits) & 0xffff).toChar)
          i += 1
        if i < end && bytes(i) == '-' then i += 1
    out.toString
