import sbt.librarymanagement.ModuleID
import sbt.librarymanagement.DependencyBuilders.Organization

object Dependencies {

  object Versions {
    val akka = "2.6.21"
    val scalaTest = "3.2.19" // 3.1+ moved style traits to org.scalatest.flatspec/funsuite/matchers packages
    val playJson = "2.10.8" // the version Play 2.9.12 brings

    // Guice 6.0.0: bundles ASM 9.5, which reads Java 21 class files (5.1.0's ASM 9.2 fails on them when building
    // error messages); same line Play 2.9 / play-mailer 9 bring in. Not 7.x: jakarta.inject only, Play 2.9 uses javax.
    val scalaGuice = "6.0.0" // built against Guice 6.0.0
    val googleGuice = "6.0.0"
    val guiceAssistedinject = "6.0.0"

    // JSON — 2.21.x is what Spark 4.3 is built against (2.21.2; jackson-module-scala needs a databind of its own minor
    // version), the latest patch; one version suite-wide since ada-server/ada-web put Spark, Play, Akka and elastic4s on
    // a single classpath. jackson-annotations has no patch versions since 2.20 ("2.21").
    val jackson = "2.21.9"
    val jacksonAnnotations = "2.21"

    // Netty (transitive via Spark) — the latest 4.2 release (Spark 4.3 is built against 4.2.13).
    val netty = "4.2.22.Final"

    // Logback — pinned to fix CVE-2023-6378/6481 (receiver DoS) and CVE-2024-12798/12801 (fixed in 1.5.13+).
    // 1.6.4 is the version Play 2.9.12's play-logback brings (1.5.34 downgraded it). Needs slf4j 2.0.x.
    val logback = "1.6.4"

    // commons-lang3 — pinned to fix CVE-2025-48924 (ClassUtils recursion → StackOverflowError DoS, fixed in 3.18.0).
    // elastic resolved 3.12.0 (vulnerable); ada-server/ada-web already pulled 3.20.0 transitively. Only StringEscapeUtils
    // is used in our code (deprecated since 3.6 but still present in 3.x). 3.20.0 is the highest already in play — no downgrade.
    val commonsLang3 = "3.20.0"

    // commons-io — pinned to fix CVE-2024-47554 (uncontrolled resource consumption, fixed in 2.14.0). core/build.sbt
    // declared a misleading 2.6 that actually resolved to 2.6 in core/ml-spark (vulnerable) and 2.16.1 elsewhere.
    // Only IOUtils.toInputStream(CharSequence, String) is used (ml-dl4j) — stable across all 2.x, no API break.
    // 2.22.0: the version Spark 4.3 brings (a lower pin would downgrade it).
    val commonsIo = "2.22.0"

    // ES
    // 9.1.1: the last elastic4s on Jackson 2 (9.3+ are on Jackson 3; there's no 9.2). Only its core and Java client
    // modules are used, so its Akka modules' Akka 2.7+ (BSL) doesn't matter. Works with 8.19 and 9.x servers
    val elastic4s = "9.1.1"

    // MONGO
    // reactivemongo-akkastream uses akka-stream 2.5.23
    val reactivemongo = "1.1.0-RC12"
    // uses play json 2.7.4 but we override to 2.8.2
//    val reactivemongoPlay = "1.1.0.play28-RC12"

    val reactivemongoPlay = "1.1.0.play29-RC12"

    // WS
    // JSON WS Streaming
    val akkaHttp = "10.2.10" // compatible with Akka 2.6.21

    // SPARK
    // 4.3.0: the first Spark that runs on JDK 27 (spark-unsafe without jdk.internal.ref.Cleaner), and with Hadoop 3.5.0
    // also on JDK 24+ (Hadoop 3.4.1's login called Subject.getSubject, which always throws there). Brings Netty 4.2 and
    // Jackson 2.21. Requires Scala 2.13.18 and JDK 17+.
    val spark = "4.3.0"
    val bnd = "0.7.3"

    // IGNITE
    // CVE-2024-52577 (RCE) fixed. ignite-indexing still brings H2 1.4.197: its CVEs need the H2 console or a JDBC URL,
    // neither of which is reachable here. No ignite-spring (Spring XML configs): Ignite is configured in code.
    val ignite = "2.17.0"

    // WS + ADA-SERVER
    val playWs = "2.2.18" // the version Play 2.9.12 uses (its shaded Netty: CVE fixes)
//    val playWs = "2.1.11" // compatible with Akka 2.6.21
    val breeze = "2.1.0"

    // PLAY
    val play = "2.9.12"
    val deadbolt = "2.9.0"
    val webjars = "2.9.1"

    // ADA-WEB
//    val playMongo = "1.1.0.play28-RC12"
    val playMongo = "1.1.0.play29-RC12"

//    val playMailer = "8.0.1"
    val playMailer = "9.0.1" // play 2.9.5, play-mailer-guice -> guice 6.0.0
//    val playPac4j = "11.1.0-PLAY2.8" //"10.0.2"
    val playPac4j = "12.0.1-PLAY2.9" //"10.0.2"
    val pac4jOidc = "6.3.3" // 6.3.3 has CVE-2026-29000 fix for pac4j-jwt (not directly on classpath, hygiene bump)

    val scalazCore = "7.2.36"
    val scalatestplusPlay = "6.0.2" // Play 2.9.x + scalatest 3.2.x

    // GraalVM
    val graalvm = "24.2.0"   // JDK 17
  }

  // The JVM options a process running Spark needs: Spark 4.3's own list (spark-launcher's JavaModuleOptions) without
  // -Dio.netty.handler.ssl.defaultEndpointVerificationAlgorithm=NONE, which turns off Netty's TLS host name
  // verification in the whole JVM (only Spark's own TLS, spark.ssl.*, could need it). IgnoreUnrecognizedVMOptions lets
  // Java 17 to 22 start with --sun-misc-unsafe-memory-access, an option of Java 23+. The build applies them to the
  // forked tests and runs and to ada-web's start script; `sbt adaWeb/run` (Play's dev mode runs in sbt's JVM) needs
  // them in SBT_OPTS.
  val sparkJvmOptions = Seq(
    "-XX:+IgnoreUnrecognizedVMOptions",
    "--add-modules=jdk.incubator.vector",
    "--add-opens=java.base/java.io=ALL-UNNAMED",
    "--add-opens=java.base/java.lang=ALL-UNNAMED",
    "--add-opens=java.base/java.lang.invoke=ALL-UNNAMED",
    "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
    "--add-opens=java.base/java.net=ALL-UNNAMED",
    "--add-opens=java.base/java.nio=ALL-UNNAMED",
    "--add-opens=java.base/java.util=ALL-UNNAMED",
    "--add-opens=java.base/java.util.concurrent=ALL-UNNAMED",
    "--add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED",
    "--add-opens=java.base/jdk.internal.ref=ALL-UNNAMED",
    "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
    "--add-opens=java.base/sun.nio.cs=ALL-UNNAMED",
    "--add-opens=java.base/sun.security.action=ALL-UNNAMED",
    "--add-opens=java.base/sun.util.calendar=ALL-UNNAMED",
    "--add-opens=java.security.jgss/sun.security.krb5=ALL-UNNAMED",
    "--enable-native-access=ALL-UNNAMED",
    "--sun-misc-unsafe-memory-access=allow",
    "-Dio.netty.allocator.type=pooled",
    "-Dio.netty.tryReflectionSetAccessible=true"
  )
}
