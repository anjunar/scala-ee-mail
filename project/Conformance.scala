// Copied from Scala EE JSON Mapper's project/Conformance.scala (itself from Scala EE Property, Prop. 22.2), unchanged but
// for this comment, the section references and the default titles: one program, its log per scenario compared with
// golden files on the JVM, on Node.js, as a native image built with --exact-reachability-metadata and no metadata file,
// and linked with Scala Native.
import java.nio.charset.StandardCharsets.UTF_8

import scala.collection.mutable
import scala.sys.process.*

import sbt.*
import sbt.util.Logger

/** The conformance check of docs/ARCHITECTURE.md 12.2: the conformance program prints one section per scenario (`=== <name>` followed by
  * its event log); every platform's section is compared with the golden file `tests/golden/<name>.log`, or with
  * `tests/golden/<name>.<platform>.log` where the scenario's behaviour is platform-dependent by design (its first line
  * is `[per-platform]`). `SCALA_EE_UPDATE_GOLDEN=1` writes missing golden files instead of failing (the first run; the files are then
  * reviewed by hand).
  */
object Conformance {

  private def exec(label: String, command: Seq[String], out: File, log: Logger): Seq[String] = {
    val stdout = new StringBuilder
    val stderr = new StringBuilder
    val t0     = System.nanoTime()
    val code   = Process(command).!(ProcessLogger(l => stdout ++= l ++= "\n", l => stderr ++= l ++= "\n"))
    val ms     = (System.nanoTime() - t0) / 1000000
    IO.write(out / s"$label.log", stdout.toString, UTF_8)
    IO.write(out / s"$label-stderr.txt", stderr.toString, UTF_8)
    log.info(s"[conformance] $label: exit $code, ${stdout.count(_ == '\n')} lines, $ms ms")
    if (code != 0) sys.error(s"conformance: $label exited with $code; see ${out / s"$label-stderr.txt"}")
    stdout.toString.linesIterator.toVector
  }

  /** Splits a log into its scenarios, in order. */
  private def sections(lines: Seq[String]): Seq[(String, Seq[String])] = {
    val out     = mutable.ArrayBuffer.empty[(String, Seq[String])]
    var name    = ""
    val current = mutable.ArrayBuffer.empty[String]
    for (l <- lines) {
      if (l.startsWith("=== ")) {
        if (name.nonEmpty) out += name -> current.toVector
        name = l.drop(4).trim
        current.clear()
      } else if (name.nonEmpty) current += l
    }
    if (name.nonEmpty) out += name -> current.toVector
    out.toVector
  }

  private def platformKey(label: String): String =
    if (label.startsWith("js")) "js" else label

  private val platformSuffixes = Seq(".jvm", ".js", ".native-image", ".scala-native")

  /** Compares one platform's log with the golden files; returns the summary lines and the number of differences. */
  private def compare(label: String, lines: Seq[String], golden: File, update: Boolean): (Seq[String], Int) = {
    val secs     = sections(lines)
    val summary  = mutable.ArrayBuffer.empty[String]
    var failures = 0
    val actualCounts = secs.groupMapReduce(_._1)(_ => 1)(_ + _)
    val expectedNames = (golden * "*.log").get().iterator.filter(_.isFile).map { file =>
      val stem = file.getName.stripSuffix(".log")
      platformSuffixes.find(stem.endsWith).fold(stem)(stem.stripSuffix)
    }.toSet
    if (secs.isEmpty) {
      failures += 1
      summary += s"$label: no scenarios printed"
    }
    for (name <- (expectedNames -- actualCounts.keySet).toVector.sorted) {
      failures += 1
      summary += s"$label: $name: missing scenario"
    }
    for (name <- actualCounts.keysIterator.filter(actualCounts(_) > 1).toVector.sorted) {
      failures += 1
      summary += s"$label: $name: printed ${actualCounts(name)} times"
    }
    val fails    = lines.count(_.contains("FAIL"))
    if (fails > 0) {
      failures += fails
      summary += s"$label: $fails lines contain FAIL (an expectation of the scenario was not met)"
    }
    for ((name, body) <- secs) {
      val specific = golden / s"$name.${platformKey(label)}.log"
      val common   = golden / s"$name.log"
      val perPlatform = body.headOption.contains("[per-platform]")
      val file     = if (perPlatform) specific else common
      if (!file.exists) {
        if (update) {
          IO.write(file, body.mkString("", "\n", "\n"), UTF_8)
          summary += s"$label: $name: golden file written (${file.getName})"
        } else {
          failures += 1
          summary += s"$label: $name: no golden file ${file.getName}"
        }
      } else {
        val expected = IO.readLines(file, UTF_8)
        if (expected != body) {
          failures += 1
          summary += s"$label: $name: differs from ${file.getName}"
          val n = math.max(expected.size, body.size)
          (0 until n).filter(i => expected.lift(i) != body.lift(i)).take(10).foreach { i =>
            summary += s"    line ${i + 1}: golden ${expected.lift(i).getOrElse("<none>")} | $label ${body.lift(i).getOrElse("<none>")}"
          }
        }
      }
    }
    val scenarios = secs.size
    val perPlatformCount = secs.count(_._2.headOption.contains("[per-platform]"))
    summary.prepend(s"$label: $scenarios scenarios ($perPlatformCount with per-platform golden files), ${lines.size} lines, ${if (failures == 0) "identical to the golden files" else s"$failures differences"}")
    (summary.toVector, failures)
  }

  /** The first line a tool prints about its version, on stdout or stderr (`java -version` uses stderr). */
  private def tool(command: Seq[String]): String = {
    val out = new StringBuilder
    try {
      Process(command).!(ProcessLogger(l => out ++= l ++= "\n", l => out ++= l ++= "\n"))
      out.toString.linesIterator.toVector.headOption.getOrElse("?").trim
    } catch { case _: Throwable => "?" }
  }

  def run(jvmClasspath: Seq[File], mainClass: String, js: Seq[(String, File)], nativeImage: Boolean, golden: File, out: File, log: Logger,
          title: String = "Conformance check (docs/ARCHITECTURE.md 12.2): one program, its log per scenario compared with the golden files"): Unit = {
    IO.createDirectory(out)
    val update  = sys.env.get("SCALA_EE_UPDATE_GOLDEN").exists(_.nonEmpty)
    val javaExe = file(sys.props("java.home")) / "bin" / "java"
    val cp      = jvmClasspath.map(_.getAbsolutePath).mkString(java.io.File.pathSeparator)
    val argFile = out / "jvm.args"
    // The program prints as UTF-8 on every platform; without it Windows writes its own code page, and the golden file of
    // the reference check once held the replacement characters of that.
    IO.write(argFile, Seq("-Dstdout.encoding=UTF-8", "-cp", cp, mainClass).map(a => "\"" + a.replace("\\", "\\\\") + "\"").mkString("\n"))
    val runs = mutable.ArrayBuffer.empty[(String, Seq[String])]
    runs += "jvm" -> exec("jvm", Seq(javaExe.getAbsolutePath, "@" + argFile.getAbsolutePath), out, log)
    for ((label, main) <- js) runs += label -> exec(label, Seq("node", main.getAbsolutePath), out, log)
    if (nativeImage) {
      val ni  = file(sys.props("java.home")) / "bin" / (if (scala.util.Properties.isWin) "native-image.cmd" else "native-image")
      val exe = out / "conformance-image"
      val niArgs = out / "native-image.args"
      IO.write(niArgs, Seq("--exact-reachability-metadata", "--no-fallback", "-cp", cp, mainClass, "-o", exe.getAbsolutePath)
        .map(a => "\"" + a.replace("\\", "\\\\") + "\"").mkString("\n"))
      val t0 = System.nanoTime()
      val buildOut = new StringBuilder
      val code = Process(Seq(ni.getAbsolutePath, "@" + niArgs.getAbsolutePath), out).!(ProcessLogger(l => buildOut ++= l ++= "\n", l => buildOut ++= l ++= "\n"))
      IO.write(out / "native-image-build.txt", buildOut.toString, UTF_8)
      log.info(s"[conformance] native-image build: exit $code, ${(System.nanoTime() - t0) / 1000000} ms")
      if (code != 0) sys.error(s"conformance: native-image failed; see ${out / "native-image-build.txt"}")
      val binary = if (scala.util.Properties.isWin) file(exe.getAbsolutePath + ".exe") else exe
      runs += "native-image" -> exec("native-image", Seq(binary.getAbsolutePath), out, log)
    }
    val summary  = mutable.ArrayBuffer.empty[String]
    summary += title
    val niVersion = if (nativeImage) s"; native-image: ${tool(Seq((file(sys.props("java.home")) / "bin" / (if (scala.util.Properties.isWin) "native-image.cmd" else "native-image")).getAbsolutePath, "--version"))}" else ""
    summary += s"java: ${tool(Seq(javaExe.getAbsolutePath, "-version")).replace("\"", "")}; node: ${tool(Seq("node", "--version"))}$niVersion"
    var failures = 0
    for ((label, lines) <- runs) {
      val (s, f) = compare(label, lines, golden, update)
      summary ++= s
      failures += f
    }
    val (jvmLabel, jvmLines) = runs.head
    val identical = runs.tail.collect { case (l, lines) if lines == jvmLines => l }
    summary += s"raw output identical to the JVM's: ${if (identical.isEmpty) "none" else identical.mkString(", ")} (the [per-platform] scenarios differ by design)"
    summary += (if (failures == 0) "result: PASS" else s"result: FAIL ($failures differences)")
    IO.write(out / "summary.txt", summary.mkString("", "\n", "\n"), UTF_8)
    summary.foreach(l => log.info("[conformance] " + l))
    if (failures > 0) sys.error(s"conformance check failed; see ${out / "summary.txt"}")
  }

  def runNative(executable: File, golden: File, out: File, log: Logger, title: String = "Scala Native link check (docs/ARCHITECTURE.md 12.2)"): Unit = {
    IO.createDirectory(out)
    val lines    = exec("scala-native", Seq(executable.getAbsolutePath), out, log)
    val (s, f)   = compare("scala-native", lines, golden, sys.env.get("SCALA_EE_UPDATE_GOLDEN").exists(_.nonEmpty))
    val summary  = Seq(s"$title: ${executable.getName} linked with nativeLink and run") ++ s ++
      Seq(if (f == 0) "result: PASS" else s"result: FAIL ($f differences)")
    IO.write(out / "summary-scala-native.txt", summary.mkString("", "\n", "\n"), UTF_8)
    summary.foreach(l => log.info("[native] " + l))
    if (f > 0) sys.error(s"native link check failed; see ${out / "summary-scala-native.txt"}")
  }
}
