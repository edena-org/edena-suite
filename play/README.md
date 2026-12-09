# Edena Play [![version](https://img.shields.io/badge/version-1.3.0-green.svg)](https://peterbanda.net) [![License](https://img.shields.io/badge/License-Apache%202.0-lightgrey.svg)](https://www.apache.org/licenses/LICENSE-2.0)

Play Framework extended with basic readonly/crud controllers, deadbolt-backed security, json formatters, etc. 

#### Installation

All you need is **Scala 2.13** (2.13.18 or later) and **Java 17 or later** (tested with 17, 21, 25 and 27). To pull the library add the following dependency to *build.sbt*

```
"org.edena" %% "edena-play" % "1.3.0"
```

or to *pom.xml* (if you use maven)

```
<dependency>
    <groupId>org.edena</groupId>
    <artifactId>edena-play_2.13</artifactId>
    <version>1.3.0</version>
</dependency>
```

See [Using Edena as a dependency](../README.md#using-edena-as-a-dependency) for the version schemes your build needs.

#### Play

This library uses (and is compatible with) Play version **2.9.12**.
