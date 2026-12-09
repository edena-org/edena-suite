name := "edena-suite"

organization in ThisBuild := "org.edena"
scalaVersion in ThisBuild := "2.13.18" // Play 2.9.12 and Play WS 2.2.18 are built with 2.13.18 (Spark 4.3 needs 2.13.18)
version in ThisBuild := "1.3.0"
isSnapshot in ThisBuild := true

// the root project only aggregates the modules: nothing to publish (its empty jar went into the 1.2.0 bundle)
publish / skip := true

// Java sources (ada-server, scripting, ignite) compile to Java 17 bytecode whatever JDK runs the build, so the
// published jars keep working on JDK 17 and older bytecode readers (e.g. ASM inside libraries) can parse them
javacOptions in ThisBuild ++= Seq("--release", "17")

// Dependency override groups
val akkaLibs = Seq(
  "com.typesafe.akka" %% "akka-actor"                 % Dependencies.Versions.akka,
  "com.typesafe.akka" %% "akka-stream"                % Dependencies.Versions.akka,
  "com.typesafe.akka" %% "akka-actor-typed"           % Dependencies.Versions.akka,
  "com.typesafe.akka" %% "akka-slf4j"                 % Dependencies.Versions.akka,
  "com.typesafe.akka" %% "akka-serialization-jackson" % Dependencies.Versions.akka,
  "com.typesafe.akka" %% "akka-protobuf-v3"           % Dependencies.Versions.akka,
  "com.typesafe.akka" %% "akka-coordination"          % Dependencies.Versions.akka,
  "com.typesafe.akka" %% "akka-discovery"             % Dependencies.Versions.akka
)

val akkaCoreLibs = Seq(
  "com.typesafe.akka" %% "akka-actor"  % Dependencies.Versions.akka,
  "com.typesafe.akka" %% "akka-stream" % Dependencies.Versions.akka
)

val jacksonLibs = Seq(
  "com.fasterxml.jackson.core"       % "jackson-core"                   % Dependencies.Versions.jackson,
  "com.fasterxml.jackson.core"       % "jackson-databind"               % Dependencies.Versions.jackson,
  "com.fasterxml.jackson.core"       % "jackson-annotations"            % Dependencies.Versions.jacksonAnnotations,
  "com.fasterxml.jackson.datatype"   % "jackson-datatype-jdk8"          % Dependencies.Versions.jackson,
  "com.fasterxml.jackson.datatype"   % "jackson-datatype-jsr310"        % Dependencies.Versions.jackson,
  "com.fasterxml.jackson.datatype"   % "jackson-datatype-joda"          % Dependencies.Versions.jackson,
  "com.fasterxml.jackson.datatype"   % "jackson-datatype-guava"         % Dependencies.Versions.jackson,
  "com.fasterxml.jackson.dataformat" % "jackson-dataformat-xml"         % Dependencies.Versions.jackson,
  "com.fasterxml.jackson.dataformat" % "jackson-dataformat-yaml"        % Dependencies.Versions.jackson,
  "com.fasterxml.jackson.dataformat" % "jackson-dataformat-cbor"        % Dependencies.Versions.jackson,
  "com.fasterxml.jackson.module"     %% "jackson-module-scala"          % Dependencies.Versions.jackson,
  "com.fasterxml.jackson.module"     % "jackson-module-parameter-names" % Dependencies.Versions.jackson,
  "com.fasterxml.jackson.module"     % "jackson-module-paranamer"       % Dependencies.Versions.jackson
)

val playJsonLibs = Seq(
  "com.typesafe.play" %% "play-json" % Dependencies.Versions.playJson
)

val akkaHttpLibs = Seq(
  "com.typesafe.akka" %% "akka-http"      % Dependencies.Versions.akkaHttp,
  "com.typesafe.akka" %% "akka-http-core" % Dependencies.Versions.akkaHttp,
  "com.typesafe.akka" %% "akka-parsing"   % Dependencies.Versions.akkaHttp
)

val playWsLibs = Seq(
  "com.typesafe.play" %% "play-ws-standalone"      % Dependencies.Versions.playWs,
  "com.typesafe.play" %% "play-ahc-ws-standalone"  % Dependencies.Versions.playWs,
  "com.typesafe.play" %% "play-ws-standalone-json" % Dependencies.Versions.playWs
)

val playLibs = Seq(
  "com.typesafe.play" %% "play-akka-http-server" % Dependencies.Versions.play,
  "com.typesafe.play" %% "play-cache"            % Dependencies.Versions.play,
  "com.typesafe.play" %% "play-ehcache"          % Dependencies.Versions.play,
  "com.typesafe.play" %  "play-exceptions"       % Dependencies.Versions.play,
  "com.typesafe.play" %% "play-guice"            % Dependencies.Versions.play,
  "com.typesafe.play" %% "play-logback"          % Dependencies.Versions.play,
  "com.typesafe.play" %% "play-server"           % Dependencies.Versions.play,
  "com.typesafe.play" %% "play-test"             % Dependencies.Versions.play,
//  "com.typesafe.play" %% "filters-helpers"       % Dependencies.Versions.play,
  "com.typesafe.play" %% "play-netty-server"     % Dependencies.Versions.play
)

val nettyLibs = Seq(
  "netty-all", "netty-buffer", "netty-codec", "netty-codec-base", "netty-codec-compression", "netty-codec-dns", "netty-codec-http",
  "netty-codec-http2", "netty-codec-socks", "netty-common",
  "netty-handler", "netty-handler-proxy", "netty-resolver", "netty-resolver-dns",
  "netty-transport", "netty-transport-classes-epoll",
  "netty-transport-classes-kqueue", "netty-transport-native-epoll",
  "netty-transport-native-kqueue", "netty-transport-native-unix-common"
).map(m => "io.netty" % m % Dependencies.Versions.netty)

val logbackLibs = Seq(
  "logback-classic", "logback-core"
).map(m => "ch.qos.logback" % m % Dependencies.Versions.logback)

val commonsLang3Libs = Seq(
  "org.apache.commons" % "commons-lang3" % Dependencies.Versions.commonsLang3
)

val commonsIoLibs = Seq(
  "commons-io" % "commons-io" % Dependencies.Versions.commonsIo
)

// Pins that a downstream build gets too. dependencyOverrides (above and below) aren't published, in the POMs or
// ivy.xml, so they hold for this build only. A downstream build takes the highest version requested, so a module
// declares the pinned libraries that its dependencies bring at other versions: a pin above theirs wins as is (Netty,
// Jackson above play-json's 2.14, elastic4s' 2.20 and pac4j's 2.19), a pin below would need the higher requests
// excluded (exclusions are published). Only declare libraries that are already on the
// module's classpath. How to check what a downstream build gets: CLAUDE.md (Module Dependencies).
def jacksonDeps(names: String*): Seq[ModuleID] = {
  val deps = jacksonLibs.filter(m => names.contains(m.name))
  require(deps.size == names.size, s"Unknown Jackson modules in ${names.mkString(", ")}")
  deps
}

// the Jackson modules play-json brings (at 2.14)
val jacksonPlayJsonDeps = jacksonDeps(
  "jackson-core", "jackson-databind", "jackson-annotations", "jackson-datatype-jdk8", "jackson-datatype-jsr310"
)

// the Netty modules Spark brings (at 4.2.13): the native transports as Spark declares them, and netty-all with Spark's
// exclusions (as a direct dependency, netty-all brings its optional modules too)
val nettyAllExclusions = Seq(
  "netty-codec-haproxy", "netty-codec-memcache", "netty-codec-mqtt", "netty-codec-redis", "netty-codec-smtp",
  "netty-codec-stomp", "netty-codec-xml", "netty-codec-http3", "netty-codec-marshalling", "netty-codec-classes-quic",
  "netty-codec-native-quic", "netty-codec-protobuf", "netty-resolver-dns-classes-macos", "netty-resolver-dns-native-macos",
  "netty-transport-rxtx", "netty-transport-sctp", "netty-transport-udt", "netty-transport-classes-io_uring",
  "netty-transport-native-io_uring", "netty-handler-ssl-ocsp"
).map(ExclusionRule("io.netty", _)) :+ ExclusionRule("org.jctools", "jctools-core")

val nettyDeps = Seq(
  "netty-buffer", "netty-codec-base", "netty-codec-compression", "netty-codec-dns", "netty-codec-http", "netty-codec-http2", "netty-codec-socks",
  "netty-common", "netty-handler", "netty-handler-proxy", "netty-resolver", "netty-resolver-dns", "netty-transport",
  "netty-transport-classes-epoll", "netty-transport-classes-kqueue", "netty-transport-native-unix-common"
).map(m => "io.netty" % m % Dependencies.Versions.netty) ++
  // 4.2's netty-codec depends on netty-codec-protobuf and -marshalling, which Spark excludes (as from netty-all)
  Seq(("io.netty" % "netty-codec" % Dependencies.Versions.netty).excludeAll(
    ExclusionRule("io.netty", "netty-codec-protobuf"), ExclusionRule("io.netty", "netty-codec-marshalling")
  )) ++
  Seq("linux-x86_64", "linux-aarch_64").map(c => "io.netty" % "netty-transport-native-epoll" % Dependencies.Versions.netty classifier c) ++
  Seq("osx-x86_64", "osx-aarch_64").map(c => "io.netty" % "netty-transport-native-kqueue" % Dependencies.Versions.netty classifier c) :+
  ("io.netty" % "netty-all" % Dependencies.Versions.netty).excludeAll(nettyAllExclusions: _*)

lazy val core = (project in file("core"))
  .settings(
    aggregate in test := false,
    aggregate in testOnly := false,
    dependencyOverrides ++= akkaCoreLibs
  )

lazy val json = (project in file("json"))
  .dependsOn(core)
  .aggregate(core)
  .settings(
    aggregate in test := false,
    aggregate in testOnly := false,
    libraryDependencies ++= jacksonPlayJsonDeps,
    dependencyOverrides ++= akkaCoreLibs ++ jacksonLibs ++ playJsonLibs
  )

lazy val storeJson = (project in file("store-json"))
  .dependsOn(json)
  .aggregate(json)
  .settings(
    aggregate in test := false,
    aggregate in testOnly := false,
    dependencyOverrides ++= jacksonLibs ++ playJsonLibs
  )

lazy val elastic = (project in file("elastic"))
  .dependsOn(core)
  .aggregate(core)
  .settings(
    aggregate in test := false,
    aggregate in testOnly := false,
    libraryDependencies ++= jacksonDeps("jackson-core", "jackson-databind", "jackson-annotations", "jackson-module-scala"),
    dependencyOverrides ++= akkaCoreLibs ++ jacksonLibs ++ playJsonLibs
  )

lazy val elasticJson = (project in file("elastic-json"))
  .dependsOn(storeJson, elastic, elastic % "test->test")
  .aggregate(storeJson, elastic)
  .settings(
    aggregate in test := false,
    aggregate in testOnly := false,
    dependencyOverrides ++= jacksonLibs ++ playJsonLibs
  )

lazy val mongo = (project in file("mongo"))
  .dependsOn(storeJson)
  .aggregate(storeJson)
  .settings(
    aggregate in test := false,
    aggregate in testOnly := false,
    dependencyOverrides ++= akkaCoreLibs ++ jacksonLibs ++ playJsonLibs
  )

lazy val ignite = (project in file("ignite"))
  .dependsOn(json)
  .aggregate(json)
  .settings(
      aggregate in test := false,
      aggregate in testOnly := false,
      dependencyOverrides ++= jacksonLibs
  )

lazy val scripting = (project in file("scripting"))
  .dependsOn(json)
  .aggregate(json)
  .settings(
    aggregate in test := false,
    aggregate in testOnly := false,
    dependencyOverrides ++= jacksonLibs ++ playJsonLibs
  )

lazy val kafka = (project in file("kafka"))
  .dependsOn(json)
  .aggregate(json)
  .settings(
    aggregate in test := false,
    aggregate in testOnly := false,
    libraryDependencies ++= jacksonDeps("jackson-datatype-guava", "jackson-datatype-joda", "jackson-module-parameter-names"),
    dependencyOverrides ++= jacksonLibs ++ playJsonLibs
  )

lazy val mlSpark = (project in file("ml-spark"))
  .dependsOn(core)
  .aggregate(core)
  .settings(
    aggregate in test := false,
    aggregate in testOnly := false,
    libraryDependencies ++= nettyDeps ++ jacksonDeps(
      "jackson-core", "jackson-databind", "jackson-annotations", "jackson-datatype-jsr310", "jackson-module-scala",
      "jackson-dataformat-yaml" // Spark 4.3's spark-sql and spark-catalyst bring it
    ),
    dependencyOverrides ++= jacksonLibs,
    Test / javaOptions ++= Dependencies.sparkJvmOptions,
    run / fork := true, // the examples (sbt "mlSpark/runMain examples.SimpleClassification") with Spark's options
    run / javaOptions ++= Dependencies.sparkJvmOptions
  )

lazy val mlDl4j = (project in file("ml-dl4j"))
  .dependsOn(core)
  .aggregate(core)
  .settings(
    aggregate in test := false,
    aggregate in testOnly := false,
    dependencyOverrides ++= akkaCoreLibs ++ jacksonLibs
  )

lazy val ws = (project in file("ws"))
  .dependsOn(core)
  .aggregate(core)
  .settings(
    aggregate in test := false,
    aggregate in testOnly := false,
    libraryDependencies ++= jacksonPlayJsonDeps,
    dependencyOverrides ++= akkaCoreLibs ++ jacksonLibs ++ akkaHttpLibs ++ playWsLibs
  )

lazy val play = (project in file("play"))
  .enablePlugins(PlayScala)
  .dependsOn(json)
  .aggregate(json)
  .settings(
    aggregate in test := false,
    aggregate in testOnly := false,
    libraryDependencies ++= jacksonDeps("jackson-dataformat-cbor", "jackson-module-parameter-names", "jackson-module-scala"),
    dependencyOverrides ++= jacksonLibs ++ playJsonLibs ++ playLibs
  )

lazy val elasticUtil = (project in file("elastic-util"))
  .dependsOn(ws)
  .aggregate(ws)
  .settings(
    aggregate in test := false,
    aggregate in testOnly := false,
    dependencyOverrides ++= akkaCoreLibs ++ jacksonLibs ++ akkaHttpLibs ++ playWsLibs
  )

lazy val adaServer = (project in file("ada-server"))
  .dependsOn(elasticJson, mongo, ignite, mlSpark)
  .aggregate(elasticJson, mongo, ignite, mlSpark)
  .settings(
    aggregate in test := false,
    aggregate in testOnly := false,
    dependencyOverrides ++= akkaLibs ++ jacksonLibs ++ playJsonLibs ++ playWsLibs,
    Test / javaOptions ++= Dependencies.sparkJvmOptions
  )

lazy val adaWeb = (project in file("ada-web"))
  .enablePlugins(PlayScala, SbtWeb)
  .dependsOn(play, adaServer, scripting)
  .aggregate(play, adaServer, ws, elasticUtil, mlDl4j, scripting, kafka)
  .settings(
    // define the extra artifact with classifier "web-assets"
    Assets / packageBin / artifact :=
      (Assets / packageBin / artifact).value
        .withName(moduleName.value)      // keep artifactId = ada-web_2.13 needed for publishM2
        .withType("jar")
        .withExtension("jar")
        .withClassifier(Some("web-assets")),

    // bind that artifact to the task that produces it so it gets published (Maven + Ivy)
    addArtifact(Assets / packageBin / artifact, Assets / packageBin),
    aggregate in test := false,
    aggregate in testOnly := false,
    // Required by EnvDecryptor to rewrite encrypted `enc:v1:` env vars in place (reflective access
    // to the process-environment map on JDK 17+). For dev `sbt adaWeb/run` also pass it via
    // SBT_OPTS/.jvmopts; production start scripts should include it (e.g. -J--add-opens=...).
    javaOptions += "--add-opens=java.base/java.util=ALL-UNNAMED",
    javaOptions ++= Dependencies.sparkJvmOptions,
    // the start script of `stage` / `dist` (conf/application.ini)
    Universal / javaOptions ++= (Dependencies.sparkJvmOptions :+ "--add-opens=java.base/java.util=ALL-UNNAMED").distinct.map("-J" + _),
    dependencyOverrides ++= akkaLibs ++ jacksonLibs ++ playJsonLibs ++ akkaHttpLibs ++ playWsLibs ++ playLibs
  )

fork in Test := true

// EnvDecryptor's in-place env rewrite needs reflective access to the process environment.
core / Test / fork := true
core / Test / javaOptions += "--add-opens=java.base/java.util=ALL-UNNAMED"

  // Global Netty version alignment (the latest 4.2 release, see Dependencies.Versions.netty)
  ThisBuild / dependencyOverrides ++= nettyLibs

  // Global Logback version alignment (security: CVE-2023-6378/6481, CVE-2024-12798/12801 fixed in 1.5.13+)
  ThisBuild / dependencyOverrides ++= logbackLibs

  // Global commons-lang3 version alignment (security: CVE-2025-48924 fixed in 3.18.0; elastic was on vulnerable 3.12.0)
  ThisBuild / dependencyOverrides ++= commonsLang3Libs

  // Global commons-io version alignment (security: CVE-2024-47554 fixed in 2.14.0; core/ml-spark were on vulnerable 2.6)
  ThisBuild / dependencyOverrides ++= commonsIoLibs

// Global dependency scheme overrides to resolve version conflicts
ThisBuild / libraryDependencySchemes ++= Seq(
  "org.scala-lang.modules" %% "scala-parser-combinators" % VersionScheme.Always,
  "org.scala-lang.modules" %% "scala-xml" % VersionScheme.Always,
  "com.github.luben" % "zstd-jni" % VersionScheme.Always
)

// POM settings for Sonatype
ThisBuild / homepage := Some(url("https://peterbanda.net"))

ThisBuild / sonatypeProfileName := "org.edena"

ThisBuild / scmInfo := Some(
  ScmInfo(url("https://github.com/edena-org/edena-suite"), "scm:git@github.com:edena-org/edena-suite.git")
)

ThisBuild / developers := List(
  Developer("bnd", "Peter Banda", "peter.banda@protonmail.com", url("https://peterbanda.net"))
)

//ThisBuild / publishTo := Some(
//  if (isSnapshot.value)
//    Opts.resolver.sonatypeSnapshots
//  else
//    Opts.resolver.sonatypeStaging
//)

ThisBuild / publishTo := sonatypePublishToBundle.value

ThisBuild / publishMavenStyle := true

ThisBuild / sonatypeCredentialHost := "s01.oss.sonatype.org"

ThisBuild / sonatypeRepository := "https://s01.oss.sonatype.org/service/local"

ThisBuild / licenses += "Apache 2.0" -> url("http://www.apache.org/licenses/LICENSE-2.0")