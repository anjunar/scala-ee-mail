import java.nio.charset.StandardCharsets.UTF_8

import scala.collection.mutable

import sbt.*
import sbt.util.Logger

// Copied from Scala EE JSON Mapper's project/SourceScan.scala for M1 (docs/ARCHITECTURE.md 12.5); changed: the subject,
// the socket packages of javax and the build's own modules among the dependencies.

/** The source and dependency scan of docs/ARCHITECTURE.md 12.5 for the published modules of scala-ee-mail (4.1, 4.2):
  *
  *   1. their sources mention no `java.lang.reflect`, no `jakarta.`, no `javax.` but `javax.net` and
  *      `javax.security.cert` (the JVM connector and the test kit's socket server, which the class-file scan confines
  *      to their packages) and no package of another module of the family (`com.anjunar.` outside
  *      `com.anjunar.scalaee.mail`);
  *   2. their resolved compile dependencies, on the JVM and on Scala.js, are the Scala library, on Scala.js Scala.js's
  *      own libraries, and the build's own modules: nothing else.
  */
object SourceScan {
  private val forbidden: Seq[(scala.util.matching.Regex, String)] = Seq(
    """java\.lang\.reflect""".r                             -> "java.lang.reflect",
    """\bjakarta\.""".r                                     -> "a Jakarta API",
    """\bjavax\.(?!net\.|security\.cert\.)""".r             -> "a javax API",
    """com\.anjunar\.(?!scalaee\.mail\b)[a-z]""".r          -> "another module of the family"
  )

  /** Artifacts every Scala 3 program has: the Scala library, and Scala.js's own libraries on Scala.js; and the build's
    * own modules (a class directory or a JAR named after them).
    */
  private val allowed: Seq[String] = Seq("scala-library", "scala3-library", "scalajs-library", "scalajs-scalalib",
    "scalajs-javalib", "scala3-library_sjs1", "scala-ee-mail")

  def run(sourceRoots: Seq[File], jvmDeps: Seq[File], jsDeps: Seq[File], report: File, log: Logger): Unit = {
    val text     = new StringBuilder
    var failures = 0
    text ++= "Source and dependency scan (docs/ARCHITECTURE.md 12.5, 4.1, 4.2) of scala-ee-mail, -smtp and -testkit\n"
    val sources = sourceRoots.flatMap(r => (r ** "*.scala").get()).sortBy(_.getPath)
    if (sources.isEmpty) sys.error(s"sourceScan: no sources under ${sourceRoots.mkString(", ")}")
    text ++= s"sources: ${sources.size} files under ${sourceRoots.map(r => r.getParentFile.getParentFile.getName + "/" + r.getParentFile.getName + "/" + r.getName).mkString(", ")}\n"
    for (f <- sources; (line, i) <- IO.readLines(f, UTF_8).zipWithIndex; (re, what) <- forbidden if re.findFirstIn(line).nonEmpty) {
      failures += 1
      text ++= s"VIOLATION: ${f.getName}:${i + 1}: $what: ${line.trim}\n"
    }
    def deps(label: String, files: Seq[File]): Unit = {
      text ++= s"$label compile dependencies: ${files.size}\n"
      for (f <- files.sortBy(_.getName)) {
        val own = f.isDirectory && f.getAbsolutePath.replace('\\', '/').contains("/scala-ee-mail/")
        val ok  = own || allowed.exists(a => f.getName.startsWith(a))
        text ++= s"  ${if (ok) "ok" else "VIOLATION"} ${if (own) "(this build) " else ""}${f.getName}\n"
        if (!ok) failures += 1
      }
    }
    deps("JVM", jvmDeps)
    deps("Scala.js", jsDeps)
    text ++= s"result: ${if (failures == 0) "PASS" else "FAIL"} ($failures violations)\n"
    IO.write(report, text.toString, UTF_8)
    text.toString.linesIterator.foreach(l => if (l.contains("VIOLATION")) log.error(l) else log.info(l))
    if (failures > 0) sys.error(s"forbiddenApiCheck: $failures violations; see $report")
  }
}
