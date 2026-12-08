package com.anjunar.scalaee.mail.sasl

/** SHA-256 (FIPS 180-4), HMAC-SHA-256 (RFC 2104) and PBKDF2-HMAC-SHA-256 (RFC 8018) in plain Scala, for SCRAM on every
  * platform (docs/ARCHITECTURE.md 9.4): Scala.js and Scala Native have no `MessageDigest`. Checked against the vectors
  * of FIPS 180-4, RFC 4231 and RFC 7677, and against the JDK's on the JVM (tests). Not constant-time, which a client
  * does not need: it hashes its own password with a salt the server chose, and compares only the server's signature,
  * with [[same]].
  */
object Sha256:
  private val k = Array(
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2)

  def digest(message: Array[Byte]): Array[Byte] =
    val h      = Array(0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19)
    val bitLen = message.length.toLong * 8
    val padded = new Array[Byte](((message.length + 9 + 63) / 64) * 64)
    System.arraycopy(message, 0, padded, 0, message.length)
    padded(message.length) = 0x80.toByte
    var i = 0
    while i < 8 do { padded(padded.length - 1 - i) = (bitLen >>> (8 * i)).toByte; i += 1 }
    val w     = new Array[Int](64)
    var block = 0
    while block < padded.length do
      var t = 0
      while t < 16 do
        val o = block + t * 4
        w(t) = ((padded(o) & 0xff) << 24) | ((padded(o + 1) & 0xff) << 16) | ((padded(o + 2) & 0xff) << 8) | (padded(o + 3) & 0xff)
        t += 1
      while t < 64 do
        val s0 = Integer.rotateRight(w(t - 15), 7) ^ Integer.rotateRight(w(t - 15), 18) ^ (w(t - 15) >>> 3)
        val s1 = Integer.rotateRight(w(t - 2), 17) ^ Integer.rotateRight(w(t - 2), 19) ^ (w(t - 2) >>> 10)
        w(t) = w(t - 16) + s0 + w(t - 7) + s1
        t += 1
      var a = h(0); var b = h(1); var c = h(2); var d = h(3); var e = h(4); var f = h(5); var g = h(6); var hh = h(7)
      t = 0
      while t < 64 do
        val s1    = Integer.rotateRight(e, 6) ^ Integer.rotateRight(e, 11) ^ Integer.rotateRight(e, 25)
        val ch    = (e & f) ^ (~e & g)
        val temp1 = hh + s1 + ch + k(t) + w(t)
        val s0    = Integer.rotateRight(a, 2) ^ Integer.rotateRight(a, 13) ^ Integer.rotateRight(a, 22)
        val maj   = (a & b) ^ (a & c) ^ (b & c)
        val temp2 = s0 + maj
        hh = g; g = f; f = e; e = d + temp1; d = c; c = b; b = a; a = temp1 + temp2
        t += 1
      h(0) += a; h(1) += b; h(2) += c; h(3) += d; h(4) += e; h(5) += f; h(6) += g; h(7) += hh
      block += 64
    val out = new Array[Byte](32)
    i = 0
    while i < 8 do
      out(i * 4) = (h(i) >>> 24).toByte; out(i * 4 + 1) = (h(i) >>> 16).toByte
      out(i * 4 + 2) = (h(i) >>> 8).toByte; out(i * 4 + 3) = h(i).toByte
      i += 1
    out

  def hmac(key: Array[Byte], data: Array[Byte]): Array[Byte] =
    val k0    = if key.length > 64 then digest(key) else key
    val block = java.util.Arrays.copyOf(k0, 64)
    val inner = new Array[Byte](64 + data.length)
    var i     = 0
    while i < 64 do { inner(i) = (block(i) ^ 0x36).toByte; i += 1 }
    System.arraycopy(data, 0, inner, 64, data.length)
    val innerHash = digest(inner)
    val outer     = new Array[Byte](64 + 32)
    i = 0
    while i < 64 do { outer(i) = (block(i) ^ 0x5c).toByte; i += 1 }
    System.arraycopy(innerHash, 0, outer, 64, 32)
    digest(outer)

  def pbkdf2(password: Array[Byte], salt: Array[Byte], iterations: Int, length: Int): Array[Byte] =
    require(iterations >= 1 && length >= 1, "PBKDF2: at least one iteration and one byte")
    val out   = new Array[Byte](length)
    var block = 1
    var at    = 0
    while at < length do
      val s = java.util.Arrays.copyOf(salt, salt.length + 4)
      s(salt.length) = (block >>> 24).toByte; s(salt.length + 1) = (block >>> 16).toByte
      s(salt.length + 2) = (block >>> 8).toByte; s(salt.length + 3) = block.toByte
      var u = hmac(password, s)
      val t = u.clone()
      var i = 1
      while i < iterations do
        u = hmac(password, u)
        var j = 0
        while j < t.length do { t(j) = (t(j) ^ u(j)).toByte; j += 1 }
        i += 1
      val n = math.min(t.length, length - at)
      System.arraycopy(t, 0, out, at, n)
      at += n
      block += 1
    out

  /** Equality in a time that does not depend on where the arrays differ. */
  def same(a: Array[Byte], b: Array[Byte]): Boolean =
    if a.length != b.length then false
    else
      var diff = 0
      var i    = 0
      while i < a.length do { diff |= a(i) ^ b(i); i += 1 }
      diff == 0
