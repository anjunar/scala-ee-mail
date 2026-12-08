package com.anjunar.scalaee.mail.charset

import java.nio.ByteBuffer
import java.nio.charset.{Charset, CodingErrorAction}

/** Text in a named character set (docs/ARCHITECTURE.md 6.4), the seam to the platform. Names are canonical names of
  * [[CharsetLabels]]. [[Charsets.platform]] is `java.nio.charset` on every platform: every set of the JDK on the JVM
  * (in a native image with `-H:+AddAllCharsets`), and what Scala.js and Scala Native implement there (UTF-8, ASCII,
  * Latin-1, UTF-16). A platform with more of its own (iOS) gives its own implementation. UTF-8, windows-1252 and UTF-7
  * never reach it: [[MimeCharsets]] has them built in.
  */
trait Charsets:
  /** None when the set is unknown here; malformed input is replaced (U+FFFD), never refused. */
  def decode(bytes: Array[Byte], offset: Int, length: Int, charset: String): Option[String]

  /** None when the set is unknown here or cannot encode `text`. */
  def encode(text: String, charset: String): Option[Array[Byte]]

object Charsets:
  /** `java.nio.charset` of the platform. */
  val platform: Charsets = new Charsets:
    // The names of CharsetLabels that the JDK knows under another name.
    private val jdkNames = Map(
      "windows-949" -> "x-windows-949", "windows-874" -> "x-windows-874", "shift_jis" -> "windows-31j",
      "big5" -> "Big5-HKSCS", "gbk" -> "GBK")

    private def lookup(label: String): Option[Charset] =
      val name = CharsetLabels.canonical(label)
      val jdk  = jdkNames.getOrElse(name, name)
      try if Charset.isSupported(jdk) then Some(Charset.forName(jdk)) else None
      catch case _: IllegalArgumentException => None // an illegal name (IllegalCharsetNameException)

    def decode(bytes: Array[Byte], offset: Int, length: Int, charset: String): Option[String] =
      lookup(charset).map { cs =>
        cs.newDecoder().onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
          .decode(ByteBuffer.wrap(bytes, offset, length)).toString
      }

    def encode(text: String, charset: String): Option[Array[Byte]] =
      lookup(charset).filter(_.canEncode).flatMap { cs =>
        val encoder = cs.newEncoder()
        if !encoder.canEncode(text) then None
        else
          val out = encoder.encode(java.nio.CharBuffer.wrap(text))
          val a   = new Array[Byte](out.remaining)
          out.get(a)
          Some(a)
      }

  /** Knows no set: with it, [[MimeCharsets]] has only its built-in ones. */
  val none: Charsets = new Charsets:
    def decode(bytes: Array[Byte], offset: Int, length: Int, charset: String): Option[String] = None
    def encode(text: String, charset: String): Option[Array[Byte]]                           = None
