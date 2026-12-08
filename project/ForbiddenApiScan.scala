import java.io.File
import java.nio.file.Files

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import sbt.IO
import sbt.util.Logger

// Copied from Scala EE JSON Mapper's project/ForbiddenApiScan.scala (itself from Scala EE Property, Prop. 22.4) for M1
// of docs/ARCHITECTURE.md 12.5; changed: the subject (`own`), java.io's in-memory buffer, the socket classes and the
// section references.

/** The forbidden-API scan of docs/ARCHITECTURE.md 12.5 and 4.2 over the class files of the core, smtp and the testkit,
  * after Scala EE Reflection's scanner (Refl. 13.5): they depend on the Scala library and the JDK's charsets only (4.1).
  * Reads class constants, field and method references, name-and-type and method-type descriptors, the descriptors of
  * the class's own members, monitorenter/monitorexit, synchronized methods and volatile fields. The classes of the JVM
  * connector and of the test kit's socket server (`socketClasses`) may in addition use sockets, TLS, java.io's streams,
  * java.security's digests and key stores, java.util.concurrent's executors, threads and monitors (4.2).
  */
object ForbiddenApiScan {

  /** Forbidden classes or packages (internal names; a trailing '/' denotes a package prefix). */
  private val forbiddenClasses: Seq[(String, String)] = Seq(
    "java/lang/reflect/"                 -> "java.lang.reflect",
    "java/lang/ref/"                     -> "java.lang.ref: weak references",
    "java/lang/invoke/VarHandle"         -> "VarHandle: atomics or lazy val",
    "java/util/ServiceLoader"            -> "ServiceLoader",
    "java/util/concurrent/locks/"        -> "locks",
    "java/util/concurrent/atomic/"       -> "atomics",
    "sun/misc/Unsafe"                    -> "Unsafe",
    "jdk/internal/"                      -> "JDK internals",
    "java/nio/file/"                     -> "file access",
    "java/nio/channels/"                 -> "I/O",
    "java/net/"                          -> "network or class-path access",
    "java/util/jar/"                     -> "class-path scanning",
    "java/util/zip/"                     -> "class-path scanning",
    "java/lang/module/"                  -> "module scanning",
    "scala/runtime/LazyVals"             -> "lazy val",
    "scala/reflect/Selectable"           -> "structural selection uses java.lang.reflect",
    "scala/Enumeration"                  -> "scala.Enumeration uses java.lang.reflect",
    "scala/Console"                      -> "I/O",
    "scala/io/"                          -> "I/O",
    "scala/sys/process/"                 -> "processes",
    "scala/scalajs/"                     -> "scala.scalajs in shared code",
    "com/anjunar/"                       -> "scala-ee-mail depends on no other module of the family (4.1, 4.2)",
    "jakarta/"                           -> "no Jakarta API (4.2)",
    "javax/"                             -> "no javax API (4.2)"
  )

  /** java.io: the marker interface the compiler emits for serializable lambdas and objects, and the in-memory byte
    * buffer, which reads and writes no file and no socket.
    */
  private val allowedJavaIo = Set("java/io/Serializable", "java/io/ByteArrayOutputStream", "java/io/OutputStream")

  /** What the socket classes may use besides (4.2): sockets and TLS, java.io's streams, digests and key stores,
    * executors; threads are allowed below.
    */
  private val socketPrefixes = Seq("java/net/", "javax/net/", "java/io/", "java/security/", "javax/security/cert/",
    "java/util/concurrent/")

  /** java.lang.invoke: only what the compiler emits for lambdas and string concatenation. `MethodHandles` itself
    * appears as the outer class of `MethodHandles$Lookup` in the `InnerClasses` attribute of every class with an
    * `invokedynamic`; a member reference to it (`MethodHandles.lookup()`) is still a violation.
    */
  private val allowedInvoke = Set(
    "java/lang/invoke/LambdaMetafactory", "java/lang/invoke/LambdaMetafactory.metafactory",
    "java/lang/invoke/LambdaMetafactory.altMetafactory", "java/lang/invoke/StringConcatFactory",
    "java/lang/invoke/StringConcatFactory.makeConcatWithConstants", "java/lang/invoke/MethodHandles$Lookup",
    "java/lang/invoke/MethodHandle", "java/lang/invoke/MethodType", "java/lang/invoke/CallSite",
    "java/lang/invoke/SerializedLambda", "java/lang/invoke/MethodHandles"
  )

  /** Forbidden members of otherwise allowed classes. */
  private val forbiddenMembers: Seq[(String, Set[String], String)] = Seq(
    ("java/lang/Class", Set("forName", "getMethods", "getMethod", "getDeclaredMethods", "getDeclaredMethod", "getFields",
      "getField", "getDeclaredFields", "getDeclaredField", "getConstructors", "getConstructor", "getDeclaredConstructors",
      "getDeclaredConstructor", "newInstance", "getResource", "getResourceAsStream", "getClassLoader"),
      "introspection, class loading by name or resources "),
    ("java/lang/ClassLoader", Set("*"), "class loading "),
    ("java/lang/System", Set("out", "err", "in", "getenv", "getProperty", "getProperties", "load", "loadLibrary", "exit"),
      "I/O or environment access"),
    ("java/lang/Runtime", Set("*"), "process environment"),
    ("scala/Predef$", Set("println", "print", "printf", "readLine"), "console I/O"),
    ("java/lang/Thread", Set("sleep", "start", "join", "interrupt", "onSpinWait"), "threads and blocking")
  )

  private final case class Finding(cls: String, reference: String, reason: String)

  /** Scans `classDirectory`. As a self-test (`selfTest`), the directory is one that must contain violations (the test
    * program, which starts threads): the scan fails if it finds none, so that a scanner that silently checks nothing
    * is noticed. `exempt` lifts entries of the forbidden list; `extra` adds entries, checked even inside an exempted
    * prefix (the resolution engine may use Reflection's API, not its SPI or internals). `restricted` forbids a prefix
    * except below the listed prefixes (the JavaFX bridge: `javafx/` except javafx.beans, javafx.collections and
    * javafx.util). `allowed` names exact references that are never violations (the JavaFX bridge: the members of the
    * core's internal `Context` that the public inline `Property.batch` compiles into its callers).
    */
  def run(classDirectory: File, reportFile: File, log: Logger, selfTest: Boolean = false,
          subject: String = "the core's class files (JVM row)", own: String = "com/anjunar/scalaee/mail/", exempt: Set[String] = Set.empty,
          extra: Seq[(String, String)] = Nil, restricted: Seq[(String, Seq[String], String)] = Nil,
          allowed: Set[String] = Set.empty, socketClasses: Set[String] = Set.empty): Int = {
    val files =
      if (!classDirectory.isDirectory) Nil
      else {
        val stream = Files.walk(classDirectory.toPath)
        try stream.iterator().asScala.filter(_.toString.endsWith(".class")).map(_.toFile).toList.sortBy(_.getPath)
        finally stream.close()
      }
    if (files.isEmpty) sys.error(s"forbiddenApiCheck: no class files in $classDirectory")
    val findings  = mutable.ArrayBuffer.empty[Finding]
    var refCount  = 0
    var indy      = 0
    val packages  = mutable.TreeMap.empty[String, Int]
    val referenced = mutable.TreeSet.empty[String]
    for (f <- files) {
      val read = ClassFileScan.read(Files.readAllBytes(f.toPath))
      val name = read.className()
      packages(name.take(name.lastIndexOf('/'))) = packages.getOrElse(name.take(name.lastIndexOf('/')), 0) + 1
      val refs = read.references().asScala.toSeq.distinct
      refCount += refs.size
      indy += read.invokeDynamicCount()
      val socket = socketClasses.exists(name.startsWith)
      for (r <- refs) {
        val owner = elementClass(r.takeWhile(_ != '.'))
        if (owner.nonEmpty && !owner.startsWith(own)) referenced += owner.take(math.max(owner.lastIndexOf('/'), 0))
        val socketUse = socket && (socketPrefixes.exists(owner.startsWith) || owner == "java/lang/Thread" || owner.startsWith("java/lang/Thread$")) &&
          !owner.startsWith("java/util/concurrent/locks/") && !owner.startsWith("java/util/concurrent/atomic/")
        if (!allowed.contains(r) && !socketUse && !owner.startsWith(own)) for (reason <- check(r, exempt, extra, restricted)) findings += Finding(name, r, reason)
      }
      if (!socket) for (c <- read.constructs().asScala) findings += Finding(name, c, "monitors and volatile fields: values are immutable, a session belongs to one caller")
    }
    val text = new StringBuilder
    text.append(
      if (selfTest) "Forbidden-API scanner self-test: the conformance program's class files, which must contain violations\n"
      else s"Forbidden-API scan (docs/ARCHITECTURE.md 12.5, 4.2) of $subject\n"
    )
    if (socketClasses.nonEmpty) text.append(s"socket classes (sockets, TLS, streams, digests, executors, threads, monitors): ${socketClasses.toSeq.sorted.mkString(", ")}\n")
    if (exempt.nonEmpty) text.append(s"exempt for these class files: ${exempt.toSeq.sorted.mkString(", ")}\n")
    if (extra.nonEmpty) text.append(s"forbidden in addition: ${extra.map(_._1).mkString(", ")}\n")
    restricted.foreach { case (p, ok, _) => text.append(s"forbidden: $p except ${ok.mkString(", ")}\n") }
    if (allowed.nonEmpty) text.append(s"allowed references: ${allowed.toSeq.sorted.mkString(", ")}\n")
    text.append(s"directory: ${classDirectory.getName}; ${files.size} class files, $refCount references checked, $indy invokedynamic constants\n")
    packages.foreach { case (p, n) => text.append(s"  package $p: $n class files\n") }
    text.append(s"packages referenced outside the own package: ${referenced.mkString(", ")}\n")
    findings.foreach(f => text.append(s"VIOLATION: ${f.cls} -> ${f.reference}: ${f.reason}\n"))
    val pass = if (selfTest) findings.nonEmpty else findings.isEmpty
    text.append(s"result: ${if (pass) "PASS" else "FAIL"} (${findings.size} violations${if (selfTest) "; at least one expected" else ""})\n")
    IO.write(reportFile, text.toString)
    text.toString.linesIterator.foreach(l => if (l.startsWith("VIOLATION") && !selfTest) log.error(l) else log.info(l))
    if (!pass) sys.error(s"forbiddenApiCheck failed: ${findings.size} violations; see $reportFile")
    findings.size
  }

  /** The element class of an array class constant (`[Ljava/lang/reflect/Method;` is `java/lang/reflect/Method`), so that
    * a forbidden class that appears only as an array type is found too; other names unchanged.
    */
  private def elementClass(name: String): String = {
    val e = name.dropWhile(_ == '[')
    if (e.length < name.length && e.startsWith("L") && e.endsWith(";")) e.substring(1, e.length - 1) else if (e.length < name.length) "" else name
  }

  private def check(reference: String, exempt: Set[String], extra: Seq[(String, String)],
                    restricted: Seq[(String, Seq[String], String)]): Seq[String] = {
    val raw    = reference.takeWhile(_ != '.')
    val owner  = elementClass(raw)
    val member = if (reference.contains('.')) reference.drop(raw.length + 1) else ""
    val byClass = (forbiddenClasses ++ extra).collect {
      case (p, reason) if !exempt.contains(p) && ((p.endsWith("/") && owner.startsWith(p)) || owner == p || owner.startsWith(p + "$")) => reason
    }
    val io =
      if (owner.startsWith("java/io/") && !allowedJavaIo.contains(owner)) Seq("java.io: I/O") else Nil
    val invoke =
      if (owner.startsWith("java/lang/invoke/") && !allowedInvoke.contains(reference) && !allowedInvoke.contains(owner))
        Seq("java.lang.invoke beyond what the compiler emits for lambdas and string concatenation")
      else if ((owner == "java/lang/invoke/MethodHandles$Lookup" || owner == "java/lang/invoke/MethodHandles") && member.nonEmpty)
        Seq("a method-handle lookup through MethodHandles")
      else Nil
    val byMember = forbiddenMembers.collect {
      case (o, names, reason) if o == owner && member.nonEmpty && (names.contains(member) || names.contains("*")) => reason
    }
    val byRestriction = restricted.collect {
      case (p, ok, reason) if owner.startsWith(p) && !ok.exists(owner.startsWith) => reason
    }
    byClass ++ io ++ invoke ++ byMember ++ byRestriction
  }
}
