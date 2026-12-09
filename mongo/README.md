# Edena Store Mongo [![version](https://img.shields.io/badge/version-1.3.0-green.svg)](https://peterbanda.net) [![License](https://img.shields.io/badge/License-Apache%202.0-lightgrey.svg)](https://www.apache.org/licenses/LICENSE-2.0) 

This is a convenient repo-like access layer for Mongo based on [Reactive Mongo](https://reactivemongo.org/) library.

#### Installation

All you need is **Scala 2.13** (2.13.18 or later) and **Java 17 or later** (tested with 17, 21, 25 and 27). To pull the library add the following dependency to *build.sbt*

```
"org.edena" %% "edena-store-mongo" % "1.3.0"
```

or to *pom.xml* (if you use maven)

```
<dependency>
    <groupId>org.edena</groupId>
    <artifactId>edena-store-mongo_2.13</artifactId>
    <version>1.3.0</version>
</dependency>
```

See [Using Edena as a dependency](../README.md#using-edena-as-a-dependency) for the version schemes your build needs.
