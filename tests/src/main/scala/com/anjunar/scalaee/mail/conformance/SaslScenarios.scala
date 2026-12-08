package com.anjunar.scalaee.mail.conformance

import com.anjunar.scalaee.mail.sasl.*

import java.nio.charset.StandardCharsets.UTF_8

/** SASL (docs/ARCHITECTURE.md 9): the hashes against their standards' vectors, the mechanisms' messages, the choice. */
object SaslScenarios:
  import Show.*

  private def hex(b: Array[Byte]): String = b.map(x => f"${x & 0xff}%02x").mkString
  private def bytes(s: String): Array[Byte] = s.getBytes(UTF_8)

  private def same(what: String, actual: String, expected: String): Unit =
    check(what, actual == expected, s"$actual, expected $expected")

  /** A fixed nonce source: bytes 0, 1, 2, … */
  private val counting: Int => Array[Byte] = n => Array.tabulate(n)(_.toByte)

  val all: Seq[(String, () => Unit)] = Seq(
    "sasl-hashes" -> { () =>
      // FIPS 180-4 (examples of NIST's CSRC), RFC 4231 4.2 and 4.3, RFC 7914 11 (PBKDF2-HMAC-SHA-256, c = 1).
      same("SHA-256 of 'abc'", hex(Sha256.digest(bytes("abc"))), "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
      same("SHA-256 of ''", hex(Sha256.digest(Array.emptyByteArray)), "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
      same("SHA-256 of 448 bits", hex(Sha256.digest(bytes("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"))),
        "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1")
      same("HMAC-SHA-256 RFC 4231 case 1", hex(Sha256.hmac(Array.fill(20)(0x0b.toByte), bytes("Hi There"))),
        "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7")
      same("HMAC-SHA-256 RFC 4231 case 2", hex(Sha256.hmac(bytes("Jefe"), bytes("what do ya want for nothing?"))),
        "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843")
      same("PBKDF2-HMAC-SHA-256 RFC 7914 (c = 1)", hex(Sha256.pbkdf2(bytes("passwd"), bytes("salt"), 1, 64)),
        "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc49ca9cccf179b645991664b39d77ef317c71b845b1e30bd509112041d3a19783")
      println(s"a million 'a': ${hex(Sha256.digest(Array.fill(1_000_000)('a'.toByte)))}")
      check("constant-time comparison", Sha256.same(bytes("abc"), bytes("abc")) && !Sha256.same(bytes("abc"), bytes("abd")) && !Sha256.same(bytes("ab"), bytes("abc")))
    },
    "sasl-scram-rfc7677" -> { () =>
      // RFC 7677 3: user "user", password "pencil", the client nonce given.
      val exchange = ScramSha256(counting).exchange(Credential.Password("user", "pencil"), "rOprNGfwEbeRWgbNEkqO")
      same("client-first", String(exchange.initial.get, UTF_8), "n,,n=user,r=rOprNGfwEbeRWgbNEkqO")
      val serverFirst = "r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0,s=W22ZaJ0SNY7soEsUEjb6gQ==,i=4096"
      same("client-final", String(exchange.respond(bytes(serverFirst)), UTF_8),
        "c=biws,r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0,p=dHzbZapWIk4jUhN+Ute9ytag9zjfMHgsqmmiz7AndVQ=")
      check("server-final verified", exchange.respond(bytes("v=6rriTRBi23WpRR/wtup+mMhUZUn/dB5nLTJRsjl95G4=")).isEmpty)
      exchange.success()
      println("success accepted after the server's signature")
    },
    "sasl-scram-refusals" -> { () =>
      def attempt(what: String)(body: => Any): Unit =
        try
          body
          println(s"FAIL $what: accepted")
        catch case e: SaslException => println(s"refused $what: ${text(e.getMessage)}")
      val first = "r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0,s=W22ZaJ0SNY7soEsUEjb6gQ==,i=4096"
      def started() =
        val e = ScramSha256(counting).exchange(Credential.Password("user", "pencil"), "rOprNGfwEbeRWgbNEkqO")
        e.initial
        e
      attempt("a wrong server signature") { val e = started(); e.respond(bytes(first)); e.respond(bytes("v=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")) }
      attempt("success without a server signature") { val e = started(); e.respond(bytes(first)); e.success() }
      attempt("a nonce that does not extend ours") { val e = started(); e.respond(bytes("r=xyz,s=QUJD,i=4096")) }
      attempt("a nonce equal to ours") { val e = started(); e.respond(bytes("r=rOprNGfwEbeRWgbNEkqO,s=QUJD,i=4096")) }
      attempt("an iteration count below 4096") { val e = started(); e.respond(bytes("r=rOprNGfwEbeRWgbNEkqOx,s=QUJD,i=1")) }
      attempt("a server error") { val e = started(); e.respond(bytes("e=unknown-user")) }
      attempt("an unknown mandatory extension") { val e = started(); e.respond(bytes("m=ext,r=rOprNGfwEbeRWgbNEkqOx,s=QUJD,i=4096")) }
      attempt("a salt that is no base64") { val e = started(); e.respond(bytes("r=rOprNGfwEbeRWgbNEkqOx,s=!!,i=4096")) }
      attempt("a token for SCRAM") { ScramSha256(counting).start(Credential.Token("u", "t"), "h", 587) }
    },
    "sasl-mechanisms" -> { () =>
      val password = Credential.Password("user", "pencil")
      val token    = Credential.Token("ada@example.org", "ya29.token")
      println(s"PLAIN: ${text(String(Plain.start(password, "h", 587).initial.get, UTF_8))}")
      val login = Login.start(password, "h", 587)
      println(s"LOGIN initial: ${login.initial.fold("none")(b => text(String(b, UTF_8)))}")
      println(s"LOGIN 1: ${text(String(login.respond(bytes("Username:")), UTF_8))}")
      println(s"LOGIN 2: ${text(String(login.respond(bytes("Password:")), UTF_8))}")
      println(s"XOAUTH2: ${text(String(XOAuth2.start(token, "h", 587).initial.get, UTF_8))}")
      println(s"OAUTHBEARER: ${text(String(OAuthBearer.start(token, "smtp.example.org", 587).initial.get, UTF_8))}")
      println(s"OAUTHBEARER after an error: ${hex(OAuthBearer.start(token, "h", 587).respond(bytes("{}")))}")
      println(s"SCRAM-SHA-256 with counting nonce: ${text(String(ScramSha256(counting).start(password, "h", 587).initial.get, UTF_8))}")
      println(s"saslName: ${Sasl.saslName("a=b,c")}")
      println(s"toString: $password $token")
      Seq(Credential.Password("a\u0000b", "p"), Credential.Password("a", "p\r\n"), Credential.Token("a", "t\u0001")).foreach { c =>
        val mechanism = if c.isInstanceOf[Credential.Token] then XOAuth2 else Plain
        try
          mechanism.start(c, "h", 587)
          println(s"FAIL ${mechanism.name} took a control character")
        catch case e: SaslException => println(s"refused by ${mechanism.name}: ${e.getMessage}")
      }
    },
    "sasl-choice" -> { () =>
      val all      = Seq(OAuthBearer, XOAuth2, ScramSha256(counting), Plain, Login)
      val password = Credential.Password("user", "pencil")
      val token    = Credential.Token("ada@example.org", "ya29.token")
      def chosen(offered: Set[String], c: Credential, tls: Boolean) =
        println(s"${offered.toSeq.sorted.mkString(" ")} ${if c.isInstanceOf[Credential.Token] then "token" else "password"} ${if tls then "TLS" else "plain"} -> ${Sasl.choose(all, offered, c, tls).fold("none")(_.name)}")
      chosen(Set("PLAIN", "LOGIN", "SCRAM-SHA-256"), password, tls = true)
      chosen(Set("plain", "login"), password, tls = true)
      chosen(Set("PLAIN", "LOGIN"), password, tls = false)
      chosen(Set("PLAIN", "SCRAM-SHA-256"), password, tls = false)
      chosen(Set("LOGIN"), password, tls = true)
      chosen(Set("XOAUTH2", "OAUTHBEARER", "PLAIN"), token, tls = true)
      chosen(Set("XOAUTH2", "PLAIN"), token, tls = true)
      chosen(Set("XOAUTH2"), token, tls = false)
      chosen(Set("PLAIN"), token, tls = true)
      chosen(Set("CRAM-MD5", "DIGEST-MD5"), password, tls = true)
    },
    "sasl-platform-mechanisms" -> { () =>
      println("[per-platform]")
      println(s"default mechanisms: ${Sasl.mechanisms.map(_.name).mkString(", ")}")
    }
  )
