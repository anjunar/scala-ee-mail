package com.anjunar.scalaee.mail.sasl

/** The platform's secure random source for SCRAM's client nonce (docs/ARCHITECTURE.md 9.4): Scala Native 0.5 has no
  * `java.security.SecureRandom`, so there is none, and [[Sasl.mechanisms]] leaves SCRAM-SHA-256 out. An application
  * that needs it builds `ScramSha256(random)` with its own source.
  */
private[mail] object SecureRandomSource:
  val bytes: Option[Int => Array[Byte]] = None
