# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

Edena Suite is a comprehensive data discovery and analytics platform built with Scala and Play Framework. It's designed for data exploration, statistical analysis, and machine learning workflows with support for multiple storage backends and ML frameworks.

## Architecture

### Multi-Module Structure
- **ada-web**: Play Framework web application (main UI)
- **ada-server**: Core business logic and services
- **core**: Foundational utilities and base classes
- **json**: JSON processing utilities
- **play**: Play Framework extensions
- **ws**: Web service client utilities
- **elastic/elastic-json**: Elasticsearch integration
- **mongo**: MongoDB integration
- **ignite**: Apache Ignite in-memory data grid
- **kafka**: Apache Kafka producer/consumer with Schema Registry support
- **store-json**: Unified JSON storage abstraction
- **scripting**: GraalVM-based JavaScript and Python script execution
- **ml-spark**: Apache Spark ML integration
- **ml-dl4j**: Deep learning with DL4J
- **elastic-util**: Additional Elasticsearch utilities

### Key Dependencies
- **Scala**: 2.13.18
- **Play Framework**: 2.9.12
- **Apache Spark**: 4.3.0 (tested on JDK 17, 21, 25 and 27; needs Spark's JVM options: `Dependencies.sparkJvmOptions`, from spark-launcher's `JavaModuleOptions`, applied to the forked tests and runs and ada-web's start script; `sbt adaWeb/run` needs them in `SBT_OPTS`). Spark 4.0 can't run on JDK 24+ (Hadoop 3.4.1's `Subject.getSubject`) or 27 (spark-unsafe needs the removed `jdk.internal.ref.Cleaner`). Brings Hadoop 3.5.0, Netty 4.2 and Jackson 2.21, which the suite pins (`Versions.netty`, `Versions.jackson`).
- **MongoDB**: ReactiveMongo 1.1.0-RC12
- **Elasticsearch**: Elastic4S 9.1.1 with the Java REST client only, no elastic4s Akka module (works with ES 8.19 and 9.x servers; 9.1 is the last elastic4s on Jackson 2, and its 9.3+ Akka modules need the BSL-licensed Akka 2.7+). `ElasticClient[Future]`; Jackson overridden to 2.21.x
- **Apache Ignite**: 2.17.0
- **GraalVM**: For polyglot scripting (JavaScript, Python)
- **Akka**: 2.6.21

## Common Development Commands

### Build and Compile
```bash
sbt compile           # Compile all modules
sbt adaWeb/compile    # Compile specific module
sbt publishLocal      # Publish to the local Ivy repository
```

### Testing
```bash
sbt test                    # Run all tests
sbt core/test              # Run tests for specific module
sbt adaWeb/test            # Run web app tests
sbt scripting/test         # Run scripting module tests
sbt "testOnly *ClassName*" # Run specific test class
sbt "scripting/testOnly *GraalJSPoolTest*" # Run JavaScript pool tests
```

Use sbt project IDs in commands, not directory names: `adaWeb` (`ada-web`), `adaServer`
(`ada-server`), `elasticJson` (`elastic-json`), `storeJson` (`store-json`), `mlSpark`
(`ml-spark`), `mlDl4j` (`ml-dl4j`), and `elasticUtil` (`elastic-util`). Run `sbt projects`
to list them. Individual modules disable test aggregation, so explicitly select each
module whose tests matter.

Focused field/storage checks:
```bash
sbt "core/testOnly *ContainsWordsCriterionSpec" \
    "mongo/testOnly *MongoRegexSpec" \
    "adaServer/testOnly field.* *StringTextConversionTest *DataSetStoreUpdateTest *SynapseNewFieldMappingTest"
sbt "elasticJson/testOnly *ElasticTextFieldTest *NestedOmniSearchTest" \
    "elastic/testOnly *ElasticStoredTextProjectionTest *OmniSearchTest"
```
The second command requires the local Elasticsearch test service.

#### Full-suite run requirements
A clean single-shot `sbt test` needs a larger heap and some external services/config — the defaults will fail:
- **Heap**: run with `SBT_OPTS="-Xmx6g -Xss8m"`. The default 1 GB heap OOMs during the GraalPy pool init in the `scripting` tests (and the resulting GC thrash can also abort in-flight Elastic tests).
- **Elasticsearch** at `localhost:9200` (creds via `ELASTIC_USERNAME` / `ELASTIC_PASSWORD`) for `elastic` / `elastic-json` tests. Note `ElasticKnnSearchTest` may abort in a full run due to index-state ordering (its `beforeAll` deletes `test_articles_knn` before it exists) — it passes when run standalone via `testOnly *ElasticKnnSearchTest*`.
- **MongoDB** at `localhost:27017` plus `ADA_MONGO_DB_URI` (e.g. `mongodb://localhost:27017/ada-test`) for the ada-web Mongo/importer specs.
- The ada-web `*ImporterSpec` / `AuthControllerTest` / `MongoCrudStoreSpec` additionally need a full Play app + pac4j auth config to build the Guice injector (`SecurityComponents` binding); without it they abort regardless of Mongo. These are known pre-existing harness-config gaps, not code failures.

### Running the Application
```bash
sbt adaWeb/run             # Run the web application (default port 9000)
sbt "adaWeb/run 8080"       # Run on specific port
```

### Development Tools
```bash
sbt clean                  # Clean build artifacts
sbt adaWeb/assets          # Compile web assets
sbt reload                 # Reload build configuration
```

## Important Configuration Files

### Main Configuration
- `ada-web/conf/application.conf`: Main Play app configuration
- `ada-web/conf/core/`: Module-specific configurations
  - `auth.conf`: Authentication settings
  - `data-access.conf`: Database connections
  - `spark-ml.conf`: Spark ML settings
  - `deadbolt.conf`: Security configuration

### Build Configuration
- `build.sbt`: Root project configuration
- `project/Dependencies.scala`: Centralized dependency management
- `project/build.properties`: SBT version (1.9.6)

## Development Guidelines

### Module Dependencies
The project follows a clear dependency hierarchy:
- `ada-web` depends on `play`, `ada-server`, and `scripting`; it also aggregates several independent modules.
- `ada-server` depends on `elastic-json`, `mongo`, `ignite`, and `ml-spark`.
- `elastic-json` depends on `elastic` and `store-json`; `mongo` depends on `store-json`.
- `store-json`, `ignite`, `scripting`, `kafka`, and `play` build on `json`, which depends on `core`.
- `ml-spark`, `ml-dl4j`, `elastic`, and the deprecated `ws` module depend on `core`; `elastic-util` depends on `ws`.
- Shared dependency versions live in `project/Dependencies.scala`; module-specific dependencies live in each module's `build.sbt`.
- `dependencyOverrides` and `libraryDependencySchemes` aren't published (POM or ivy.xml): they hold for this build only. For a pin to reach a downstream build, the module that brings the library declares it at the pinned version (the root `build.sbt`'s `jacksonDeps`, `nettyDeps`), and a lower pin would also exclude the higher requests (none now: elastic4s and pac4j ask for a lower Jackson). Declare only libraries already on the module's classpath.
- To check what a downstream build gets: publish to a local Maven directory (`set every publishTo := Some(MavenCache("x", file(...)))`, then `publish`), resolve the modules in a separate build that has only that directory, Maven Central and Confluent as resolvers (no local ivy) plus the README's `libraryDependencySchemes`, and compare each module's `export <module>/Runtime/dependencyClasspath` with this build's.

### Dataset and Field Flow
- Shared field identifiers/specifications and query criteria live in `core`.
- Ada's domain models, field parsing/inference, importers, transformations, and statistics live in `ada-server`.
- `DataSetAccessor` ties together a dataset's dictionary, filters, views, settings, and data store. Recreating its store wrapper does not itself change an existing Elasticsearch mapping.
- Data records use the JSON CRUD store abstraction. Storage adapters implement criteria, projections, and serialization; the Play UI uses these through Ada services/controllers.
- Most web models are presentation-specific; the dataset domain models are in `ada-server/src/main/scala/org/edena/ada/server/models/`.

### Text Fields
- `FieldTypeId.Text` carries the same scalar/array values as `String`. It is serialized by name and was appended to the enum to preserve existing ordinals.
- Inference considers Text after numeric/date/JSON/Enum types and before String. The default threshold is a longest value of 50 characters, configurable per import/inference transformation.
- Elasticsearch maps Text as native `text` with `store: true` (no `keyword`, no sub-field), so projections return values of any length from stored fields, never `_source`. Text has no doc values: it can't be sorted or aggregated (the tables and the records list make Text columns unsortable, and they and the exports ignore such an order, looked up in the dictionary: `DataSetViewHelper.sortableOrderBy`). Widgets with a Text field skip the repo-based generation (`WidgetGenerationService`): the calculators compute them from all the values (full data or streamed).
- Text supports only `contains` (analyzed words; Mongo/cache: case-insensitive substrings), `is defined` and `is undefined`. Other comparisons are rejected in `FieldUtil.toCriterion` and in `ElasticJsonCrudStoreImpl.toSimpleQuery`, not approximated on tokens.
- String <-> Text changes the Elasticsearch mapping type, which can't be done in place: `convertStringAndTextFields` refuses it for Elasticsearch data sets (use the Change field types transformation); Mongo/cache convert in place. Indices created by a 1.2.0 pre-release build (keyword + `<field>.text`) must be rebuilt.
- `reindex` fails if any document wasn't copied; never delete a source index based on a reindex or a copy without checking the target's (refreshed) count. Bulk `save`/`update` fail if any item failed (`checkBulkError`): Elasticsearch answers 200 with per-item errors.
- Omni search `criterion` is a scoring alternative that can widen results. Use `requiredCriterion` for restrictions that must apply to every hit, including kNN hits.
- A nested field's value criteria are each wrapped in their own nested query, so an `And` of them can be met by different items. `NestedCriterion(path, ...)` is for a single item, and `Not` for a negation where it stands (`Not(x #== 1)`: no item; `x #!= 1`: some item differs). `ElasticReadonlyStore.toQueryWith` carries the scope (the enclosing path) and wraps only the nested levels below it. A store that can't express a criterion must fail, never drop it: a dropped condition under a `Not` would widen or empty the result.
- Full-text search type `SimpleQueryString` (an expression: `a | b`, `"phrase"`, `-not`, `word~1`) is built by `SimpleQueryStringQuery`, an elastic4s `CustomQuery`, since elastic4s' `SimpleStringQuery` has no `boost` or fuzzy options. `findWithHighlight` with a full-text query uses it as the highlight query too.

### Row Function Transformations
- `RowFunctionTransformation` (spec trait in `models/datatrans/`) computes `outFields` (declared `Field`s) from `inFieldNames` row by row with a `JsonRowFunction` (`services/transformers/rowfunction/`): batched and async, `maxBatchSize`, `isRetryable` and `close` hooks, with `sync`/`async` (a function of a row: `maxBatchSize` 1, so each row is a call of its own) and `batched` factories. It's the extension point for scripts, HTTP or LLM calls; no concrete one exists yet.
- To add one: a spec case class implementing the trait, with a `HasFormat` companion in `models.datatrans`, and a transformer extending `AbstractRowFunctionTransformer` that implements only `createFunction`, in `services.transformers` (both packages are scanned exactly).
- Layers: `RowFunctionFields` (dictionary rules), `RowFunctionCodec` (stored JSON in; out values accepted in stored or display form, converted to the declared types), `RowFunctionFlow` (batching, parallel unordered calls, `maxCallsPerMinute` spacing every call incl. retries, timeout, retries of only the failed rows with backoff, `Fail`/`Skip` + `maxRowErrors`), `RowFunctionTarget` (in place vs new data set).
- In place iff `resultDataSetSpec.id == sourceDataSetId`: out fields are added to the dictionary and mapped in Elasticsearch before any write, then only the out values are set (`JsonCrudStoreExtra.updateFields`: Mongo `$set`, an Elasticsearch script; never whole rows, which would overwrite concurrent changes and merge Json objects on Elasticsearch), in batches (100 rows by default, at least every second); a failure is passed as the last item, so it fails the run only once the values computed before it are set. An aborted run keeps its updates; `onlyUndefinedOutFields` resumes it, with the rows having all the out values bypassing the function (a Json field can't be tested by an Elasticsearch criterion). An out field may replace an existing field only with the same type, in both modes.
- Rows are read by `findAsIdPagedStream` (a query per page of ids), not `findAsStream`, whose scroll/cursor expires while a slow function computes a page. The function is wrapped in `GuardedRowFunction`: closed once its running calls finished, never called after. The *Execute* action doesn't retry a failed run as a whole (`retryRunOnFailure = false`), which would repeat all its calls.

### Group By Transformation
- `GroupByTransformation` (`models/datatrans/`) aggregates the rows with the same group-by values to one row of a new data set (never in place). The logic is pure and in `services/transformers/groupby/`: `GroupByPlan` (validation against the dictionary, result fields, aggregators), `GroupByConditions` (Ada's filter conditions evaluated on stored JSON rows), `GroupByFlow` (groups adjacent rows); `GroupByTransformer` streams the source sorted by the group-by fields + `_id` and saves it by `saveDerivedDataSet`.
- The stream must be sorted by the group-by fields: the flow fails if a group recurs. Group-by fields are scalars that every store can sort (not Text, Json or arrays); `orderBy` is applied in memory per group (an undefined value last), so it can be any scalar.
- The transformation companions depend on `DataSetTransformation`'s formats, whose initialization looks them all up: initialize `DataSetTransformation` first in a test that touches a companion (another suite doing it the other way round in parallel deadlocks the class initialization).

### Explode Transformation
- `ExplodeTransformation` (`models/datatrans/`) turns the elements of array fields into rows of a new data set (never in place): a row per index, with the elements, the index, the copied fields and optionally the parent id. The logic is pure and in `services/transformers/explode/ExplodePlan` (validation against the dictionary, the result fields, the rows of a source row); `ExplodeTransformer` reads the source and saves it by `saveDerivedDataSet`.
- A Json array's element keys aren't in the dictionary (a Json field has no schema, and Elasticsearch doesn't index it), so they're found by a read of the source and their types inferred by another (the `FieldTypeInferrer` over a stream, as the *Infer* transformation), unless the spec lists them (`onlyListedKeys`) with types (`jsonKeys`). At most one Json array per transformation, so a key's field is unambiguous.
- The keys' types come from `ExplodePlan.fieldTypeFactory`, whose only null alias is "" and which doesn't take 0 / 1 as booleans (JSON values, not CSV text). An inferred enum's labels are the values as strings, so a number or a boolean is converted to its label before the enum lookup. Everything that can fail on the data (an element not an object, keys the same once flattened, a declared type's value) is checked by the reads before the write, since `saveDerivedDataSet` deletes the old result first.
- Elasticsearch stored fields drop the nulls inside arrays (`_source` keeps them), and a projection without a `nested` field is read from stored fields: on Elasticsearch, the elements after a null shift.
- The spec has 21 fields. Past 22 it would need a hand-written JSON format and form mapping, as `DataSetSetting`: add a new option to a nested case class (as `ExplodeJsonKey`) instead.

### Data Set Settings and the Record Page
- `DataSetSetting` has more than 22 fields: its JSON format is written by hand (`DataSetFormattersAndIds.dataSetSettingFormat`), and the settings and import forms map it with custom apply/unapply functions at Play's 22-field mapping limit. Add a new option to a nested setting (like `recordView: RecordViewSetting`) rather than as another top-level field.
- The app reads settings through a write-through Ignite cache of `DataSetSettingPOJO`s: `DataSetSetting.fromPOJO` must take a field the POJO lacks from `originalItem` (as `extraNavigationItems`, `recordView`), otherwise the cache drops it and the next save writes the setting without it.
- The record page (*records/get*) is `RecordView` (`ada-web` models: the values by field type, the groups, the summary, the title) rendered by `dataset/recordContent` and `dataset/recordValue`. The `recordView` options left empty take their defaults when the page is shown (the item name, the table columns of the view the record was opened from, from the `dataViewId` parameter or the referring page's URL, else the default view, the category tree's order).

### Testing Strategy
- Library tests are located in `src/test/scala/`; the Play application's tests are in `ada-web/test/scala/`.
- Uses ScalaTest 3.2.19 framework (3.1+ style traits: `org.scalatest.flatspec.AnyFlatSpec`, `org.scalatest.matchers.should.Matchers`, etc.)
- ScalaTestPlus Play 6.0.2 for web application testing
- Test resources in `src/test/resources/`

### Data Storage
- **MongoDB**: Primary document storage with ReactiveMongo
- **Elasticsearch**: Full-text search and document indexing
  - Without Guice (e.g. a ZIO app): `ElasticClientFactory(ElasticClientSettings(...))` for the client (the Guice providers delegate to it), `ElasticFormatStores.crud` / `.keyed` (elastic-json) for stores of a `Format` type over one index / an index per key (tenant), `ElasticIndexAdmin` for exact-name index checks and deletes.
  - Run-as stores (`runAsUser`) send `es-security-runas-user` over the shared client's connections. Their index is created and mapped with the shared client (`ElasticReadonlyStore.adminClient`), since a new index's health wait needs the cluster's `monitor` privilege; documents and the index's deletion go through the store's own client, so they stay subject to the user's privileges (`ElasticFormatStoresTest` creates test roles and users for this).
  - Aggregations: `aggregate` (`ElasticReadonlyStoreExtraImpl`) takes the store-neutral model in `core` (`org.edena.core.store.aggregation`: `Aggregation`, `AggregationResult`); `ElasticAggregations` translates it to elastic4s and parses the answer, with no Elasticsearch call of its own (`ElasticAggregationsTest` is pure; `ElasticAggregateTest` in elastic-json runs against Elasticsearch).
    - Dates must work for date fields of any format and for long fields of epoch millis (Ada maps `FieldTypeId.Date` as `long`). So `DateRanges` is a `range` aggregation with numeric millis bounds (a `date_range`'s bounds are parsed by the field's date format), and a date histogram sends no time zone for UTC (Elasticsearch refuses any time zone, even UTC, for a long field).
    - `Aggregation.validate`'s bucket count saturates at `Long.MaxValue` and counts a histogram's buckets over its bounds, or one without bounds, as a lower bound (`maxBucketCount` is `None`): bounds are `extended_bounds`, which add empty buckets but don't filter; Elasticsearch's own limit (`search.max_buckets`) is reported in the error's `caused_by`, which `checkError` adds to the message.
  - Scroll streams (`findAsStream`, the kNN and hybrid streams) are `ElasticReadonlyStore.scrollSource`: an Akka Streams `unfoldResourceAsync` over the search and its scroll pages, which clears the scroll when the stream completes, fails or is cancelled, and fails on a timed-out page (elastic4s' scroll publisher is in its Akka module, which isn't used). The stage's close runs at once, even with a page on its way: the scroll state is synchronized, a page arriving after the close has its scroll cleared, and the clearing runs in the background (the stream doesn't wait for it).
  - Guice keys: the client is bound as `ElasticClient[Future]`; `GuiceContainer.instance` takes a `TypeTag`, since a `Manifest` can't carry a type constructor argument (scalac crashes).
  - Writes aren't searchable until a refresh (the `ElasticSetting` refresh policies default to `None`). `flushOps` flushes and refreshes; an import (`DataSetCentralImporterImpl.postExec`), `saveDerivedDataSet` and an in-place row function end with it, so a step run right after sees the rows. A new write path that a next step reads must end with it too.
  - A store's index is created and mapped through its overridable hooks `existsIndex`, `createIndex` and `syncMapping` (downstream stores override them, e.g. an additive-only `syncMapping`): `createIndexIfNeeded` / `ensureIndexAux` must call the hooks, never bypass them (`ElasticIndexHooksTest`).
- **Apache Ignite**: Distributed caching and fast data access. Known issue: cached JSON data sets (`cacheDataSet = true`) can't store rows since the Ignite 2.14 upgrade, as the cache's index type validation rejects `_id` (a JSON object, declared `Option`) and numbers (`BigDecimal`, declared `Long`); see `JsonBinaryCacheWrappingCrudStore`. Ignite needs its `--add-opens` JVM flags on JDK 17, so it can't start in the (non-forked) ada-server tests
- **Apache Kafka**: Event streaming with Akka Streams consumers, Schema Registry serialization, and DLQ support
- Unified JSON storage interface for backend flexibility

### Machine Learning
- **Apache Spark**: Large-scale ML algorithms and distributed processing
- **DL4J**: Deep learning and neural networks
- **Breeze**: Linear algebra and numerical computing
- Located in `ml-spark` and `ml-dl4j` modules

### Scripting Engine
- **GraalVM Polyglot**: Multi-language script execution
- **JavaScript Support**: Full ES6+ support with proper variable isolation
- **Python Support**: Python script execution via GraalPy
- **Thread-Safe Pools**: Concurrent script execution with configurable pool sizes
- **Variable Isolation**: Proper cleanup between script executions (const/let/var)
- **Error Handling**: Preserves original PolyglotException for debugging
- **JSON Integration**: Built-in JSON parsing and generation support
- **Async Support**: JavaScript async/await functionality
- **Configuration**: `graalvm.js.pool_size` and `graalvm.js.reset_after_each_use`
- **Testing**: Comprehensive test coverage for concurrent execution and variable cleanup
- **Bounds and outcomes**: `eval` / `evalJson` return a `ScriptOutcome` (value, script error with its location, timed out, cancelled, ended by a host function, host error, failed); `EvalOptions` sets an eval's time limit and its `ScriptRun`, which cancels it from another thread or ends it from a host function. Stopping closes the eval's context (a guest can't catch it), from a thread of its own: closing a GraalPy context from inside a host call that then returns threw `IllegalMonitorStateException` (closing and then throwing works). GraalPy 24.2 doesn't enforce statement limits: bound Python scripts by the time limit. A pooled context that was stopped is replaced.
- **Akka only in the Guice wiring**: the pools (`GraalScriptPools.js` / `.python`) don't use Akka; `GraalPoolFactories` closes the Guice pools on `CoordinatedShutdown`. `close()` cancels the running evals, waits (bounded) for their contexts to close, then closes the idle contexts (in parallel, at most 5 s: a GraalPy context's close can wait forever after a refused thread start or some native imports; the engines are then left too) and engines without `cancelIfExecuting` (a cancelling close of the engines once crashed GraalPy's C-API finalizer at JVM exit).
- **Sandbox**: host class lookup and thread creation are set explicitly per context from `GraalPoolConfig` (a `null` lookup predicate, as the default: JS has no `Java` global), so `allowAllAccess(true)` in `extendContextBuilder` doesn't turn them on; the Python admin pool sets both flags.

### Security
- **Deadbolt**: Role-based access control
- **PAC4J**: Multi-provider authentication (LDAP, OIDC)
- **Play Security**: Session management and CSRF protection
- **State-changing requests must be POST routes**: Play's CSRF filter checks only unsafe methods, and the auth cookie (`PLAY2AUTH_SESS_ID`, `SameSite=Lax`) goes along with navigations from other sites.
  - From a modal, pass a POST `Call`; the modal's form sends its values in the query string.
  - From JS, use `submit('post', url)` (main.js; it needs a `csrfToken` input on the page) or a JS route's `.ajax()` (the CSRF header comes from `$.ajaxSetup` in main.scala.html).
  - `StateChangingRoutesSpec` lists the former GET routes.
- **Locked users**: every request resolves its session's user through `AdaAuthConfig.resolveUser`, which doesn't resolve a locked user, so locking takes effect at the next request. A new login path must also refuse a locked user (as the password, LDAP and OIDC logins do).
- **Chained restrictions** (`ActionSecurity`'s AND/OR chains, e.g. admin OR (permission AND owner)): each restriction is evaluated on a probe that runs nothing, and the action runs once, only if the whole chain allows it. A restriction must not have side effects.
- **A class-body override of a restricted action** replaces the restriction of the `Restricted*Controller` trait it mixes in: restrict it again (e.g. `restrictAny`, as `RunnableController.get`).
- **Filters and views** (`OwnerAccess`): an admin may see and change any of them; another data set user may see the public ones and their own, and change only their own. The dispatchers check changes; the controllers apply the rule on the other paths too: the lists (`listedItemFilter`), a view's copy, and a JSON save (`keep` refuses an existing id; `replace` goes through `updateCall`'s owner check).
- **Ignite SQL**: criterion values are bound as arguments, but sort and projection names are put into the SQL text, so `AbstractCacheWrappingCrudStore` accepts only the cache's fields there.
- Configuration in `conf/core/auth.conf` and `conf/core/deadbolt.conf`

## Web Application Structure

### Controllers
- Located in `ada-web/app/org/edena/ada/web/controllers/`
- Follow Play Framework conventions
- Use dependency injection with Guice
- Security implemented via Deadbolt annotations

### Views
- Scala HTML templates in `ada-web/app/views/`
- Organized by feature area (dataset, classification, regression, etc.)
- Bootstrap-based responsive design
- JavaScript integration for interactive features

### Models
- Domain models in `ada-web/app/org/edena/ada/web/models/`
- JSON serialization support
- Integration with storage backends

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
- Role-based permissions
- User profiles and settings
- Multi-tenancy support

## Environment Setup

### Required Services
- **MongoDB**: Document storage (default: localhost:27017)
- **Elasticsearch**: Search and indexing (default: localhost:9200)
- **Apache Spark**: ML processing (local mode by default)

### Development Environment
- **JDK**: Java 17 or later, tested with 17, 21, 25 and 27 (Spark 4 requires 17+)
- **SBT**: 1.9.6 or higher
- **Node.js**: For frontend asset compilation
- **Git**: Version control

## Troubleshooting

### Common Issues
- **Out of Memory**: Increase JVM heap size with `-Xmx` settings
- **Port Conflicts**: Use `sbt "adaWeb/run 8080"` for alternative port
- **Database Connection**: Check MongoDB/Elasticsearch service status
- **Compilation Errors**: Run `sbt clean` before rebuild

### Performance Optimization
- **Caching**: Apache Ignite for distributed caching
- **Database Indexing**: Ensure proper MongoDB/Elasticsearch indexes
- **Spark Configuration**: Adjust executor memory and cores for ML tasks
- **Play Configuration**: Tune connection pools and timeout settings
