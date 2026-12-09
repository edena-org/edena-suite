import com.typesafe.sbt.license.{DepModuleInfo, LicenseInfo}
import Dependencies.Versions

name := "edena-store-elastic"

description := "Provides a convenient access layer for Elastic Search based on Elastic4S library."

libraryDependencies ++= Seq(
  "nl.gn0s1s" %% "elastic4s-core" % Versions.elastic4s, // exclude("com.vividsolutions" ,"jts"), // jts is LGPL licensed (up to version 1.14)
  // the Java REST client; no elastic4s Akka module (akka-http client, scroll publisher): the scroll streams are
  // edena's own (ElasticReadonlyStore.scrollSource)
  "nl.gn0s1s" %% "elastic4s-client-esjava" % Versions.elastic4s
) // its Jackson (2.20) is below the suite's version, which the root build.sbt declares for this module

libraryDependencies ++= Seq(
  "com.sksamuel.exts" %% "exts" % "1.61.1", // Utilities library (Logging, StringOption, etc.)
//  "javax.inject" % "javax.inject" % "1",
  "org.apache.commons" % "commons-lang3" % Versions.commonsLang3,
  "org.slf4j" % "slf4j-api" % "1.7.21",
  "org.scalatest" %% "scalatest" % Versions.scalaTest % "test"               // testing
)

// For licenses not automatically downloaded (need to list them manually)
licenseOverrides := {
  case
    DepModuleInfo("com.carrotsearch", "hppc", "0.7.1")
  | DepModuleInfo("commons-codec", "commons-codec", "1.10")
  | DepModuleInfo("commons-io", "commons-io", _)
  | DepModuleInfo("commons-logging", "commons-logging", "1.1.3")
  | DepModuleInfo("org.apache.commons", "commons-lang3", _)
  | DepModuleInfo("org.apache.logging.log4j", "log4j-api", "2.9.1") =>
    LicenseInfo(LicenseCategory.Apache, "Apache License v2.0", "http://www.apache.org/licenses/LICENSE-2.0")

  case DepModuleInfo("org.slf4j", "slf4j-api", _) =>
    LicenseInfo(LicenseCategory.MIT, "MIT", "http://opensource.org/licenses/MIT")
}
