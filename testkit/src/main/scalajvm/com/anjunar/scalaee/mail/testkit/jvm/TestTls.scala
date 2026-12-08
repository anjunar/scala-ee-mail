package com.anjunar.scalaee.mail.testkit.jvm

import java.io.ByteArrayInputStream
import java.security.KeyStore
import javax.net.ssl.{KeyManagerFactory, SSLContext, TrustManagerFactory}

/** Key stores for the test server's TLS (docs/ARCHITECTURE.md 10.4): self-signed EC certificates (P-256, valid until
  * 2126), made with keytool for this test kit and nothing else; their keys are public here, so they prove nothing
  * outside a test. `localhost` names localhost, 127.0.0.1 and ::1; `other` names other.example only, for the check of
  * the host name.
  */
object TestTls:
  private val localhostP12 =
    "MIIEZgIBAzCCBBAGCSqGSIb3DQEHAaCCBAEEggP9MIID+TCCATAGCSqGSIb3DQEHAaCCASEEggEdMIIBGTCCARUGCyqGSIb3DQEMCgECoIG9MIG6MGYGCSqGSIb3DQEFDTBZMDgGCSqGSIb3DQEFDDArBBRLOj5Mho/W4Khz8JCW/bb86OxT8AICJxACASAwDAYIKoZIhvcNAgkFADAdBglghkgBZQMEASoEEP3WqNYyRjx0HkMbeUaP0UcEUAEUMnlAeVE1Z/1pZOKzHo3ZgZx3rjHekuWyfNF/Fh9aOA2Gf27NeoPZXnkUQHDDKgJYUbtrzP3nzkv3OcI3BVj6hTACzkNmZTx81X73/1U1MUYwIQYJKoZIhvcNAQkUMRQeEgBsAG8AYwBhAGwAaABvAHMAdDAhBgkqhkiG9w0BCRUxFAQSVGltZSAxNzk2NzM4NDY1NTc1MIICwQYJKoZIhvcNAQcGoIICsjCCAq4CAQAwggKnBgkqhkiG9w0BBwEwZgYJKoZIhvcNAQUNMFkwOAYJKoZIhvcNAQUMMCsEFBGUSfGGAR6uSoMCOT0usZxYbjVuAgInEAIBIDAMBggqhkiG9w0CCQUAMB0GCWCGSAFlAwQBKgQQtn2O7sJkGMxA01vtsCjSb4CCAjC95mT0VsLF0QC9DBri4xxxHAJMQFxNQBJO/BLQW5MlL69oAdlzNRe1EF98Mobz3Bb7dUS1PGvG4KsBYSoeY+YWd3P5zz9eHlNWSMktR6XPTDE9+vfI5KgU5EI9jYdh4BCtm4J5BUyS8P79q3BV817XcpHSdZt0fxhm2iQOwL2BmJoI8HENoEk0/mOOjG8gFc1FeZp29V/fc6n80spwBU6Ou7fI02z1VcXgHkKAsr3KMp5hbM3OGGJUD5h64ASb36iN/rwwEnvzG2kc3LfBOqUlzBolG7scFZQWJSnc/8aQmloc/gFyKbrrx+1aYMmz55/CzZFp2w37fpK/xnnKqJ57M8YBU4c0EdZeZh7IShBUZpIvpCps2/Qr1LTvxmPxZkeHwTkyj2uY7YOsFM3l5uN3IGtsGQ9jXsqZix+0bIuY9mDquXI1bxe10O+/zQqccIiI9ThiyC3mYGUAkpEwyg2hZXYRqX0owTScCjv/PrRbixH0ARYjsWlrLoqiKu3r5KosCM8lZoToCsEDNG5AaoPdVMutejcasX12PW/l16MJoj43EQ5PzHyDGRa6E+utD8ulstNWOtWvjNzeQpA8kCzAU+A5Dhul8CJZjcK0KwuU9RBw5yTU+v5NJ4X1qMVquQBuhhLWpCMSAyRt5Kjcv2oDMCToMvBXHJUxaHdKJZoKmA7JgqOoajuYVZ/NNnViC9xNJ+cWHad8lncHZapVp4Z70nUDOq8dCJ3rvrZxY2+GDDBNMDEwDQYJYIZIAWUDBAIBBQAEIHSlMFvw6XA0GjtcuNlnzhEhEzJ6HUuDwRDKAxi40JdFBBRZCW3LaF+MiIS8ZPbhgMzA/m0jjgICJxA="

  private val otherP12 =
    "MIIETgIBAzCCA/gGCSqGSIb3DQEHAaCCA+kEggPlMIID4TCCASgGCSqGSIb3DQEHAaCCARkEggEVMIIBETCCAQ0GCyqGSIb3DQEMCgECoIG9MIG6MGYGCSqGSIb3DQEFDTBZMDgGCSqGSIb3DQEFDDArBBQHG3wQXxQdagt9A+beJSkqMNNrCQICJxACASAwDAYIKoZIhvcNAgkFADAdBglghkgBZQMEASoEEFFiUyE5zPp+xjX3PuQiISEEUDMMSqcxlE2FkTPmfQx8XTXd3g3Nye9BMph5V6NwfExRU//QHL7aEyx6VnuWZuGiRS4p9SK8mVVdi3HdVktcaJnsHBHXJrkJ1yd159S5VjU/MT4wGQYJKoZIhvcNAQkUMQweCgBvAHQAaABlAHIwIQYJKoZIhvcNAQkVMRQEElRpbWUgMTc5NjczODQ2NTg4MDCCArEGCSqGSIb3DQEHBqCCAqIwggKeAgEAMIIClwYJKoZIhvcNAQcBMGYGCSqGSIb3DQEFDTBZMDgGCSqGSIb3DQEFDDArBBRQraa7U2eHo857SSqhO2vQuQcf6AICJxACASAwDAYIKoZIhvcNAgkFADAdBglghkgBZQMEASoEEGUs1SHAXk/1zmjD2P4w0JaAggIgwZon7CrgthKXCxi90cKWC4AR64b68zfhtgDcV3x2aUV6rb2UmFD/G3BZNx2a0MV7T+6+oZrhy8B1sjpD2G2n2+SpReB6Ia8ukt9f1WhZUPBQ5AcGqHBT6kggY9EYKW4+cVMnB7atXJNAjh4QxDIRcXufiH6424Xk+ZUDUe3Y7c5/dOEEUM144fd5udU69Gk93TFYSTDNkBZ8+3L38+1sj0fpdw1nVwl0bf3GdcfA//Kf1EHTg/gUd8676W75dDLF3yJwKyf/LX0upjdhNjqcnnc5QM6g9bhQjXOwq+l01MhR5lQiZ54ZRNYto6u/9z/V95ZrBQJp7wAeZ0Ca9brQwsMYB+fIm4ZCM+s3Ozsw4GnodIhGX1E0zCfT8DySbSfS2276VbOjYAtF6IVwwvxMHxLOIKwEfkJXh1mmQnfcFj5gtra2Q2ICOqrGMhYeokBTwgQJnW0bWE1aANkXRMRAss8FxCbUXaFVkyC2romW9RkGiZi95Mmx9I0TDRmRfJ6hTDR/hkh693HCK2CE91cbOiMNzxnue5QYth9XQXWjigVCtA4OooZssYZ7YNscBuFnQAFHysbnxuxAae1T4558eMmHku/O6QCuiIZ0DC9HIeoLnu38jkPO0dtfxNY6uzPNuy4DZtLHnnRZdFdqsaypKGAkKCrAipSnt30t6E2obDIjtCRU3Xuc6x13G55z9dFv1+C7aaz4BfFltgy2EB7b1jBNMDEwDQYJYIZIAWUDBAIBBQAEINfU0vRyaezwwzuBqPv8FLy0sbCgSoLh9XNHlfjRzEMqBBRW9kN046yendDUk91KUbkoDe8icgICJxA="

  private val password = "testkit".toCharArray

  private def store(base64: String): KeyStore =
    val ks = KeyStore.getInstance("PKCS12")
    ks.load(ByteArrayInputStream(java.util.Base64.getDecoder.decode(base64)), password)
    ks

  private def server(base64: String): SSLContext =
    val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
    kmf.init(store(base64), password)
    val c = SSLContext.getInstance("TLS")
    c.init(kmf.getKeyManagers, null, null)
    c

  /** The server's context with the certificate for localhost. */
  def localhostServer: SSLContext = server(localhostP12)

  /** The server's context with the certificate for other.example. */
  def otherServer: SSLContext = server(otherP12)

  /** A client's context that trusts both test certificates and nothing else. */
  def client: SSLContext =
    val trust = KeyStore.getInstance("PKCS12")
    trust.load(null, null)
    trust.setCertificateEntry("localhost", store(localhostP12).getCertificate("localhost"))
    trust.setCertificateEntry("other", store(otherP12).getCertificate("other"))
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    tmf.init(trust)
    val c = SSLContext.getInstance("TLS")
    c.init(null, tmf.getTrustManagers, null)
    c
