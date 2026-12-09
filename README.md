# Edena Suite [![version](https://img.shields.io/badge/version-1.3.0-green.svg)](https://peterbanda.net) [![License](https://img.shields.io/badge/License-Apache%202.0-lightgrey.svg)](https://www.apache.org/licenses/LICENSE-2.0)

Edena Suite is a comprehensive data discovery and analytics platform built with Scala and Play Framework. It's designed for data exploration, statistical analysis, and machine learning workflows with support for multiple storage backends and ML frameworks.

## Architecture Overview

### Global Configuration
- **Scala**: 2.13.18
- **SBT**: 1.9.6
- **Akka**: 2.6.21 (unified across all modules)
- **Jackson**: 2.21.9 (unified JSON processing)
- **Play JSON**: 2.10.8 (unified Play JSON)

## Module Structure

### Core Infra Modules

### - core
Foundation utilities (reflection, akka, locking), calculators, repository interfaces, shared models
- **Akka**: 2.6.21
- **Guice**: 6.0.0
- **ScalaTest**: 3.2.19
- **Commons**: IO, Lang, Math3
- **Logging**: Logback 1.4.14, SLF4J 1.7.26

### - json
JSON processing utilities
- **Jackson**: 2.21.9
- **Play JSON**: 2.10.8
- Depends on: core

### - store-json
Unified JSON storage abstraction
- **Jackson**: 2.21.9
- **Play JSON**: 2.10.8
- Depends on: json

### Storage Modules

### - mongo
MongoDB integration with ReactiveMongo
- **ReactiveMongo**: 1.1.0-RC12
- **ReactiveMongo Play**: 1.1.0.play29-RC12
- **Akka Streams**: 2.6.21
- Depends on: store-json

### - elastic
Elasticsearch integration
- **Elastic4S**: 9.1.1 with the Java REST client (Elasticsearch 8.19 and 9.x servers)
- **Apache Commons Lang3**: 3.20.0
- Depends on: core

### - elastic-json
Elasticsearch JSON storage implementation
- **Elastic4S**: 9.1.1
- **Jackson**: 2.21.9
- Depends on: store-json, elastic

### - ignite
Apache Ignite in-memory data grid
- **Apache Ignite**: 2.17.0 (core, indexing)
- **Known issue**: the JSON cache of data sets (`cacheDataSet = true`) can't store rows since Ignite 2.14, see the CHANGELOG
- Depends on: json

### - scripting
GraalVM-based JavaScript and Python script execution
- **GraalVM Polyglot**: 23.1.5
- **Thread-Safe Pools**: Concurrent script execution with configurable pool sizes
- **Variable Isolation**: Proper cleanup between script executions (const/let/var)
- **JSON Integration**: Built-in JSON parsing and generation support
- **Async Support**: JavaScript async/await functionality
- Depends on: core

### Machine Learning Modules

### - ml-spark
Apache Spark ML integration and extensions
- **Apache Spark**: 4.3.0 (core, sql, mllib)
- **Breeze**: 2.1.0
- **Tablesaw**: 0.36.0
- Depends on: core

### - ml-dl4j
Deep learning with DL4J
- **Akka**: 2.6.21
- **Jackson**: 2.21.9
- Depends on: core

### Web & Communication Modules

### - ws (deprecated)
Web service client utilities
- **Akka HTTP**: 10.2.10
- **Play WS**: 2.2.18
- **Jackson**: 2.21.9
- Depends on: core

### - play
Play Framework extensions
- **Play Framework**: 2.9.12
- **Jackson**: 2.21.9
- **Play JSON**: 2.10.8
- Depends on: json

### - elastic-util
Additional Elasticsearch utilities
- **Akka HTTP**: 10.2.10
- **Play WS**: 2.2.18
- Depends on: ws

### Application Modules

### - ada-server
Core business logic and services
- **Play WS**: 2.2.18
- **Breeze**: 2.1.0 (linear algebra)
- **T-SNE Java**: v2.5.0
- **LDAP SDK**: 2.3.8
- **Guice**: 6.0.0
- Depends on: elastic-json, mongo, ignite, ml-spark

### - ada-web
Play Framework web application (main UI)
- **Play Framework**: 2.9.12
- **PAC4J**: 12.0.1-PLAY2.9 (authentication)
- **PAC4J OIDC**: 6.2.1
- **Deadbolt**: 2.9.0 (security)
- **Play Mailer**: 9.0.1
- **ReactiveMongo Play**: 1.1.0.play29-RC12
- **Scalaz**: 7.2.36
- **Frontend Libraries**:
  - Bootstrap Select: 1.13.2
  - Plotly.js: 2.35.3 (MIT)
  - ApexCharts: 4.4.0 (MIT)
  - ECharts: 5.5.1 (Apache 2.0)
  - Highcharts: 11.1.0 (proprietary, **not bundled** — see [Highcharts licensing](#highcharts-licensing))
  - D3: 7.9.0 (ISC)
  - jQuery UI: 1.14.2
- Depends on: play, ada-server

## Key Features

### Data Import/Export
- Support for CSV, JSON, REDCap, Synapse, eGaIT, tranSMART
- Configurable data type inference
- Batch processing capabilities
- Export to various formats

### Analytics & Visualization
- Interactive data exploration
- Statistical analysis and correlations
- Machine learning model training and evaluation
- Chart generation with Plotly.js and D3.js

### User Management
- LDAP integration for enterprise authentication
- Role-based permissions with Deadbolt
- User profiles and settings
- Multi-tenancy support

### Storage Backends
- **MongoDB**: Primary document storage with ReactiveMongo
- **Elasticsearch**: Full-text search and document indexing
- **Apache Ignite**: Distributed caching and fast data access
- Unified JSON storage interface for backend flexibility

### Machine Learning
- **Apache Spark**: Large-scale ML algorithms and distributed processing
- **DL4J**: Deep learning and neural networks
- **Breeze**: Linear algebra and numerical computing

### Scripting Engine
- **GraalVM Polyglot**: Multi-language script execution (JavaScript, Python)
- **Thread-Safe Execution**: Concurrent script execution with configurable pool sizes
- **Variable Isolation**: Proper cleanup between script executions (const/let/var)
- **Error Handling**: Preserves original PolyglotException for debugging
- **JSON Integration**: Built-in JSON parsing and generation support
- **Async Support**: JavaScript async/await functionality

## Using Edena as a dependency

The modules are on Maven Central, e.g. `libraryDependencies += "org.edena" %% "ada-web" % "1.3.0"`.

- **Scala 2.13.18** or later and **Java 17 or later** (tested with 17, 21, 25 and 27). Processes running Spark (e.g. Ada) need Spark's JVM options: `sparkJvmOptions` in `project/Dependencies.scala`, see the [changelog](CHANGELOG.md)'s 1.3.0.
- **Copy these version schemes** into your build: Spark 4 and Play 2.9 depend on incompatible versions of these libraries, and sbt refuses to resolve them together (an eviction error). A library's build can't publish them.
  ```scala
  ThisBuild / libraryDependencySchemes ++= Seq(
    "org.scala-lang.modules" %% "scala-parser-combinators" % VersionScheme.Always,
    "org.scala-lang.modules" %% "scala-xml" % VersionScheme.Always,
    "com.github.luben" % "zstd-jni" % VersionScheme.Always
  )
  ```
- **`edena-kafka`** needs the Confluent repository: `resolvers += "Confluent" at "https://packages.confluent.io/maven/"`.
- **Pinned versions**: from 1.3.0, the published modules bring the versions Edena is built and tested with (Jackson 2.21, Netty 4.2.22, Logback 1.6.4). sbt takes the highest version requested, so a library of yours that asks for a higher one (e.g. Jackson 2.22+) wins: pin it back with `dependencyOverrides`. With 1.2.0 (Spark 4.0.4), pin Jackson 2.18.11 and Netty 4.1.140 with `dependencyOverrides` (the modules of the `jacksonLibs` and `nettyLibs` lists in Edena's `build.sbt`, at these versions: not the current ones, Jackson 2.21 and Netty 4.2, which Spark 4.0 isn't built for), otherwise you get Jackson 2.14 or 2.21 and Netty 4.1.118.

## Development

### Build Commands
```bash
sbt compile           # Compile all modules
sbt ada-web/run       # Run the web application
sbt test              # Run all tests
sbt scripting/test    # Run scripting module tests
sbt publishLocal      # Publish to local Maven repo
```

### Required Services
- **MongoDB**: Document storage (default: localhost:27017)
- **Elasticsearch**: Search and indexing (default: localhost:9200)
- **Apache Spark**: ML processing (local mode by default)

## License

The project and all its source code is distributed under the terms of <a href="https://www.apache.org/licenses/LICENSE-2.0.txt">Apache 2.0 license</a>.

### Third-party code included in the repository

- **T-SNE-Java** (Barnes-Hut t-SNE, https://github.com/lejon/T-SNE-Java, v2.5.0) — BSD 3-Clause, Copyright (c) Leif
  Jonsson 2014 / Laurens van der Maaten. A subset is vendored under `ada-server/src/main/java/com/jujutsu`; see the
  `LICENSE.md` and `README.md` there.

### Highcharts licensing

Ada's charts are rendered by one of four pluggable widget engines: **Plotly** (default, MIT), **ApexCharts** (MIT),
**ECharts** (Apache 2.0) and **Highcharts**. Unlike the other three, [Highcharts](https://www.highcharts.com) is
**proprietary software by Highsoft**: it is free only for personal and non-commercial use, while commercial and
governmental use requires a paid license, and redistributing it inside a product requires an OEM license. See
[shop.highcharts.com/license](https://shop.highcharts.com/license).

For that reason Highcharts is **not bundled** with Edena Suite and is not covered by the Apache 2.0 license above.
The Highcharts widget engine (our own wrapper code, which is Apache 2.0) loads the library at runtime from Highsoft's
CDN (`code.highcharts.com`). By selecting Highcharts as a data set's widget engine you accept Highsoft's terms and are
responsible for holding an appropriate license. Deployers with a license may instead add the `org.webjars:highcharts`
webjar to their build (see the commented-out dependency in `ada-web/build.sbt`), in which case the local copy is served
and the CDN is not used.