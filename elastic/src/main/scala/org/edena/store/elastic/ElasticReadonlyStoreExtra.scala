package org.edena.store.elastic

import akka.NotUsed
import akka.actor.ActorSystem
import akka.stream.Materializer
import akka.stream.scaladsl.Source
import com.sksamuel.elastic4s.handlers.ElasticErrorParser
import com.sksamuel.elastic4s.handlers.reindex.ReindexResponse
import com.sksamuel.elastic4s.requests.reindex.ReindexRequest
import com.sksamuel.elastic4s.{CommonRequestOptions, ElasticDsl, Handler, HttpResponse, Index, Indexes, ResponseHandler}
import com.sksamuel.elastic4s.requests.searches.{HighlightField, SearchHit, SearchRequest}
import com.sksamuel.elastic4s.requests.searches.knn.Knn
import com.sksamuel.elastic4s.requests.common.FetchSourceContext
import com.sksamuel.elastic4s.requests.searches.queries.{
  FuzzyQuery,
  InnerHit => QueriesInnerHit,
  Query
}
import com.sksamuel.elastic4s.requests.searches.queries.compound.BoolQuery
import com.sksamuel.elastic4s.requests.searches.queries.matches.{
  MatchQuery,
  MultiMatchQuery,
  MatchPhraseQuery
}
import com.sksamuel.elastic4s.requests.common.Operator
import org.edena.core.store.ValueMapAux.ValueMap
import org.edena.core.store.aggregation.{
  Aggregation,
  AggregationResult,
  BucketAggregation,
  FieldAggregation,
  Filter,
  Filters
}
import org.edena.core.store.{
  And,
  AscSort,
  Criterion,
  DescSort,
  EqualsCriterion,
  EdenaDataStoreException,
  NoCriterion,
  Or,
  ReadonlyStore,
  Sort,
  ValueCriterion
}

import scala.concurrent.ExecutionContext.Implicits.global

import scala.concurrent.Future
import scala.util.Try
import scala.util.control.NonFatal

/**
 * Extension of a classic readonly repo with some Elastic-specific functionality
 *
 * @tparam E
 *   Item type
 * @tparam ID
 *   Id type (of a given item type)
 */
trait ElasticReadonlyStoreExtra[E, ID] {

  /**
   * `get` by id with a server-side `_source` include/exclude filter. Excluded fields
   * never leave Elasticsearch, so the JVM heap only ever sees the kept fields.
   */
  def get(id: ID, sourceFilter: SourceFilter): Future[Option[E]]

  /**
   * Reads a document by id together with its Elasticsearch optimistic-concurrency coordinates
   * (`_seq_no` and `_primary_term`), for use with `saveIfMatch`, `updateIfMatch`, and
   * `deleteIfMatch`.
   */
  def getWithVersion(id: ID): Future[Option[ElasticVersionedDoc[E]]] =
    Future.failed(new UnsupportedOperationException("getWithVersion is not implemented"))

  /**
   * `getWithVersion` with a server-side `_source` include/exclude filter (same projection
   * semantics as `get(id, sourceFilter)`).
   */
  def getWithVersion(
    id: ID,
    sourceFilter: SourceFilter
  ): Future[Option[ElasticVersionedDoc[E]]] =
    Future.failed(new UnsupportedOperationException("getWithVersion is not implemented"))

  def getMappings: Future[Map[String, Map[String, Any]]]

  /**
   * Copies all the documents into another index (which keeps its own mapping, if it exists). Fails if any document
   * couldn't be copied.
   *
   * @return
   *   The number of copied (created) documents
   */
  def reindex(newIndexName: String): Future[Long]

  /**
   * Finds the docs matching `criterion`, each with the highlighted fragments of `highlightField`.
   *
   * With a full-text query (as for [[findAsValueMapOmni]], e.g. a `simple_query_string` expression), a doc must match
   * it too, the docs are ordered by its score (unless `sort` is given), and the highlights mark only its terms (it's
   * the highlight query). The criterion then only restricts the docs (a filter, with no score). E.g. for the
   * highlights of a page of omni search hits, pass their ids as the criterion and the same full-text query, fields and
   * settings: a hit that doesn't match the full-text query (found by kNN only) isn't returned.
   *
   * @param fuzzySearch
   *   Whether the criterion's equals on `highlightField` is a fuzzy query
   * @param fullTextQuery
   *   The text query for full-text search. None (the default) or an empty one: as without it, the criterion alone
   *   finds the docs and its terms on `highlightField` are the ones highlighted; `fullTextFields` and
   *   `fullTextSettings` are then ignored
   * @param fullTextFields
   *   The fields of the full-text query; none means `highlightField`
   * @param fullTextSettings
   *   Full-text search settings
   */
  def findWithHighlight(
    highlightField: String,
    criterion: Criterion = NoCriterion,
    sort: Seq[Sort] = Nil,
    projection: Traversable[String] = Nil,
    limit: Option[Int] = None,
    skip: Option[Int] = None,
    fuzzySearch: Boolean = false,
    fuzzySearchSettings: FuzzySearchSettings = FuzzySearchSettings(),
    fullTextQuery: Option[String] = None,
    fullTextFields: Seq[String] = Nil,
    fullTextSettings: FullTextSearchSettings = FullTextSearchSettings()
  ): Future[Traversable[(ValueMap, Seq[String])]]

  def findAsValueMapFuzzy(
    criterion: Criterion = NoCriterion,
    sort: Seq[Sort] = Nil,
    projection: Traversable[String] = Nil,
    limit: Option[Int] = None,
    skip: Option[Int] = None,
    fuzzySearchField: Option[String] = None,
    fuzzySearchSettings: FuzzySearchSettings = FuzzySearchSettings()
  ): Future[Traversable[ValueMap]]

  def findAsValueMapFuzzyStream(
    criterion: Criterion = NoCriterion,
    sort: Seq[Sort] = Nil,
    projection: Traversable[String] = Nil,
    limit: Option[Int] = None,
    skip: Option[Int] = None,
    fuzzySearchField: Option[String] = None,
    fuzzySearchSettings: FuzzySearchSettings = FuzzySearchSettings()
  )(
    implicit system: ActorSystem,
    materializer: Materializer
  ): Future[Source[ValueMap, _]]

  def countFuzzy(
    criterion: Criterion = NoCriterion,
    fuzzySearchField: Option[String],
    fuzzySearchSettings: FuzzySearchSettings = FuzzySearchSettings()
  ): Future[Int]

  /**
   * Find documents by kNN vector similarity search. Returns results with similarity scores,
   * sorted by score descending.
   *
   * @param vectorField
   *   The dense_vector field to search
   * @param queryVector
   *   The query vector (must match field dimensions)
   * @param criterion
   *   Additional filter criteria applied during kNN search (optional)
   * @param sort
   *   Sort order for results (by default, results sorted by score)
   * @param projection
   *   Fields to return
   * @param settings
   *   kNN search settings (k, numCandidates, similarity threshold)
   * @return
   *   Traversable of (ValueMap, score) tuples
   */
  def findAsValueMapKnn(
    vectorField: String,
    queryVector: Seq[Double],
    criterion: Criterion = NoCriterion,
    sort: Seq[Sort] = Nil,
    projection: Traversable[String] = Nil,
    settings: KnnSearchSettings = KnnSearchSettings()
  ): Future[Seq[KnnResult]]

  /**
   * Streaming version of kNN vector search with scores.
   *
   * @param vectorField
   *   The dense_vector field to search
   * @param queryVector
   *   The query vector (must match field dimensions)
   * @param criterion
   *   Additional filter criteria applied during kNN search (optional)
   * @param sort
   *   Sort order for results
   * @param projection
   *   Fields to return
   * @param settings
   *   kNN search settings
   * @return
   *   Source of (ValueMap, score) tuples
   */
  def findAsValueMapKnnStream(
    vectorField: String,
    queryVector: Seq[Double],
    criterion: Criterion = NoCriterion,
    sort: Seq[Sort] = Nil,
    projection: Traversable[String] = Nil,
    settings: KnnSearchSettings = KnnSearchSettings()
  )(
    implicit system: ActorSystem,
    materializer: Materializer
  ): Future[Source[KnnResult, _]]

  /**
   * Hybrid search combining kNN with traditional query. Scores are combined: score = knn_score
   * * knn_boost + query_score * query_boost
   *
   * @param vectorField
   *   The dense_vector field to search
   * @param queryVector
   *   The query vector (must match field dimensions)
   * @param criterion
   *   Traditional query criteria to combine with kNN
   * @param sort
   *   Sort order for results
   * @param projection
   *   Fields to return
   * @param limit
   *   Maximum number of results
   * @param skip
   *   Number of results to skip
   * @param knnSettings
   *   kNN search settings
   * @param queryBoost
   *   Boost factor for the traditional query score (optional)
   * @return
   *   Traversable of (ValueMap, combined score) tuples
   */
  def findAsValueMapKnnHybrid(
    vectorField: String,
    queryVector: Seq[Double],
    criterion: Criterion,
    sort: Seq[Sort] = Nil,
    projection: Traversable[String] = Nil,
    limit: Option[Int] = None,
    skip: Option[Int] = None,
    knnSettings: KnnSearchSettings = KnnSearchSettings(),
    queryBoost: Option[Double] = None
  ): Future[Traversable[KnnResult]]

  /**
   * Hybrid search combining up to three search components:
   *   1. Traditional query (criterion-based score boost) - optional 2. Full-text search (text
   *      matching with optional fuzziness) - optional 3. kNN (semantic/vector search) -
   *      optional
   *
   * Scores from each component are combined using Elasticsearch's bool query with should
   * clauses. Each component can have its own boost factor to control its contribution to the
   * final score.
   *
   * Which docs are returned:
   *   - `criterion` and `fullTextQuery` are alternatives (should clauses): a doc is returned if it
   *     matches at least one of them, and the more it matches, the higher it scores. Hence
   *     `criterion` does NOT narrow the results - adding it can even widen them.
   *   - kNN hits are added to these (ES unions them with the query hits).
   *   - `requiredCriterion` restricts all of the above: a doc that doesn't match it is never
   *     returned, whether it was found via `criterion`, the full-text query or kNN. It has no
   *     effect on the score (ES filter clause).
   *
   * E.g. to search a text within a library use `requiredCriterion = "library" #== "x"`; with
   * `criterion = "library" #== "x"` the docs of other libraries matching the text would be
   * returned too, as well as all the docs of library x, even those not matching the text.
   *
   * @param criterion
   *   Optional criteria that boost the score of matching docs (should clause). Not mandatory -
   *   use `requiredCriterion` to restrict the results.
   * @param fullTextFields
   *   Fields to search for full-text (`Match` and `MatchPhrase` search the first). None: `SimpleQueryString`
   *   searches the index's `index.query.default_field` (all eligible fields by default); the other types search
   *   `_all`, which Elasticsearch has no more since 7.0, so they find nothing
   * @param vectorField
   *   The dense_vector field for kNN search (optional, required if knnQueryVector is provided)
   * @param fullTextQuery
   *   The text query for full-text search (optional)
   * @param knnQueryVector
   *   The query vector for kNN search (optional, must match field dimensions)
   * @param sort
   *   Sort order for results
   * @param projection
   *   Fields to return
   * @param limit
   *   Maximum number of results
   * @param skip
   *   Number of results to skip
   * @param fullTextSettings
   *   Full-text search settings (includes fuzziness, boost)
   * @param knnSettings
   *   kNN search settings (includes k, numCandidates, boost)
   * @param queryBoost
   *   Boost factor for the traditional query score (optional)
   * @param minScore
   *   Minimum score threshold (optional)
   * @param requiredCriterion
   *   Criteria every returned doc must match, kNN hits included (optional). No effect on the
   *   score.
   * @return
   *   Traversable of (ValueMap, combined score) tuples
   */
  def findAsValueMapOmni(
    criterion: Criterion = NoCriterion,
    fullTextFields: Seq[String] = Nil,
    vectorField: Option[String] = None,
    fullTextQuery: Option[String] = None,
    knnQueryVector: Option[Seq[Double]] = None,
    sort: Seq[Sort] = Nil,
    projection: Traversable[String] = Nil,
    limit: Option[Int] = None,
    skip: Option[Int] = None,
    fullTextSettings: FullTextSearchSettings = FullTextSearchSettings(),
    knnSettings: KnnSearchSettings = KnnSearchSettings(),
    queryBoost: Option[Double] = None,
    minScore: Option[Double] = None,
    requiredCriterion: Criterion = NoCriterion
  ): Future[Traversable[KnnResult]]

  /**
   * Streaming version of omni search combining up to three search components:
   *   1. Traditional query (criterion-based score boost) - optional 2. Full-text search (text
   *      matching with optional fuzziness) - optional 3. kNN (semantic/vector search) -
   *      optional
   *
   * `criterion` boosts the score of matching docs, `requiredCriterion` restricts the results;
   * see [[findAsValueMapOmni]] for details. Uses Elasticsearch scroll API for large result sets.
   */
  def findAsValueMapOmniStream(
    criterion: Criterion = NoCriterion,
    fullTextFields: Seq[String] = Nil,
    vectorField: Option[String] = None,
    fullTextQuery: Option[String] = None,
    knnQueryVector: Option[Seq[Double]] = None,
    sort: Seq[Sort] = Nil,
    projection: Traversable[String] = Nil,
    scrollBatchSize: Option[Int] = None,
    fullTextSettings: FullTextSearchSettings = FullTextSearchSettings(),
    knnSettings: KnnSearchSettings = KnnSearchSettings(),
    queryBoost: Option[Double] = None,
    minScore: Option[Double] = None,
    requiredCriterion: Criterion = NoCriterion
  )(
    implicit system: ActorSystem,
    materializer: Materializer
  ): Future[Source[KnnResult, _]]

  /**
   * Count documents matching kNN criteria. Note: kNN count returns the number of documents
   * that would be returned by the kNN search.
   *
   * @param vectorField
   *   The dense_vector field to search
   * @param queryVector
   *   The query vector (must match field dimensions)
   * @param criterion
   *   Additional filter criteria (optional)
   * @param settings
   *   kNN search settings
   * @return
   *   Count of matching documents
   */
  def countKnn(
    vectorField: String,
    queryVector: Seq[Double],
    criterion: Criterion = NoCriterion,
    settings: KnnSearchSettings = KnnSearchSettings()
  ): Future[Int]

  /**
   * Count documents matching an omni search (criterion + full-text + kNN). Uses
   * Elasticsearch's native `min_score` to count only documents above a score threshold.
   *
   * @param criterion
   *   Optional criteria that boost the score of matching docs (should clause). Not mandatory -
   *   use `requiredCriterion` to restrict what is counted. See [[findAsValueMapOmni]].
   * @param fullTextFields
   *   Fields to search for full-text (`Match` and `MatchPhrase` search the first). None: `SimpleQueryString`
   *   searches the index's `index.query.default_field` (all eligible fields by default); the other types search
   *   `_all`, which Elasticsearch has no more since 7.0, so they find nothing
   * @param vectorField
   *   The dense_vector field for kNN search (optional)
   * @param fullTextQuery
   *   The text query for full-text search (optional)
   * @param knnQueryVector
   *   The query vector for kNN search (optional)
   * @param fullTextSettings
   *   Full-text search settings
   * @param knnSettings
   *   kNN search settings
   * @param queryBoost
   *   Boost factor for the traditional query score (optional)
   * @param minScore
   *   Minimum score threshold — only documents scoring above this are counted (optional)
   * @param requiredCriterion
   *   Criteria every counted doc must match, kNN hits included (optional)
   * @return
   *   Count of matching documents
   */
  def countOmni(
    criterion: Criterion = NoCriterion,
    fullTextFields: Seq[String] = Nil,
    vectorField: Option[String] = None,
    fullTextQuery: Option[String] = None,
    knnQueryVector: Option[Seq[Double]] = None,
    fullTextSettings: FullTextSearchSettings = FullTextSearchSettings(),
    knnSettings: KnnSearchSettings = KnnSearchSettings(),
    queryBoost: Option[Double] = None,
    minScore: Option[Double] = None,
    requiredCriterion: Criterion = NoCriterion
  ): Future[Int]

  /**
   * Aggregates the documents matching the criterion - the same documents `find` and `count` see - store-side, as
   * Elasticsearch aggregations: metrics (sum, min, max, avg, value count, cardinality, stats, percentiles) and buckets
   * (terms, date histograms, histograms, ranges, date ranges, filters, filter, missing), nested to any depth, e.g. per
   * day, per model, the sum of the cost. See [[org.edena.core.store.aggregation.Aggregation]].
   *
   * Fails (an [[EdenaDataStoreException]] naming the problem) before any request for an invalid request
   * ([[org.edena.core.store.aggregation.Aggregation.validate]]: names, sizes, at most `maxBuckets` buckets as far as
   * that can be told in advance) or a field under a nested path (not supported yet); afterwards e.g. for
   * Elasticsearch's own bucket limit, or a field that can't be aggregated (a text field, which has no values to
   * aggregate: use a keyword field).
   *
   * A field the index doesn't have is not an error: Elasticsearch answers it as a field no document has a value of (a
   * sum of 0, no buckets), so check the names of fields that come from outside.
   *
   * Dates may be date fields or long fields of epoch millis (as Ada stores them). A long field has UTC only: for a
   * date histogram in another time zone Elasticsearch needs a date field.
   *
   * @param aggregations
   *   named; the result holds each value under its name
   * @param maxBuckets
   *   the buckets the request may produce, at most (Elasticsearch refuses more than 65,536 by default)
   * @return
   *   the documents matching the criterion (exact) and the values
   */
  def aggregate(
    criterion: Criterion = NoCriterion,
    aggregations: Seq[(String, Aggregation)],
    maxBuckets: Int = Aggregation.DefaultMaxBuckets
  ): Future[AggregationResult]
}

object ElasticReadonlyStoreExtra {

  // the inner hits of a kNN search on a vector field in nested documents (at the path): the matching nested documents
  // without their vectors, at most the settings' size of them per parent document (Elasticsearch's default is 3)
  private[elastic] def knnInnerHit(
    path: String,
    vectorField: String,
    settings: KnnSearchSettings
  ): QueriesInnerHit = {
    val leafField = vectorField.split("\\.").last
    val srcContext = FetchSourceContext(fetchSource = true, excludes = Set(leafField))
    val innerHit = QueriesInnerHit(path + "_knn").fetchSource(srcContext)

    settings.innerHitsSize.map(innerHit.size).getOrElse(innerHit)
  }
}

/**
 * Impl. of [[ElasticReadonlyStoreExtra]]
 *
 * @tparam E
 *   Item type
 * @tparam ID
 *   Id type (of a given item type)
 */
trait ElasticReadonlyStoreExtraImpl[E, ID] extends ElasticReadonlyStoreExtra[E, ID] {

  this: ElasticReadonlyStore[E, ID] =>

  // what building a request throws (e.g. settings or a criterion a query can't take) fails the returned Future, as an
  // Elasticsearch error does, rather than the call
  private def failedOnThrow[T](body: => Future[T]): Future[T] =
    try body
    catch { case NonFatal(e) => Future.failed(e) }

  override def get(id: ID, sourceFilter: SourceFilter): Future[Option[E]] =
    getAux(id, Some(sourceFilter))

  override def getWithVersion(id: ID): Future[Option[ElasticVersionedDoc[E]]] =
    getWithVersionAux(id, None)

  override def getWithVersion(
    id: ID,
    sourceFilter: SourceFilter
  ): Future[Option[ElasticVersionedDoc[E]]] =
    getWithVersionAux(id, Some(sourceFilter))

  override def getMappings: Future[Map[String, Map[String, Any]]] =
    for {
      mappings <- client execute {
        ElasticDsl.getMapping(indexName)
      }
    } yield {
      val result = getResultOrError(mappings, "getMappings")
      result.map(indexMappings => (indexMappings.index, indexMappings.mappings)).toMap
    }

  // Fails if any document wasn't copied: ES answers with an error status, listing the failed documents, which the
  // handler reads to report them (see ReindexReportingFailuresHandler). No wait_for_active_shards: it's a number of
  // copies per shard (ES default: the primary), not of shards - set to the number of shards (5 by default) with no
  // replicas, every document failed.
  override def reindex(newIndexName: String): Future[Long] = {
    val request: ReindexRequest =
      ElasticDsl.reindex(Index(indexName), Index(newIndexName)) refresh asNative(RefreshPolicy.Immediate)

    client.execute(request)(ReindexReportingFailuresHandler, implicitly[CommonRequestOptions]).map { response =>
      val result = getResultOrError(response, "reindex")
      val failures = result.failures.getOrElse(Nil)

      failures.headOption.foreach { failure =>
        // a failure of the reading (search) side has no document id or cause
        val reason = Option(failure.cause).map(cause => s"${cause.`type`}: ${cause.reason.getOrElse("")}")
          .getOrElse(s"status ${failure.status}")

        throw new EdenaDataStoreException(
          s"Reindexing '$indexName' to '$newIndexName' failed for ${failures.size} of ${result.total} documents, " +
            s"e.g. '${Option(failure.id).getOrElse("?")}' due to $reason."
        )
      }

      if (result.timed_out)
        throw new EdenaDataStoreException(
          s"Reindexing '$indexName' to '$newIndexName' timed out after ${result.created} of ${result.total} documents."
        )

      result.created
    }.recover(handleExceptions)
  }

  private implicit class HighlightDefInfix(highDef: HighlightField) {
    def setIfDefined[T](
      setter: (HighlightField, T) => HighlightField,
      value: Option[T]
    ): HighlightField =
      value.map(setter(highDef, _)).getOrElse(highDef)
  }

  private implicit class FuzzyDefInfix(fuzzyDef: FuzzyQuery) {
    def setIfDefined[T](
      setter: (FuzzyQuery, T) => FuzzyQuery,
      value: Option[T]
    ): FuzzyQuery =
      value.map(setter(fuzzyDef, _)).getOrElse(fuzzyDef)
  }

  override def findWithHighlight(
    highlightField: String,
    criterion: Criterion,
    sort: Seq[Sort],
    projection: Traversable[String],
    limit: Option[Int],
    skip: Option[Int],
    fuzzySearch: Boolean,
    fuzzySearchSettings: FuzzySearchSettings,
    fullTextQuery: Option[String],
    fullTextFields: Seq[String],
    fullTextSettings: FullTextSearchSettings
  ): Future[Traversable[(ValueMap, Seq[String])]] = failedOnThrow {
    val criterionQuery =
      if (fuzzySearch) toQueryFuzzy(criterion, highlightField, fuzzySearchSettings)
      else toQuery(criterion)

    // the full-text query: required and scoring, with the criterion as a filter; also the highlight query (as is: a
    // highlight query applies to the highlighted field, not nested in its path)
    val fullTextQueryFields = if (fullTextFields.nonEmpty) fullTextFields else Seq(highlightField)
    val fullTextQueryDef = fullTextQuery.filter(_.nonEmpty).flatMap(
      createFullTextQuery(_, fullTextQueryFields, fullTextSettings)
    )

    val queryDef = fullTextQueryDef match {
      case Some(ftQuery) =>
        val mustQuery = ElasticDsl.boolQuery().must(
          wrapQueryForNestedFields(ftQuery, fullTextQueryFields.map(toDBFieldName))
        )
        Some(criterionQuery.map(mustQuery.filter(_)).getOrElse(mustQuery))

      case None =>
        criterionQuery
    }

    // highlighting
    val addHighlightingDef = (searchDefinition: SearchRequest) =>
      searchDefinition.highlighting {
        ElasticDsl
          .highlight(highlightField)
          .setIfDefined(_.query(_: Query), fullTextQueryDef)
          .setIfDefined(_.highlighterType(_: String), setting.highlighterType)
          .setIfDefined(_.fragmentSize(_: Int), setting.highlightFragmentSize)
          .setIfDefined(_.fragmentOffset(_: Int), setting.highlightFragmentOffset)
          .setIfDefined(_.numberOfFragments(_: Int), setting.highlightNumberOfFragments)
          .setIfDefined(_.preTag(_: String), setting.highlightPreTag)
          .setIfDefined(_.postTag(_: String), setting.highlightPostTag)
          .setIfDefined(_.boundaryScanner(_: String), setting.boundaryScanner)
          .setIfDefined(_.boundaryChars(_: String), setting.boundaryChars)
          .setIfDefined(_.boundaryMaxScan(_: Int), setting.boundaryMaxScan)
          .setIfDefined(_.fragmenter(_: String), setting.fragmenter)
      }.fetchSource(false)

    findAsValueMapAux(
      NoCriterion,
      sort,
      projection,
      limit,
      skip,
      addHighlightingDef,
      queryDef
    ).map {
      _.map { case (projectionResults, highlightResults) =>
        (projectionResults, highlightResults.getOrElse(highlightField, Nil))
      }
    }
  }

  override def findAsValueMapFuzzy(
    criterion: Criterion,
    sort: Seq[Sort],
    projection: Traversable[String],
    limit: Option[Int],
    skip: Option[Int],
    fuzzySearchField: Option[String],
    fuzzySearchSettings: FuzzySearchSettings
  ): Future[Traversable[ValueMap]] = {
    assert(
      projection.nonEmpty,
      "Projection expected for the 'findAsValueMapFuzzy' store/repo function."
    )

    val fuzzyQueryDef = toFuzzyOrNormalQuery(criterion, fuzzySearchField, fuzzySearchSettings)

    findAsValueMapAux(
      NoCriterion,
      sort,
      projection,
      limit,
      skip,
      identity(_),
      fuzzyQueryDef
    ).map(_.map(_._1)) // no highlight... take only the value map (1st arg)
  }

  override def findAsValueMapFuzzyStream(
    criterion: Criterion,
    sort: Seq[Sort],
    projection: Traversable[String],
    limit: Option[Int],
    skip: Option[Int],
    fuzzySearchField: Option[String],
    fuzzySearchSettings: FuzzySearchSettings
  )(
    implicit system: ActorSystem,
    materializer: Materializer
  ): Future[Source[ValueMap, _]] = {
    assert(
      projection.nonEmpty,
      "Projection expected for the 'findAsValueMapFuzzyStream' store/repo function."
    )

    val fuzzyQueryDef = toFuzzyOrNormalQuery(criterion, fuzzySearchField, fuzzySearchSettings)

    findAsValueMapStreamAux(
      NoCriterion,
      sort,
      projection,
      limit,
      skip,
      fuzzyQueryDef
    )
  }

  override def countFuzzy(
    criterion: Criterion,
    fuzzySearchField: Option[String],
    fuzzySearchSettings: FuzzySearchSettings
  ): Future[Int] =
    countAux(
      additionalQueryDef =
        toFuzzyOrNormalQuery(criterion, fuzzySearchField, fuzzySearchSettings)
    )

  private def toFuzzyOrNormalQuery(
    criterion: Criterion,
    fuzzyField: Option[String],
    fuzzySearchSettings: FuzzySearchSettings
  ) =
    fuzzyField match {
      case Some(field) => toQueryFuzzy(criterion, field, fuzzySearchSettings)
      case None        => toQuery(criterion)
    }

  // if fuzzy search is required, consider equals criteria used for a highlight field as fuzzy
  protected def toQueryFuzzy(
    criterion: Criterion,
    fuzzyField: String,
    fuzzySearchSettings: FuzzySearchSettings
  ): Option[Query] =
    criterion match {
      case c: And =>
        c.criteria.flatMap(toQueryFuzzy(_, fuzzyField, fuzzySearchSettings)) match {
          case Nil     => None
          case queries => Some(ElasticDsl.must(queries))
        }

      case c: Or =>
        c.criteria.flatMap(toQueryFuzzy(_, fuzzyField, fuzzySearchSettings)) match {
          case Nil     => None
          case queries => Some(ElasticDsl.should(queries))
        }

      case NoCriterion => None

      case EqualsCriterion(fieldName, value) if fieldName == fuzzyField =>
        val defaultSettings = setting.fuzzySearchSettings
        val query = FuzzyQuery(fuzzyField, value)
          .setIfDefined(
            _.fuzziness(_: String),
            fuzzySearchSettings.`type`.orElse(defaultSettings.`type`)
          )
          .setIfDefined(
            _.boost(_: Double),
            fuzzySearchSettings.boost.orElse(defaultSettings.boost)
          )
          .setIfDefined(
            _.transpositions(_: Boolean),
            fuzzySearchSettings.transpositions.orElse(defaultSettings.transpositions)
          )
          .setIfDefined(
            _.maxExpansions(_: Int),
            fuzzySearchSettings.maxExpansions.orElse(defaultSettings.maxExpansions)
          )
          .setIfDefined(
            _.prefixLength(_: Int),
            fuzzySearchSettings.prefixLength.orElse(defaultSettings.prefixLength)
          )
        Some(query)

      case c: ValueCriterion[_] =>
        val query = toSimpleQuery(c)
        Some(query)
    }

  // ==================== kNN Vector Search Methods ====================

  private def createKnnQuery(
    vectorField: String,
    queryVector: Seq[Double],
    criterion: Criterion,
    settings: KnnSearchSettings
  ): Knn = {
    val filterQuery = toQuery(criterion)
    val nestedPaths = getNestedPaths(vectorField)

    val baseKnn = Knn(
      field = vectorField,
      numCandidates = Some(settings.numCandidates.getOrElse(settings.k * 2)),
      queryVector = queryVector,
      k = Some(settings.k),
      similarity = settings.similarity,
      filter = filterQuery,
      boost = settings.boost
    )

    nestedPaths.headOption match {
      case Some(path) => baseKnn.inner(ElasticReadonlyStoreExtra.knnInnerHit(path, vectorField, settings))
      case None => baseKnn
    }
  }

  override def findAsValueMapKnn(
    vectorField: String,
    queryVector: Seq[Double],
    criterion: Criterion,
    sort: Seq[Sort],
    projection: Traversable[String],
    settings: KnnSearchSettings
  ): Future[Seq[KnnResult]] = {
    val knnQuery = createKnnQuery(vectorField, queryVector, criterion, settings)
    val projectionSeq = projection.map(toDBFieldName).toSeq
    val vectorLeafField = vectorField.split("\\.").last

    val useSourceInclude = projection.nonEmpty && projectionHasNestedFields(projection)
    val fetchSource = projection.isEmpty || useSourceInclude
    val searchDef = createKnnSearchDef(knnQuery, projectionSeq, fetchSource, sort, None, None, useSourceInclude)

    client
      .execute(searchDef)
      .map { response =>
        val result = getResultOrError(response, "findAsValueMapKnn")
        serializeKnnHits(projectionSeq, fetchSource, result.hits.hits, Set(vectorLeafField))
      }
      .recover(handleExceptions)
  }

  override def findAsValueMapKnnStream(
    vectorField: String,
    queryVector: Seq[Double],
    criterion: Criterion,
    sort: Seq[Sort],
    projection: Traversable[String],
    settings: KnnSearchSettings
  )(
    implicit system: ActorSystem,
    materializer: Materializer
  ): Future[Source[KnnResult, _]] = {
    val knnQuery = createKnnQuery(vectorField, queryVector, criterion, settings)
    val projectionSeq = projection.map(toDBFieldName).toSeq
    val vectorLeafField = vectorField.split("\\.").last

    val useSourceInclude = projection.nonEmpty && projectionHasNestedFields(projection)
    val fetchSource = projection.isEmpty || useSourceInclude
    val scrollLimit = settings.k
    val searchDef = createKnnSearchDef(
      knnQuery,
      projectionSeq,
      fetchSource,
      sort,
      Some(scrollLimit),
      None,
      useSourceInclude
    )
    val scrollDef = searchDef scroll scrollKeepAlive

    val source = scrollSource(scrollDef).map { hit =>
      serializeKnnHit(
        projectionSeq,
        fetchSource = fetchSource,
        hit,
        Set(vectorLeafField)
      )
    }

    Future(source)
  }

  override def findAsValueMapKnnHybrid(
    vectorField: String,
    queryVector: Seq[Double],
    criterion: Criterion,
    sort: Seq[Sort],
    projection: Traversable[String],
    limit: Option[Int],
    skip: Option[Int],
    knnSettings: KnnSearchSettings,
    queryBoost: Option[Double]
  ): Future[Seq[KnnResult]] = {
    val knnQuery = createKnnQuery(vectorField, queryVector, NoCriterion, knnSettings)
    val projectionSeq = projection.map(toDBFieldName).toSeq
    val vectorLeafField = vectorField.split("\\.").last

    val useSourceInclude = projection.nonEmpty && projectionHasNestedFields(projection)
    val fetchSource = projection.isEmpty || useSourceInclude

    // Create base search definition with kNN
    val baseDef =
      createKnnSearchDef(knnQuery, projectionSeq, fetchSource, sort, limit, skip, useSourceInclude)

    // Add traditional query for hybrid search
    val traditionalQuery = toQuery(criterion)
    val hybridDef = traditionalQuery match {
      case Some(query) =>
        val boostedQuery = queryBoost match {
          case Some(boost) => ElasticDsl.constantScoreQuery(query).boost(boost.toFloat)
          case None        => query
        }
        baseDef bool ElasticDsl.must(boostedQuery)
      case None => baseDef
    }

    client
      .execute(hybridDef)
      .map { response =>
        val result = getResultOrError(response, "findAsValueMapKnnHybrid")
        serializeKnnHits(
          projectionSeq,
          fetchSource,
          result.hits.hits,
          Set(vectorLeafField)
        )
      }
      .recover(handleExceptions)
  }

  override def countKnn(
    vectorField: String,
    queryVector: Seq[Double],
    criterion: Criterion,
    settings: KnnSearchSettings
  ): Future[Int] = {
    val knnQuery = createKnnQuery(vectorField, queryVector, criterion, settings)

    val countDef = ElasticDsl.search(index).knn(knnQuery).size(0).trackTotalHits(true)

    client
      .execute(countDef)
      .map { response =>
        val result = getResultOrError(response, "countKnn")
        result.totalHits.toInt
      }
      .recover(handleExceptions)
  }

  override def countOmni(
    criterion: Criterion,
    fullTextFields: Seq[String],
    vectorField: Option[String],
    fullTextQuery: Option[String],
    knnQueryVector: Option[Seq[Double]],
    fullTextSettings: FullTextSearchSettings,
    knnSettings: KnnSearchSettings,
    queryBoost: Option[Double],
    minScore: Option[Double],
    requiredCriterion: Criterion
  ): Future[Int] = failedOnThrow {
    val vectorExcludes = vectorField.map(_.split("\\.").last).toSet

    // Build the combined query with all components (same logic as findAsValueMapOmni)
    def boolQuery(withKnn: Boolean) = omniBoolQuery(
      criterion, requiredCriterion, fullTextFields, fullTextQuery, fullTextSettings, queryBoost,
      withInnerHits = false, vectorExcludes, withKnn
    )

    // Create search definition - with or without kNN
    val baseDef: SearchRequest = (vectorField, knnQueryVector) match {
      case (Some(vf), Some(qv)) =>
        val knnQuery = createKnnQuery(vf, qv, requiredCriterion, knnSettings)
        val base = ElasticDsl.search(index).knn(knnQuery)
        boolQuery(withKnn = true).map(base bool _).getOrElse(base)

      case _ =>
        val base = ElasticDsl.search(index)
        boolQuery(withKnn = false).map(base bool _).getOrElse(base)
    }

    val withMinScore = minScore.map(baseDef.minScore(_)).getOrElse(baseDef)
    val countDef = withMinScore.size(0).trackTotalHits(true)

    client
      .execute(countDef)
      .map { response =>
        val result = getResultOrError(response, "countOmni")
        result.totalHits.toInt
      }
      .recover(handleExceptions)
  }

  override def aggregate(
    criterion: Criterion,
    aggregations: Seq[(String, Aggregation)],
    maxBuckets: Int
  ): Future[AggregationResult] = failedOnThrow {
    val nestedFields = aggregatedFieldNames(aggregations).filter(name => getNestedPaths(toDBFieldName(name)).nonEmpty).distinct

    val problem =
      Aggregation.validate(aggregations, maxBuckets).left.toOption.orElse(
        Option.when(nestedFields.nonEmpty)(
          s"Aggregations over fields under a nested path are not supported yet: ${nestedFields.mkString(", ")}."
        )
      )

    problem match {
      case Some(message) =>
        Future.failed(new EdenaDataStoreException(message))

      case None =>
        // the search `count` runs (the same documents), with the aggregations and no hits
        val request = createSearchDefinition(criterion)
          .size(0)
          .trackTotalHits(true)
          .aggs(ElasticAggregations.toElastic(aggregations, toQuery, toDBFieldName))

        client
          .execute(request)
          .map { response =>
            val result = getResultOrError(response, "aggregate")
            AggregationResult(result.totalHits, ElasticAggregations.parse(aggregations, result.aggregationsAsMap))
          }
          .recover(handleExceptions)
    }
  }

  // the fields the aggregations read (not their criteria's: queries on nested fields are wrapped already)
  private def aggregatedFieldNames(aggregations: Seq[(String, Aggregation)]): Seq[String] =
    aggregations.flatMap { case (_, aggregation) =>
      val own = aggregation match {
        case a: FieldAggregation => List(a.fieldName)
        case _: Filters | _: Filter => Nil
      }
      val inner = aggregation match {
        case a: BucketAggregation => aggregatedFieldNames(a.aggregations)
        case _ => Nil
      }
      own ++ inner
    }

  override def findAsValueMapOmni(
    criterion: Criterion,
    fullTextFields: Seq[String],
    vectorField: Option[String],
    fullTextQuery: Option[String],
    knnQueryVector: Option[Seq[Double]],
    sort: Seq[Sort],
    projection: Traversable[String],
    limit: Option[Int],
    skip: Option[Int],
    fullTextSettings: FullTextSearchSettings,
    knnSettings: KnnSearchSettings,
    queryBoost: Option[Double],
    minScore: Option[Double],
    requiredCriterion: Criterion
  ): Future[Seq[KnnResult]] = failedOnThrow {
    val projectionSeq = projection.map(toDBFieldName).toSeq
    val vectorExcludes = vectorField.map(_.split("\\.").last).toSet

    // Build the combined query with all components
    def boolQuery(withKnn: Boolean) = omniBoolQuery(
      criterion, requiredCriterion, fullTextFields, fullTextQuery, fullTextSettings, queryBoost,
      withInnerHits = true, vectorExcludes, withKnn
    )

    // ES storedFields doesn't support nested objects — use _source includes instead
    val useSourceInclude = projection.nonEmpty && projectionHasNestedFields(projection)
    val fetchSource = projection.isEmpty || useSourceInclude

    // Create search definition - with or without kNN
    val searchDef: SearchRequest = (vectorField, knnQueryVector) match {
      case (Some(vf), Some(qv)) =>
        // Include kNN search
        val knnQuery = createKnnQuery(vf, qv, requiredCriterion, knnSettings)
        val baseDef =
          createKnnSearchDef(knnQuery, projectionSeq, fetchSource, sort, limit, skip, useSourceInclude)
        boolQuery(withKnn = true).map(baseDef bool _).getOrElse(baseDef)

      case _ =>
        // No kNN - just traditional query and/or full-text search
        val baseDef = if (useSourceInclude)
          ElasticDsl.search(index).sourceInclude(projectionSeq)
        else
          ElasticDsl.search(index).fetchSource(projection.isEmpty)
        val withProjection =
          if (projectionSeq.nonEmpty && !useSourceInclude) baseDef.storedFields(projectionSeq) else baseDef
        val withSort =
          if (sort.nonEmpty) withProjection.sortBy(toSort(sort)) else withProjection
        val withSkip = skip.map(s => withSort.start(s)).getOrElse(withSort)
        val withLimit = limit.map(l => withSkip.limit(l)).getOrElse(withSkip)
        boolQuery(withKnn = false).map(withLimit bool _).getOrElse(withLimit)
    }

    val withMinScore = minScore.map(searchDef.minScore(_)).getOrElse(searchDef)

    client
      .execute(withMinScore)
      .map { response =>
        val result = getResultOrError(response, "findAsValueMapOmniSearch")
        serializeKnnHits(projectionSeq, fetchSource, result.hits.hits, vectorExcludes)
      }
      .recover(handleExceptions)
  }

  override def findAsValueMapOmniStream(
    criterion: Criterion,
    fullTextFields: Seq[String],
    vectorField: Option[String],
    fullTextQuery: Option[String],
    knnQueryVector: Option[Seq[Double]],
    sort: Seq[Sort],
    projection: Traversable[String],
    scrollBatchSize: Option[Int],
    fullTextSettings: FullTextSearchSettings,
    knnSettings: KnnSearchSettings,
    queryBoost: Option[Double],
    minScore: Option[Double],
    requiredCriterion: Criterion
  )(
    implicit system: ActorSystem,
    materializer: Materializer
  ): Future[Source[KnnResult, _]] = failedOnThrow {
    val projectionSeq = projection.map(toDBFieldName).toSeq
    val vectorExcludes = vectorField.map(_.split("\\.").last).toSet

    // Build the combined query with all components (same logic as findAsValueMapOmni)
    def boolQuery(withKnn: Boolean) = omniBoolQuery(
      criterion, requiredCriterion, fullTextFields, fullTextQuery, fullTextSettings, queryBoost,
      withInnerHits = true, vectorExcludes, withKnn
    )

    // ES storedFields doesn't support nested objects — use _source includes instead
    val useSourceInclude = projection.nonEmpty && projectionHasNestedFields(projection)
    val fetchSource = projection.isEmpty || useSourceInclude
    val scrollLimit = scrollBatchSize.getOrElse(setting.scrollBatchSize)

    // Create search definition - with or without kNN
    val searchDef: SearchRequest = (vectorField, knnQueryVector) match {
      case (Some(vf), Some(qv)) =>
        // Include kNN search
        val knnQuery = createKnnQuery(vf, qv, requiredCriterion, knnSettings)
        val baseDef = createKnnSearchDef(
          knnQuery,
          projectionSeq,
          fetchSource,
          sort,
          Some(scrollLimit),
          None,
          useSourceInclude
        )
        boolQuery(withKnn = true).map(baseDef bool _).getOrElse(baseDef)

      case _ =>
        // No kNN - reuse createSearchDefinition for projection, sort, limit, fetchSource
        val combinedQuery = boolQuery(withKnn = false).map(q => q: Query)

        createSearchDefinition(
          NoCriterion,
          sort,
          projection,
          Some(scrollLimit),
          None,
          combinedQuery
        )
    }

    val withMinScore = minScore.map(searchDef.minScore(_)).getOrElse(searchDef)
    val scrollDef = withMinScore scroll scrollKeepAlive

    val source = scrollSource(scrollDef).map { hit =>
      serializeKnnHit(projectionSeq, fetchSource = fetchSource, hit, vectorExcludes)
    }

    Future.successful(source)
  }

  /**
   * Builds the bool query of an omni search: the (optionally boosted) criterion and the
   * full-text query as should clauses (scoring), plus the required criterion as a non-scoring
   * filter clause.
   *
   * Notes:
   *   - Once a bool query has a filter clause ES lowers the default `minimum_should_match` to 0,
   *     hence it's explicitly set to 1 to keep "at least one should clause matches".
   *   - ES applies the top-level `knn` section separately from `query` (the hits are unioned),
   *     hence for a kNN search the required criterion has to be passed to the kNN part as well,
   *     and a query with the required criterion only is omitted (`withKnn = true`), otherwise all
   *     the docs matching it would be added to the kNN hits.
   */
  private def omniBoolQuery(
    criterion: Criterion,
    requiredCriterion: Criterion,
    fullTextFields: Seq[String],
    fullTextQuery: Option[String],
    fullTextSettings: FullTextSearchSettings,
    queryBoost: Option[Double],
    withInnerHits: Boolean,
    vectorExcludes: Set[String],
    withKnn: Boolean
  ): Option[BoolQuery] = {
    val shouldQueries = Seq(
      // Traditional query component (if provided)
      toQuery(criterion).map { query =>
        queryBoost match {
          case Some(boost) => ElasticDsl.constantScoreQuery(query).boost(boost.toFloat)
          case None        => query
        }
      },
      // Full-text search component (if query is provided and non-empty)
      // Wrap in NestedQuery when full-text fields reside under nested mappings
      fullTextQuery
        .filter(_.nonEmpty)
        .flatMap(q =>
          createFullTextQuery(q, fullTextFields, fullTextSettings).map { ftQuery =>
            wrapQueryForNestedFields(
              ftQuery,
              fullTextFields.map(toDBFieldName),
              withInnerHits = withInnerHits,
              innerHitSourceExcludes = vectorExcludes
            )
          }
        )
    ).flatten

    (shouldQueries, toQuery(requiredCriterion)) match {
      case (Nil, None)                => None
      case (shoulds, None)            => Some(ElasticDsl.should(shoulds))
      case (Nil, Some(_)) if withKnn  => None // applied to kNN directly
      case (Nil, Some(filterQuery))   => Some(ElasticDsl.boolQuery().filter(filterQuery))
      case (shoulds, Some(filterQuery)) =>
        Some(ElasticDsl.boolQuery().should(shoulds).filter(filterQuery).minimumShouldMatch(1))
    }
  }

  // ==================== Full-Text Search Helper Methods ====================

  private implicit class MatchQueryInfix(matchQuery: MatchQuery) {
    def setIfDefined[T](
      setter: (MatchQuery, T) => MatchQuery,
      value: Option[T]
    ): MatchQuery =
      value.map(setter(matchQuery, _)).getOrElse(matchQuery)
  }

  private implicit class MultiMatchQueryInfix(multiMatchQuery: MultiMatchQuery) {
    def setIfDefined[T](
      setter: (MultiMatchQuery, T) => MultiMatchQuery,
      value: Option[T]
    ): MultiMatchQuery =
      value.map(setter(multiMatchQuery, _)).getOrElse(multiMatchQuery)
  }

  private implicit class MatchPhraseQueryInfix(matchPhraseQuery: MatchPhraseQuery) {
    def setIfDefined[T](
      setter: (MatchPhraseQuery, T) => MatchPhraseQuery,
      value: Option[T]
    ): MatchPhraseQuery =
      value.map(setter(matchPhraseQuery, _)).getOrElse(matchPhraseQuery)
  }

  private def createFullTextQuery(
    query: String,
    fullTextFields: Seq[String],
    settings: FullTextSearchSettings
  ): Option[Query] = {
    val fields = fullTextFields.map(toDBFieldName)

    settings.searchType match {
      case FullTextSearchType.Match =>
        // Single field match query - use first field or default to "_all"
        val field = fields.headOption.getOrElse("_all")
        val matchQuery = MatchQuery(field, query)
          .setIfDefined(
            (
              q,
              v: FullTextOperator.Value
            ) => q.operator(matchOperator(v)),
            settings.operator
          )
          .setIfDefined(
            (
              q,
              v: String
            ) => q.fuzziness(v),
            settings.fuzziness
          )
          .setIfDefined(
            (
              q,
              v: Int
            ) => q.prefixLength(v),
            settings.prefixLength
          )
          .setIfDefined(
            (
              q,
              v: Int
            ) => q.maxExpansions(v),
            settings.maxExpansions
          )
          .setIfDefined(
            (
              q,
              v: String
            ) => q.minimumShouldMatch(v),
            settings.minimumShouldMatch
          )
          .setIfDefined(
            (
              q,
              v: String
            ) => q.analyzer(v),
            settings.analyzer
          )
          .setIfDefined(
            (
              q,
              v: Double
            ) => q.boost(v),
            settings.boost
          )
        Some(matchQuery)

      case FullTextSearchType.MatchPhrase =>
        // Single field match phrase query
        val field = fields.headOption.getOrElse("_all")
        val matchPhraseQuery = MatchPhraseQuery(field, query)
          .setIfDefined(
            (
              q,
              v: String
            ) => q.analyzer(v),
            settings.analyzer
          )
          .setIfDefined(
            (
              q,
              v: Double
            ) => q.boost(v),
            settings.boost
          )
        Some(matchPhraseQuery)

      case FullTextSearchType.MultiMatch =>
        // Multi-field match query
        if (fields.isEmpty) {
          // If no fields specified, fall back to a regular match on _all
          val matchQuery = MatchQuery("_all", query)
            .setIfDefined(
              (
                q,
                v: FullTextOperator.Value
              ) => q.operator(matchOperator(v)),
              settings.operator
            )
            .setIfDefined(
              (
                q,
                v: String
              ) => q.fuzziness(v),
              settings.fuzziness
            )
            .setIfDefined(
              (
                q,
                v: Double
              ) => q.boost(v),
              settings.boost
            )
          Some(matchQuery)
        } else {
          val multiMatchQuery = MultiMatchQuery(query)
            .fields(fields)
            .setIfDefined(
              (
                q,
                v: FullTextOperator.Value
              ) => q.operator(matchOperator(v)),
              settings.operator
            )
            .setIfDefined(
              (
                q,
                v: String
              ) => q.fuzziness(v),
              settings.fuzziness
            )
            .setIfDefined(
              (
                q,
                v: Int
              ) => q.prefixLength(v),
              settings.prefixLength
            )
            .setIfDefined(
              (
                q,
                v: Int
              ) => q.maxExpansions(v),
              settings.maxExpansions
            )
            .setIfDefined(
              (
                q,
                v: String
              ) => q.minimumShouldMatch(v),
              settings.minimumShouldMatch
            )
            .setIfDefined(
              (
                q,
                v: String
              ) => q.analyzer(v),
              settings.analyzer
            )
            .setIfDefined(
              (
                q,
                v: Double
              ) => q.boost(v),
              settings.boost
            )
          Some(multiMatchQuery)
        }

      case FullTextSearchType.SimpleQueryString =>
        // no fuzziness of the whole query, rather than one silently ignored
        require(
          settings.fuzziness.isEmpty,
          "simple_query_string has no fuzziness of the whole query: add it to the words in the query (e.g. 'contract~1')."
        )

        Some(
          SimpleQueryStringQuery(
            query = query,
            fields = fields,
            operators = settings.simpleQueryString.operators,
            lenient = settings.simpleQueryString.lenient,
            defaultOperator = settings.operator.map(_.toString),
            analyzer = settings.analyzer,
            minimumShouldMatch = settings.minimumShouldMatch,
            fuzzyPrefixLength = settings.prefixLength,
            fuzzyMaxExpansions = settings.maxExpansions,
            boost = settings.boost
          )
        )
    }
  }

  private def matchOperator(operator: FullTextOperator.Value): Operator =
    operator match {
      case FullTextOperator.And => Operator.AND
      case FullTextOperator.Or  => Operator.OR
    }

  private def createKnnSearchDef(
    knnQuery: Knn,
    projectionSeq: Seq[String],
    fetchSource: Boolean,
    sort: Seq[Sort],
    limit: Option[Int],
    skip: Option[Int],
    useSourceInclude: Boolean = false
  ): SearchRequest = {
    val baseDef = if (useSourceInclude) {
      ElasticDsl.search(index).knn(knnQuery).sourceInclude(projectionSeq)
    } else {
      ElasticDsl.search(index).knn(knnQuery).fetchSource(fetchSource)
    }

    val withProjection =
      if (projectionSeq.nonEmpty && !useSourceInclude) baseDef.storedFields(projectionSeq) else baseDef
    val withSort = if (sort.nonEmpty) withProjection.sortBy(toSort(sort)) else withProjection
    val withSkip = skip.map(s => withSort.start(s)).getOrElse(withSort)
    val withLimit = limit.map(l => withSkip.limit(l)).getOrElse(withSkip)

    withLimit
  }

  private def toSort(sorts: Seq[Sort])
    : Seq[com.sksamuel.elastic4s.requests.searches.sort.FieldSort] =
    sorts.map {
      case AscSort(fieldName) =>
        com.sksamuel.elastic4s.requests.searches.sort
          .FieldSort(toDBFieldName(fieldName))
          .order(com.sksamuel.elastic4s.requests.searches.sort.SortOrder.ASC)
      case DescSort(fieldName) =>
        com.sksamuel.elastic4s.requests.searches.sort
          .FieldSort(toDBFieldName(fieldName))
          .order(com.sksamuel.elastic4s.requests.searches.sort.SortOrder.DESC)
    }

  private def serializeKnnHits(
    projectionSeq: Seq[String],
    fetchSource: Boolean,
    hits: Array[SearchHit],
    innerHitExcludes: Set[String] = Set.empty
  ): Seq[KnnResult] =
    hits.map(hit => serializeKnnHit(projectionSeq, fetchSource, hit, innerHitExcludes))

  private def serializeKnnHit(
    projectionSeq: Seq[String],
    fetchSource: Boolean,
    hit: SearchHit,
    innerHitExcludes: Set[String] = Set.empty
  ): KnnResult = {
    val valueMap = if (fetchSource) {
      serializeSourceSearchHitAsValueMap(hit)
    } else {
      val fieldMap = getFieldsSafe(hit)
      serializeProjectionFieldMapAsValueMap(projectionSeq, fieldMap)
    }

    val innerHitsMap = hit.innerHits.map { case (name, innerHits) =>
      name -> innerHits.hits.map { ih =>
        // Filter out vector fields from inner hit source (ES _source.excludes is unreliable for nested kNN inner hits)
        val filteredSource =
          if (innerHitExcludes.nonEmpty)
            ih.source.view.filterKeys(k => !innerHitExcludes.contains(k)).toMap
          else ih.source
        InnerHitResult(
          filteredSource.map { case (k, v) => k -> Option(v: Any) },
          ih.score
        )
      }
    }

    KnnResult(valueMap, hit.score.toDouble, innerHitsMap)
  }
}

trait ElasticReadonlyExtraStore[E, ID]
    extends ReadonlyStore[E, ID]
    with ElasticReadonlyStoreExtra[E, ID]

/**
  * A reindex handler that, unlike elastic4s' one, reads also an error response listing failed documents: ES answers a
  * reindex in which some documents failed with an error status (the highest of the failures') but the usual body.
  */
private object ReindexReportingFailuresHandler extends Handler[ReindexRequest, ReindexResponse] {

  override def build(request: ReindexRequest) =
    ElasticDsl.ReindexHandler.build(request)

  override def responseHandler = new ResponseHandler[ReindexResponse] {
    override def handle(response: HttpResponse) =
      if (response.statusCode == 200 || listsFailures(response))
        Right(ResponseHandler.fromResponse[ReindexResponse](response))
      else
        Left(ElasticErrorParser.parse(response))
  }

  private def listsFailures(response: HttpResponse) =
    response.entity.exists(entity => Try(ResponseHandler.json(entity).has("failures")).getOrElse(false))
}
