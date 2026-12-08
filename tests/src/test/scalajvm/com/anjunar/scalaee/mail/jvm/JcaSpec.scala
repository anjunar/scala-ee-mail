package com.anjunar.scalaee.mail.jvm

import com.anjunar.scalaee.mail.mime.TransferEncoding
import com.anjunar.scalaee.mail.sasl.Sha256
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}

import java.security.MessageDigest
import javax.crypto.{Mac, SecretKeyFactory}
import javax.crypto.spec.{PBEKeySpec, SecretKeySpec}

/** The built-in SHA-256, HMAC and PBKDF2 (docs/ARCHITECTURE.md 9.4), which run on every platform, against the JDK's,
  * and the base64 encoder against the JDK's MIME encoder.
  */
class JcaSpec extends ScalaCheckSuite:
  // 100 cases a property; more with -Dmail.checks=<n> (the JVM's forked tests).
  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(Option(System.getProperty("mail.checks")).flatMap(_.toIntOption).getOrElse(100))

  private val bytes: Gen[Array[Byte]] = Gen.listOf(Gen.choose(-128, 127).map(_.toByte)).map(_.toArray)
  private val long: Gen[Array[Byte]]  = Gen.choose(0, 5000).flatMap(n => Gen.listOfN(n, Gen.choose(-128, 127).map(_.toByte))).map(_.toArray)

  property("SHA-256") {
    Prop.forAll(Gen.oneOf(bytes, long)) { b =>
      assert(Sha256.digest(b).sameElements(MessageDigest.getInstance("SHA-256").digest(b)))
    }
  }

  property("HMAC-SHA-256, keys shorter and longer than a block") {
    Prop.forAll(Gen.oneOf(bytes, long).suchThat(_.nonEmpty), bytes) { (key, message) =>
      val mac = Mac.getInstance("HmacSHA256")
      mac.init(SecretKeySpec(key, "HmacSHA256"))
      assert(Sha256.hmac(key, message).sameElements(mac.doFinal(message)))
    }
  }

  property("PBKDF2-HMAC-SHA-256") {
    val ascii = Gen.choose(1, 40).flatMap(n => Gen.listOfN(n, Gen.alphaNumChar)).map(_.mkString)
    Prop.forAll(ascii, bytes.suchThat(_.nonEmpty), Gen.choose(1, 300), Gen.choose(1, 80)) { (password, salt, iterations, length) =>
      val jdk = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        .generateSecret(PBEKeySpec(password.toCharArray, salt, iterations, length * 8)).getEncoded
      assert(Sha256.pbkdf2(password.getBytes("UTF-8"), salt, iterations, length).sameElements(jdk))
    }
  }

  test("PBKDF2 with SCRAM's usual 4096 iterations") {
    val jdk = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec("pencil".toCharArray, "salt".getBytes, 4096, 256)).getEncoded
    assert(Sha256.pbkdf2("pencil".getBytes, "salt".getBytes, 4096, 32).sameElements(jdk))
  }

  property("base64 as the JDK's MIME encoder writes it") {
    Prop.forAll(Gen.oneOf(bytes, long)) { b =>
      assertEquals(String(TransferEncoding.encodeBase64(b), "US-ASCII"), java.util.Base64.getMimeEncoder.encodeToString(b))
    }
  }
