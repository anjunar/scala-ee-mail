package com.anjunar.scalaee.mail.apicheck

import java.net.URI
import java.nio.file.{FileSystems, Path, Paths}

import scala.jdk.CollectionConverters.*

/** The API check of phase 5 (docs/ARCHITECTURE.md 21): MiMa (binary compatibility of the class files) and TASTy-MiMa
  * (compatibility of the TASTy, the Scala 3 API) between an old and a new classpath entry, as a program that the root
  * task `apiCheck` runs in its own JVM. Neither tool is built here: MiMa's library is `mima-core`, TASTy-MiMa's
  * `tasty-mima`, which has no sbt 2 plug-in; it runs with tasty-query 1.10.0, which reads the TASTy of Scala 3.9 and
  * 3.10 (spikes/tasty-mima, E-P42).
  *
  * Arguments: a label, the old entry, the new entry, then options (`--exclude=<regex>`, `--api=<regex>`,
  * `--private-package=<package>`, from `api-check/exclusions.txt`), then the classpath both are compiled against
  * (dependencies only; the JDK is added). Output: one header line per tool, `<tool> <label>: <n> problem(s), <m> excluded`, then one line per counted
  * problem, then one line per excluded problem, marked `(not API)`. A problem is excluded when its name (MiMa's
  * `matchName`, TASTy-MiMa's path; both printed) matches an `--exclude` and no `--api` rule: `--api` keeps the members
  * that public inline code compiles into its callers checked although their package is excluded (phase 5 review, F1).
  */
object ApiCheckMain:
  def main(args: Array[String]): Unit =
    args.toList match
      case label :: oldEntry :: newEntry :: rest =>
        val (options, classpath) = rest.partition(_.startsWith("--"))
        val excludes = options.collect { case o if o.startsWith("--exclude=") => o.stripPrefix("--exclude=").r }
        val apis     = options.collect { case o if o.startsWith("--api=") => o.stripPrefix("--api=").r }
        val privates = options.collect { case o if o.startsWith("--private-package=") => o.stripPrefix("--private-package=") }
        val shared   = classpath.filter(_.nonEmpty).map(Paths.get(_))
        def excluded(name: String): Boolean = excludes.exists(_.matches(name)) && !apis.exists(_.matches(name))
        mima(label, Paths.get(oldEntry), Paths.get(newEntry), shared, excluded)
        tastyMiMa(label, Paths.get(oldEntry), Paths.get(newEntry), shared, privates, excluded)
      case _ =>
        System.err.println("usage: ApiCheckMain <label> <old entry> <new entry> [--exclude=<regex>] [--api=<regex>] [--private-package=<p>] [<classpath entry> ...]")
        sys.exit(2)

  private def mima(label: String, oldEntry: Path, newEntry: Path, shared: List[Path], excluded: String => Boolean): Unit =
    val lib                = com.typesafe.tools.mima.lib.MiMaLib(shared.map(_.toFile))
    val all                = lib.collectProblems(oldEntry.toFile, newEntry.toFile, Nil)
    val (skipped, counted) = all.partition(p => p.matchName.exists(excluded))
    println(s"mima $label: ${counted.size} problem(s), ${skipped.size} excluded")
    def line(p: com.typesafe.tools.mima.core.Problem) =
      s"${p.getClass.getSimpleName}: ${p.matchName.getOrElse("(no name)")}: ${p.description("new")}"
    for p <- counted.map(line).sorted do println(s"  $p")
    for p <- skipped.map(line).sorted do println(s"  (not API) $p")

  private def tastyMiMa(label: String, oldEntry: Path, newEntry: Path, shared: List[Path], privates: List[String],
                        excluded: String => Boolean): Unit =
    // The JDK as java.base only: walking all of jrt:/modules fails on GraalVM's own modules (a MatchError in
    // tasty-query 1.10.0, E-P42); the checked code uses java.base only (22.4).
    val jdk    = FileSystems.getFileSystem(URI.create("jrt:/")).getPath("modules", "java.base")
    val cp     = jdk :: shared
    val config = tastymima.intf.Config().withMoreArtifactPrivatePackages(privates.asJava)
    val tool: tastymima.intf.TastyMiMa = tastymima.TastyMiMa(config)
    val all    = tool.analyze((cp :+ oldEntry).asJava, oldEntry, (cp :+ newEntry).asJava, newEntry).asScala.toList
    val (skipped, counted) = all.partition(p => excluded(p.getPathString))
    println(s"tasty-mima $label: ${counted.size} problem(s), ${skipped.size} excluded")
    def line(p: tastymima.intf.Problem) = s"${p.getKind}: ${p.getPathString}: ${p.getDescription}"
    for p <- counted.map(line).sorted do println(s"  $p")
    for p <- skipped.map(line).sorted do println(s"  (not API) $p")
