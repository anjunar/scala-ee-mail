// Scala EE Mail: root build (docs/ARCHITECTURE.md 4; phase M1 of 15, docs/m1/report.md).
//
// Layout
//   core/       scala-ee-mail: the message layer (5, 6): mailboxes, the mail, reading and writing MIME. Depends on the
//               Scala library only (4.1). JVM, Scala.js, Scala Native.
//   smtp/       scala-ee-mail-smtp: SMTP submission (7, 8) and SASL (9) over the connection seam; the JVM row brings the
//               connector on the JDK's sockets and TLS (scalajvm/). Depends on the core only.
//   testkit/    scala-ee-mail-testkit: an SMTP server for tests (10): in memory on every platform, on a socket with TLS on
//               the JVM. Depends on the core and smtp.
//   tests/      the conformance program (main sources, so that the same program is linked and run on every target,
//               12.2), the unit tests (test sources, JVM and Node.js), the golden logs (tests/golden/). Not published.
//   reference/  the reference checks against Angus Mail 2.0.5 (12.3): reading, writing and submission triangulated
//               with the implementation the application uses today. JVM only, not published.
//   pilot/      the pilot (12.4): the application's SMTP transport on scala-ee-mail, beside its Jakarta Mail original.
//               JVM only, not published.
//
// Checks (root project; docs/m1/report.md has the commands and their evidence files)
//   conformanceCheck    12.2: the conformance program on the JVM, on Node.js (fastLinkJS and fullLinkJS) and as a native
//                       image (--exact-reachability-metadata, no metadata file), every log compared with its golden file.
//                       SCALA_EE_SKIP_NATIVE_IMAGE=1 leaves the native image out.
//   nativeLinkCheck     12.2: the conformance program linked with Scala Native, run and compared.
//   referenceCheck      12.3: reading, writing and submission against Angus Mail.
//   pilotCheck          12.4: the pilot, compared with pilot/golden/.
//   forbiddenApiCheck   12.5, 4.1, 4.2: the class files of the core, smtp and the testkit against the forbidden APIs,
//                       their sources and dependencies.
//   apiCheck            12.6: MiMa and TASTy-MiMa (project/ApiCheck.scala); SCALA_EE_API_BASELINE names the published
//                       release to compare with (unset before 1.1).
//
// The Scala Next axis (4.4): SCALA_EE_SCALA_VERSION, read when the build is loaded, sets the Scala version of the whole
// build, as in the siblings. Default: 3.9.0 (LTS).

import com.jsuereth.sbtpgp.PgpKeys.gpgCommand

lazy val scalaV: String =
  sys.env.get("SCALA_EE_SCALA_VERSION").map(_.trim).filter(_.nonEmpty).getOrElse(ApiCheck.releaseScalaVersion)

ThisBuild / organization         := "com.anjunar"
ThisBuild / organizationName     := "Anjunar"
ThisBuild / organizationHomepage := Some(uri("https://github.com/anjunar"))
// The metadata of the published POMs, as in the siblings: the repository's address on GitHub, its author, and the
// licence of the file LICENSE, MIT, the owner's choice for every member of the family (2026-12-05). No e-mail address is
// published.
ThisBuild / description   := "Scala EE Mail: MIME messages and SMTP submission for Scala 3, without Jakarta Mail."
ThisBuild / homepage      := Some(uri("https://github.com/anjunar/scala-ee-mail"))
ThisBuild / scmInfo       := Some(ScmInfo(uri("https://github.com/anjunar/scala-ee-mail"), "scm:git:https://github.com/anjunar/scala-ee-mail.git"))
ThisBuild / developers    := List(Developer("anjunar", "Patrick Bittner", "", uri("https://github.com/anjunar")))
ThisBuild / licenses      := List(License.MIT)
// Maven Central as in the siblings: a release's `publishSigned` (`publishAllSigned` below) stages into
// target/sona-staging; scripts/publish-central.ps1 uploads the bundle with the owner's credentials. Nothing here runs
// without the owner (docs/release.md).
ThisBuild / pomIncludeRepository := { _ => false }
ThisBuild / publishMavenStyle    := true
ThisBuild / publishTo := {
  if (isSnapshot.value) Some("central-snapshots" at "https://central.sonatype.com/repository/maven-snapshots/")
  else localStaging.value
}
// Signing with the owner's GnuPG: GPG_COMMAND, else the Windows default installation, else gpg on the PATH.
Global / gpgCommand := {
  val windowsDefault = file("C:/Program Files/GnuPG/bin/gpg.exe")
  sys.env.get("GPG_COMMAND")
    .orElse(if (windowsDefault.exists()) Some(windowsDefault.getAbsolutePath) else None)
    .getOrElse("gpg")
}
ThisBuild / versionScheme := Some("early-semver")
ThisBuild / scalaVersion  := scalaV
ThisBuild / scalacOptions ++= Seq("-deprecation", "-feature", "-unchecked")

// 12.6: the published modules' JVM rows are compared with the release SCALA_EE_API_BASELINE names (MiMa's plug-in
// resolves it; `apiCheck` runs MiMa and TASTy-MiMa on it), as in the siblings. No release exists before 1.1. Only on the
// Scala version releases are built with: another compiler writes other generic signatures.
ThisBuild / mimaFailOnNoPrevious := false
lazy val apiBaselineSettings = Seq(
  mimaPreviousArtifacts := ApiCheck.releaseFor(scalaVersion.value).map(v => organization.value %% moduleName.value % v).toSet
)

lazy val munitV = "1.2.0"

// The JVM and Scala.js rows are published and tested (Node.js for Scala.js). The Scala Native rows are built, not
// published, and have no test sources (MUnit for Scala Native is not used by the family): the conformance program is
// linked, run and compared with the golden files (nativeLinkCheck), as in Scala EE Property (its Q-P14).
lazy val jvmSettings = Seq(
  libraryDependencies += "org.scalameta" %% "munit" % munitV % Test
)
lazy val jsSettings = Seq(
  libraryDependencies += "org.scalameta" %% "munit" % munitV % Test
)
lazy val nativeSettings = Seq(
  publish / skip                    := true,
  Test / unmanagedSourceDirectories := Nil
)

lazy val core = projectMatrix
  .in(file("core"))
  .withId("scalaEeMail")
  .settings(name := "scala-ee-mail")
  .jvmPlatform(scalaVersions = Seq(scalaV), settings = jvmSettings ++ apiBaselineSettings)
  .jsPlatform(scalaVersions = Seq(scalaV), settings = jsSettings)
  .nativePlatform(scalaVersions = Seq(scalaV), settings = nativeSettings)

lazy val smtp = projectMatrix
  .in(file("smtp"))
  .withId("scalaEeMailSmtp")
  .dependsOn(core)
  .settings(name := "scala-ee-mail-smtp")
  .jvmPlatform(scalaVersions = Seq(scalaV), settings = jvmSettings ++ apiBaselineSettings)
  .jsPlatform(scalaVersions = Seq(scalaV), settings = jsSettings)
  .nativePlatform(scalaVersions = Seq(scalaV), settings = nativeSettings)

lazy val testkit = projectMatrix
  .in(file("testkit"))
  .withId("scalaEeMailTestkit")
  .dependsOn(core, smtp)
  .settings(name := "scala-ee-mail-testkit")
  .jvmPlatform(scalaVersions = Seq(scalaV), settings = jvmSettings ++ apiBaselineSettings)
  .jsPlatform(scalaVersions = Seq(scalaV), settings = jsSettings)
  .nativePlatform(scalaVersions = Seq(scalaV), settings = nativeSettings)

// The conformance program (12.2) and the unit tests. On the JVM, the tests also compare the built-in SHA-256, HMAC and
// PBKDF2 with the JDK's (9.4) and run the client against the socket server with TLS.
lazy val tests = projectMatrix
  .in(file("tests"))
  .withId("scalaEeMailTests")
  .dependsOn(core, smtp, testkit)
  .settings(
    name                := "scala-ee-mail-tests",
    publish / skip      := true,
    Compile / mainClass := Some("com.anjunar.scalaee.mail.conformance.Main")
  )
  .jvmPlatform(
    scalaVersions = Seq(scalaV),
    settings = jvmSettings ++ Seq(
      libraryDependencies += "org.scalameta" %% "munit-scalacheck" % munitV % Test,
      Test / fork        := true,
      Test / javaOptions ++= Seq("-Xmx1g", "-Dstdout.encoding=UTF-8"),
      run / fork         := true
    )
  )
  .jsPlatform(
    scalaVersions = Seq(scalaV),
    settings = jsSettings ++ Seq(
      libraryDependencies += "org.scalameta" %% "munit-scalacheck" % munitV % Test,
      scalaJSUseMainModuleInitializer := true
    )
  )
  .nativePlatform(scalaVersions = Seq(scalaV), settings = nativeSettings)

// 12.3: Angus Mail 2.0.5, the implementation the application uses today (its features/mail/build.sbt), as the reference
// for reading, writing and submission. Test dependencies of this project only; nothing published depends on Jakarta.
lazy val angusV = "2.0.5"

lazy val reference = project
  .in(file("reference"))
  .dependsOn(core.jvm(scalaV), smtp.jvm(scalaV), testkit.jvm(scalaV))
  .settings(
    name           := "scala-ee-mail-reference",
    publish / skip := true,
    libraryDependencies ++= Seq(
      "org.eclipse.angus" % "angus-mail" % angusV,
      "org.scalameta"    %% "munit"      % munitV
    ),
    Compile / mainClass := Some("com.anjunar.scalaee.mail.reference.Main"),
    run / fork          := true,
    run / javaOptions ++= Seq("-Xmx1g", "-Dstdout.encoding=UTF-8")
  )

// 12.4: the pilot. The application's SmtpMailTransport twice: as it is (Jakarta Mail) and on scala-ee-mail, both against
// the test kit's socket server with TLS; the program compares what arrives and how failures are classified.
lazy val pilot = project
  .in(file("pilot"))
  .dependsOn(core.jvm(scalaV), smtp.jvm(scalaV), testkit.jvm(scalaV))
  .settings(
    name                := "scala-ee-mail-pilot",
    publish / skip      := true,
    libraryDependencies += "org.eclipse.angus" % "angus-mail" % angusV,
    Compile / mainClass := Some("com.anjunar.scalaee.mail.pilot.Main"),
    run / fork          := true,
    run / javaOptions ++= Seq("-Xmx1g", "-Dstdout.encoding=UTF-8")
  )

// 12.6: the program that runs MiMa and TASTy-MiMa for `apiCheck` (project/ApiCheck.scala), in its own JVM, copied from
// the siblings. TASTy-MiMa reads the TASTy of Scala 3.9 and 3.10 only with tasty-query 1.10.0, whose own TASTy needs
// Scala 3.10 to compile against, so the tool is built with 3.10.1. Not aggregated.
lazy val apiCheckTool = project
  .in(file("api-check/tool"))
  .settings(
    name           := "scala-ee-mail-api-check",
    scalaVersion   := "3.10.1",
    publish / skip := true,
    libraryDependencies ++= Seq(
      "com.typesafe"  %% "mima-core"   % "1.2.1",
      "ch.epfl.scala" %% "tasty-mima"  % "1.4.1",
      "ch.epfl.scala" %% "tasty-query" % "1.10.0"
    )
  )

// The API check's self-test: two versions of one fixture, incompatible in both the class files and the TASTy.
lazy val apiFixtureV1 = project.in(file("api-check/fixtures/v1")).settings(name := "api-fixture-v1", publish / skip := true)
lazy val apiFixtureV2 = project.in(file("api-check/fixtures/v2")).settings(name := "api-fixture-v2", publish / skip := true)

// ---------------------------------------------------------------------------------------------------------------------
// Checks

lazy val conformanceCheck  = taskKey[Unit]("12.2: the conformance program on the JVM, on Node.js (fastLinkJS, fullLinkJS) and as a native image, compared with tests/golden/.")
lazy val nativeLinkCheck   = taskKey[Unit]("12.2: the conformance program linked with Scala Native, run and compared with tests/golden/.")
lazy val referenceCheck    = taskKey[Unit]("12.3: reading, writing and submission against Angus Mail 2.0.5; report in target/m1/reference.txt.")
lazy val pilotCheck        = taskKey[Unit]("12.4: the pilot, its log compared with pilot/golden/.")
lazy val forbiddenApiCheck = taskKey[Unit]("12.5, 4.1, 4.2: the class files, sources and dependencies of the core, smtp and the testkit.")

// The published artifacts (docs/release.md): the core, smtp and the testkit, for the JVM and Scala.js.
lazy val publishedProjects = Seq(
  "scalaEeMail", "scalaEeMailJS", "scalaEeMailSmtp", "scalaEeMailSmtpJS", "scalaEeMailTestkit", "scalaEeMailTestkitJS"
)

lazy val root = project
  .in(file("."))
  .aggregate((core.projectRefs ++ smtp.projectRefs ++ testkit.projectRefs ++ tests.projectRefs :+ (reference: ProjectReference) :+ (pilot: ProjectReference))*)
  .settings(
    name           := "scala-ee-mail-root",
    publish / skip := true,
    addCommandAlias("publishAllLocal", publishedProjects.map(_ + "/publishLocal").mkString(";", ";", "")),
    addCommandAlias("publishAllSigned", publishedProjects.map(_ + "/publishSigned").mkString(";", ";", "")),
    conformanceCheck := Def.uncached {
      val conv    = fileConverter.value
      val jvmCp   = (tests.jvm(scalaV) / Runtime / fullClasspath).value.map(e => conv.toPath(e.data).toFile)
      val _       = (tests.js(scalaV) / Compile / fastLinkJS).value
      val fastDir = (tests.js(scalaV) / Compile / fastLinkJS / scalaJSLinkerOutputDirectory).value
      val _       = (tests.js(scalaV) / Compile / fullLinkJS).value
      val fullDir = (tests.js(scalaV) / Compile / fullLinkJS / scalaJSLinkerOutputDirectory).value
      Conformance.run(
        jvmCp,
        "com.anjunar.scalaee.mail.conformance.Main",
        Seq("js-fastLinkJS" -> fastDir / "main.js", "js-fullLinkJS" -> fullDir / "main.js"),
        sys.env.get("SCALA_EE_SKIP_NATIVE_IMAGE").isEmpty,
        (ThisBuild / baseDirectory).value / "tests" / "golden",
        (ThisBuild / baseDirectory).value / "target" / "m1" / "conformance",
        streams.value.log
      )
    },
    nativeLinkCheck := Def.uncached {
      val conv   = fileConverter.value
      val native = conv.toPath((tests.native(scalaV) / Compile / nativeLink).value).toFile
      Conformance.runNative(
        native,
        (ThisBuild / baseDirectory).value / "tests" / "golden",
        (ThisBuild / baseDirectory).value / "target" / "m1" / "native",
        streams.value.log,
        "Scala Native link check (docs/ARCHITECTURE.md 12.2): the conformance program linked with Scala Native, run, compared"
      )
    },
    referenceCheck := Def.uncached {
      val conv = fileConverter.value
      val cp   = (reference / Runtime / fullClasspath).value.map(e => conv.toPath(e.data).toFile)
      Conformance.run(
        cp,
        "com.anjunar.scalaee.mail.reference.Main",
        Nil,
        false,
        (ThisBuild / baseDirectory).value / "reference" / "golden",
        (ThisBuild / baseDirectory).value / "target" / "m1" / "reference",
        streams.value.log,
        "Reference check (docs/ARCHITECTURE.md 12.3): scala-ee-mail against Angus Mail 2.0.5, its log per scenario compared with the golden files"
      )
    },
    pilotCheck := Def.uncached {
      val conv = fileConverter.value
      val cp   = (pilot / Runtime / fullClasspath).value.map(e => conv.toPath(e.data).toFile)
      Conformance.run(
        cp,
        "com.anjunar.scalaee.mail.pilot.Main",
        Nil,
        false,
        (ThisBuild / baseDirectory).value / "pilot" / "golden",
        (ThisBuild / baseDirectory).value / "target" / "m1" / "pilot",
        streams.value.log,
        "Pilot check (docs/ARCHITECTURE.md 12.4): the application's SMTP transport on Jakarta Mail and on scala-ee-mail, compared"
      )
    },
    forbiddenApiCheck := Def.uncached {
      val _   = (core.jvm(scalaV) / Compile / compile).value
      val __  = (smtp.jvm(scalaV) / Compile / compile).value
      val ___ = (testkit.jvm(scalaV) / Compile / compile).value
      val ____ = (tests.jvm(scalaV) / Compile / compile).value
      val out = (ThisBuild / baseDirectory).value / "target" / "m1"
      val log = streams.value.log
      val fc  = fileConverter.value
      // The scanner's self-test: the conformance program prints, which the rules forbid.
      ForbiddenApiScan.run((tests.jvm(scalaV) / Compile / classDirectory).value, out / "forbidden-api-scan-selftest.txt", log,
        selfTest = true, subject = "the conformance program's class files", own = "com/anjunar/scalaee/mail/")
      // The core (4.1): the Scala library and the JDK's charsets only.
      ForbiddenApiScan.run((core.jvm(scalaV) / Compile / classDirectory).value, out / "forbidden-api-scan-core.txt", log,
        subject = "the core's class files (JVM row)")
      // smtp (4.2): the core's API; the JVM connector (smtp/src/main/scalajvm) may use sockets and TLS, nothing else
      // may: the connector's classes are scanned with java.net and javax.net allowed, every other class without.
      ForbiddenApiScan.run((smtp.jvm(scalaV) / Compile / classDirectory).value, out / "forbidden-api-scan-smtp.txt", log,
        subject = "smtp's class files (JVM row)", own = "com/anjunar/scalaee/mail/",
        socketClasses = Set("com/anjunar/scalaee/mail/smtp/jvm/"))
      ForbiddenApiScan.run((testkit.jvm(scalaV) / Compile / classDirectory).value, out / "forbidden-api-scan-testkit.txt", log,
        subject = "the testkit's class files (JVM row)", own = "com/anjunar/scalaee/mail/",
        socketClasses = Set("com/anjunar/scalaee/mail/testkit/jvm/"))
      def files(cp: Classpath): Seq[File] = cp.map(e => fc.toPath(e.data).toFile)
      val jvmDeps = files((core.jvm(scalaV) / Compile / dependencyClasspath).value) ++
        files((smtp.jvm(scalaV) / Compile / dependencyClasspath).value) ++ files((testkit.jvm(scalaV) / Compile / dependencyClasspath).value)
      val jsDeps = files((core.js(scalaV) / Compile / dependencyClasspath).value) ++
        files((smtp.js(scalaV) / Compile / dependencyClasspath).value) ++ files((testkit.js(scalaV) / Compile / dependencyClasspath).value)
      SourceScan.run(
        Seq("core", "smtp", "testkit").map(m => (ThisBuild / baseDirectory).value / m / "src" / "main"),
        jvmDeps.distinct,
        jsDeps.distinct,
        out / "source-and-dependency-scan.txt",
        log
      )
    },
    // 12.6: MiMa and TASTy-MiMa: the self-test, each published module against itself, against SCALA_EE_API_BASELINE.
    ApiCheck.apiCheck := Def.uncached {
      val conv = fileConverter.value
      val log  = streams.value.log
      def files(cp: Classpath): Seq[File] = cp.map(e => conv.toPath(e.data).toFile)
      val tool = files((apiCheckTool / Runtime / fullClasspath).value)
      val _    = (apiFixtureV1 / Compile / compile).value
      val __   = (apiFixtureV2 / Compile / compile).value
      val out  = (ThisBuild / baseDirectory).value / "target" / "m1" / "api"
      // What is not API (the internal packages, private[mail] members): api-check/exclusions.txt. The fixture is
      // compared without it, so that the self-test sees every difference.
      val notApi   = ApiCheck.exclusions((ThisBuild / baseDirectory).value / "api-check" / "exclusions.txt")
      val selfTest = ApiCheck.compare(tool, "fixture", (apiFixtureV1 / Compile / classDirectory).value,
        (apiFixtureV2 / Compile / classDirectory).value, files((apiFixtureV1 / Compile / dependencyClasspath).value), Nil, out, log)
      val modules = Seq(
        ("core", (core.jvm(scalaV) / Compile / compile).value, (core.jvm(scalaV) / Compile / classDirectory).value,
          files((core.jvm(scalaV) / Compile / dependencyClasspath).value), (core.jvm(scalaV) / mimaPreviousClassfiles).value.values.toSeq),
        ("smtp", (smtp.jvm(scalaV) / Compile / compile).value, (smtp.jvm(scalaV) / Compile / classDirectory).value,
          files((smtp.jvm(scalaV) / Compile / dependencyClasspath).value), (smtp.jvm(scalaV) / mimaPreviousClassfiles).value.values.toSeq),
        ("testkit", (testkit.jvm(scalaV) / Compile / compile).value, (testkit.jvm(scalaV) / Compile / classDirectory).value,
          files((testkit.jvm(scalaV) / Compile / dependencyClasspath).value), (testkit.jvm(scalaV) / mimaPreviousClassfiles).value.values.toSeq)
      )
      val same     = modules.map { case (n, _, dir, cp, _) => ApiCheck.compare(tool, s"$n-itself", dir, dir, cp, notApi, out, log) }
      val released = modules.flatMap { case (n, _, dir, cp, prev) =>
        prev.map(f => ApiCheck.compare(tool, s"$n-release", f, dir, cp, notApi, out, log))
      }
      ApiCheck.report(selfTest, same, released, notApi, scalaVersion.value, out, log)
    }
  )
