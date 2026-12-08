package com.anjunar.scalaee.mail.sasl

/** The platform's secure random source for SCRAM's client nonce (docs/ARCHITECTURE.md 9.4): on the JVM
  * `java.security.SecureRandom`.
  */
private[mail] object SecureRandomSource:
  private val random = new java.security.SecureRandom()

  val bytes: Option[Int => Array[Byte]] = Some { n =>
    val b = new Array[Byte](n)
    random.nextBytes(b)
    b
  }
