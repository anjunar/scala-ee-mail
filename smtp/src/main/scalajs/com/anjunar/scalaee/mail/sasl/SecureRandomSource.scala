package com.anjunar.scalaee.mail.sasl

import scala.scalajs.js
import scala.scalajs.js.typedarray.Int8Array

/** The platform's secure random source for SCRAM's client nonce (docs/ARCHITECTURE.md 9.4): on Scala.js the Web Crypto
  * API's `crypto.getRandomValues`, which browsers and Node.js 19 and later have as a global; None where it is missing.
  */
private[mail] object SecureRandomSource:
  val bytes: Option[Int => Array[Byte]] =
    val crypto = js.Dynamic.global.globalThis.crypto
    if js.isUndefined(crypto) || js.isUndefined(crypto.getRandomValues) then None
    else
      Some { n =>
        val a = new Int8Array(n)
        crypto.getRandomValues(a)
        Array.tabulate(n)(i => a(i))
      }
