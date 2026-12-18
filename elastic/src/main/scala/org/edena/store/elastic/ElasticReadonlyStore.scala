package org.edena.store.elastic

import com.sksamuel.elastic4s.http._
import org.edena.core.store._

import scala.concurrent.duration._
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.concurrent.Await.result
import java.util.Date
import akka.{Done, NotUsed}
import akka.actor.ActorSystem
import akka.stream.Materializer
import akka.stream.scaladsl.Source
import com.sksamuel.elastic4s.api.TypesApi
import com.sksamuel.elastic4s.fields.{ElasticField, NestedField, ObjectField}
import com.sksamuel.elastic4s.requests.searches.SearchRequest
import com.sksamuel.elastic4s.requests.searches.sort.{FieldSort, SortOrder}
import com.sksamuel.elastic4s.{ElasticClient, Index, Indexes, Response}
import org.elasticsearch.client.ResponseException
import com.sksamuel.elastic4s.requests.searches.{SearchHit, SearchResponse}
import com.sksamuel.elastic4s.requests.searches.queries.{
  ExistsQuery,
  InnerHit => QueriesInnerHit,
  NestedQuery,
  Query,
  RangeQuery,
  RegexQuery
}
import com.sksamuel.elastic4s.ElasticDsl
import com.sksamuel.elastic4s.requests.common.{
  FetchSourceContext,
  RefreshPolicy => ElasticRefreshPolicy
}
import com.sksamuel.elastic4s.requests.searches.queries.compound.BoolQuery
import com.sksamuel.elastic4s.requests.searches.queries.matches.{MatchAllQuery, MatchNoneQuery}
import com.sksamuel.elastic4s.requests.searches.term.{TermQuery, TermsQuery}
import com.sksamuel.elastic4s.requests.bulk.{BulkResponse, BulkResponseItem}
import com.sksamuel.elastic4s.requests.cluster.ClusterHealthRequest
import com.sksamuel.elastic4s.requests.common.HealthStatus
import org.edena.core.store.ValueMapAux.ValueMap
import org.edena.core.DefaultTypes.Seq

/**
 * Basic (abstract) ready-only repo for searching and counting of documents in Elastic Search.
 *
 * @param indexName
 * @param typeName
 * @param identityName
 * @param setting
 * @tparam E
 * @tparam ID
 *
 * @since 2018
 * @author
 *   Peter Banda
 */
abstract class ElasticReadonlyStore[E, ID](
  val indexName: String,
  identityName: String,
  val setting: ElasticSetting
) extends ReadonlyStore[E, ID]
    with ElasticSerializer[E]
    with ElasticHandlers
    with TypesApi {

  protected val index = Index(indexName)
  protected val unboundLimit = Integer.MAX_VALUE
  protected val scrollKeepAlive = "3m"

  protected val client: ElasticClient[Future]

  protected def stringId(id: ID) = id.toString

  // override if needed to customize field definitions
  protected def fieldDefs: Iterable[ElasticField] = Nil

  // Automatically derived from fieldDefs - finds all nested fields (not object fields)
  // Supports multi-level nesting: Set("addresses", "addresses.city")
  protected lazy val nestedFieldNames: Set[String] = extractNestedFieldNames(fieldDefs)

  // Extract nested field names from field definitions by checking type
  // Distinguishes "nested" from "object" field mappings
  private def extractNestedFieldNames(
    fields: Iterable[ElasticField],
    parentPath: String = ""
  ): Set[String] = {
    fields.flatMap { field =>
      val currentPath = if (parentPath.isEmpty) field.name else s"$parentPath.${field.name}"

      field match {
        case nestedField: NestedField =>
          // This is a nested field - add it to the set
          val currentFieldSet = Set(currentPath)

          // Recursively process nested sub-fields
          val nestedFieldSet = extractNestedFieldNames(nestedField.properties, currentPath)

          currentFieldSet ++ nestedFieldSet

        case objectField: ObjectField =>
          // This is an object field (not nested) - don't add to set, just recurse
          extractNestedFieldNames(objectField.properties, currentPath)

        case _ =>
          // Primitive field type
          Set.empty[String]
      }
    }.toSet
  }

  // Get all nested path segments for a field path
  // E.g., "addresses.city.name" -> List("addresses", "addresses.city")
  protected def getNestedPaths(fieldPath: String): List[String] = {
    if (!fieldPath.contains(".")) {
      List.empty
    } else {
      val segments = fieldPath.split("\\.").toList
      segments.init
        .scanLeft("")(
          (
            acc,
            segment
          ) => if (acc.isEmpty) segment else s"$acc.$segment"
        )
        .tail
        .filter(nestedFieldNames.contains)
    }
  }

  // Check if any projection field is a nested field or resides under a nested mapping.
  // When true, _source includes must be used instead of storedFields (ES limitation).
  protected def projectionHasNestedFields(projection: Traversable[String]): Boolean = {
    projection.exists { field =>
      val dbField = toDBFieldName(field)
      nestedFieldNames.contains(dbField) || getNestedPaths(dbField).nonEmpty
    }
  }

  // Walk a nested _source map along a dotted path.
  // Lists at intermediate steps are flat-mapped so array-of-objectField paths resolve
  // (e.g. directors.firstName over directors: [{firstName:"John"}, {firstName:"Jane"}] → List("John","Jane")).
  private def navigateSource(
    value: Any,
    parts: List[String]
  ): Option[Any] = (value, parts) match {
    case (_, Nil) => Some(value)
    case (m: collection.Map[String, Any] @unchecked, head :: rest) =>
      m.get(head).flatMap(navigateSource(_, rest))
    case (m: java.util.Map[String, Any] @unchecked, head :: rest) =>
      Option(m.get(head)).flatMap(navigateSource(_, rest))
    case (ll: Iterable[_], rest) =>
      val collected = ll.flatMap(item => navigateSource(item, rest).toList).toList
      if (collected.isEmpty) None else Some(collected)
    case _ => None
  }

  // Produce a flat dotted-key value map from _source for a given projection.
  // Paths whose top-level field is a nestedField are silently dropped (ES can't project
  // nestedField sub-fields via sourceInclude without inner_hits).
  // This unifies the output shape of findAsValueMap so callers always see flat dotted keys,
  // matching the pure storedFields path (tests 8b/8e), independent of whether _source was used.
  protected def projectSourceToValueMap(
    projectionSeq: Seq[String],
    sourceMap: Map[String, Any]
  ): ValueMap =
    projectionSeq.flatMap { path =>
      val topLevel = path.takeWhile(_ != '.')
      if (nestedFieldNames.contains(topLevel))
        None
      else
        navigateSource(sourceMap, path.split('.').toList).map(v => path -> Option(v))
    }.toMap

  // The field map of a projection read from _source (it has nested fields, which can't be stored fields), keyed like
  // the stored fields: a projected nested field is kept whole, other paths under a nested field are dropped (as in
  // projectSourceToValueMap), and nulls are left out (as stored fields don't return them). The values keep their
  // natural shapes, see serializeSourceProjectionFieldMap.
  protected def projectSourceToFieldMap(
    projectionSeq: Seq[String],
    sourceMap: Map[String, Any]
  ): Map[String, Any] =
    projectionSeq.flatMap { path =>
      val value =
        if (nestedFieldNames.contains(path))
          sourceMap.get(path)
        else if (nestedFieldNames.contains(path.takeWhile(_ != '.')))
          None
        else
          navigateSource(sourceMap, path.split('.').toList)

      value.filter(_ != null).map(path -> _)
    }.toMap

  private def serializeSourceProjectionSearchHit(
    projectionSeq: Seq[String],
    searchHit: SearchHit
  ): E =
    serializeSourceProjectionFieldMap(projectionSeq, projectSourceToFieldMap(projectionSeq, searchHit.sourceAsMap))

  def get(id: ID): Future[Option[E]] = getAux(id, None)

  protected def getAux(
    id: ID,
    sourceFilter: Option[SourceFilter]
  ): Future[Option[E]] =
    getWithVersionAux(id, sourceFilter).map(_.map(_.entity))

  protected def getWithVersionAux(
    id: ID,
    sourceFilter: Option[SourceFilter]
  ): Future[Option[ElasticVersionedDoc[E]]] =
    client.execute {
      val req = ElasticDsl.get(index, stringId(id))
      sourceFilter.fold(req) { sf =>
        req.fetchSourceContext(
          FetchSourceContext(
            fetchSource = true,
            includes = sf.includes,
            excludes = sf.excludes
          )
        )
      }
    }.map { response =>
      val result = getResultOrError(response, "get")
      serializeGetResult(result).map(entity =>
        ElasticVersionedDoc(entity, ElasticDocVersion(result.seqNo, result.primaryTerm))
      )
    }

  override def find(
    criterion: Criterion,
    sort: Seq[Sort],
    projection: Traversable[String],
    limit: Option[Int],
    skip: Option[Int]
  ): Future[Traversable[E]] = {
    val searchDefinition = createSearchDefinition(criterion, sort, projection, limit, skip)

    val projectionSeq = projection.map(toDBFieldName).toSeq

    {
      client execute (
        searchDefinition
      ) map { searchResponse =>
        val serializationStart = new Date()

        val searchResult = getResultOrError(searchResponse, "find")

        val result: Traversable[E] = projection match {
          case Nil =>
            serializeSearchResult(searchResult)

          // read from _source (see createSearchDefinition)
          case _ if projectionHasNestedFields(projection) =>
            searchResult.hits.hits.toSeq.filter(_.exists).map(serializeSourceProjectionSearchHit(projectionSeq, _))

          case _ =>
            serializeProjectionSearchHits(projectionSeq, searchResult.hits.hits)
        }
        logSerializationExecTime(projection, serializationStart)
        result
      }
    }.recover(handleExceptions)
  }

  override def findAsValueMap(
    criterion: Criterion,
    sort: Seq[Sort],
    projection: Traversable[String],
    limit: Option[Int],
    skip: Option[Int]
  ): Future[Traversable[ValueMap]] = {
//    assert(projection.nonEmpty, "Projection expected for the 'findAsValueMap' store/repo function.")

    findAsValueMapAux(
      criterion,
      sort,
      projection,
      limit,
      skip,
      identity(_)
    ).map(_.map(_._1)) // no highlight... take only the value map (1st arg)
  }

  protected def findAsValueMapAux(
    criterion: Criterion,
    sort: Seq[Sort],
    projection: Traversable[String],
    limit: Option[Int],
    skip: Option[Int],
    adjustDef: SearchRequest => SearchRequest,
    additionalQueryDef: Option[Query] = None
  ): Future[Traversable[(ValueMap, HighlightMap)]] = {
    val searchDefinition =
      createSearchDefinition(criterion, sort, projection, limit, skip, additionalQueryDef)

    val projectionSeq = projection.map(toDBFieldName).toSeq

    {
      client execute (
        adjustDef(searchDefinition)
      ) map { searchResponse =>
        val serializationStart = new Date()

        val searchResult = getResultOrError(searchResponse, "findAsValueMap")

        val hits = searchResult.hits.hits

        // Unified output: flat dotted keys regardless of storage path.
        //  - No projection                        → full _source (nested Map shape, preserved from before).
        //  - Projection with nestedField paths    → _source + projectSourceToValueMap → flat keys,
        //                                            nestedField sub-paths silently dropped.
        //  - Projection with only objectField/primitives → storedFields path → flat keys (unchanged).
        val result =
          if (projection.isEmpty)
            serializeSourceSearchHitsAsValueMaps(hits)
          else if (projectionHasNestedFields(projection))
            hits.toIndexedSeq.flatMap { h =>
              if (h.exists) {
                val valueMap = projectSourceToValueMap(projectionSeq, h.sourceAsMap)
                val highlightMap = Option(h.highlight).getOrElse(Map())
                Some((valueMap, highlightMap))
              } else None
            }
          else
            serializeProjectionSearchHitsAsValueMaps(projectionSeq, hits)

        logSerializationExecTime(projection, serializationStart)
        result
      }
    }.recover(handleExceptions)
  }

  override def findAsStream(
    criterion: Criterion,
    sort: Seq[Sort],
    projection: Traversable[String],
    limit: Option[Int],
    skip: Option[Int],
    batchSize: Option[Int]
  )(
    implicit system: ActorSystem,
    materializer: Materializer
  ): Future[Source[E, _]] = {
    val projectionSeq = projection.map(toDBFieldName).toSeq
    val fromSource = projection.nonEmpty && projectionHasNestedFields(projection)

    val source = findAsStreamAux(criterion, sort, projection, limit, skip, batchSize = batchSize).map { searchHit =>
      if (searchHit.exists) {
        val result = projection match {
          case Nil => serializeSearchHit(searchHit)
          case _ if fromSource => serializeSourceProjectionSearchHit(projectionSeq, searchHit)
          case _   => serializeProjectionSearchHit(projectionSeq, searchHit)
        }
        Some(result)
      } else
        None
    }.collect { case Some(x) => x }

    Future(source)
  }

  override def findAsValueMapStream(
    criterion: Criterion,
    sort: Seq[Sort],
    projection: Traversable[String],
    limit: Option[Int],
    skip: Option[Int]
  )(
    implicit system: ActorSystem,
    materializer: Materializer
  ): Future[Source[ValueMap, _]] =
    findAsValueMapStreamAux(
      criterion,
      sort,
      projection,
      limit,
      skip,
      None
    )

  protected def findAsValueMapStreamAux(
    criterion: Criterion,
    sort: Seq[Sort],
    projection: Traversable[String],
    limit: Option[Int],
    skip: Option[Int],
    additionalQueryDef: Option[Query] = None
  )(
    implicit system: ActorSystem,
    materializer: Materializer
  ): Future[Source[ValueMap, _]] = {
    val projectionSeq = projection.map(toDBFieldName).toSeq

    // Same routing as findAsValueMap — keeps output shape (flat dotted keys) identical across the two APIs.
    val source =
      findAsStreamAux(criterion, sort, projection, limit, skip, additionalQueryDef).map {
        searchHit =>
          if (searchHit.exists) {
            val result =
              if (projection.isEmpty)
                serializeSourceSearchHitAsValueMap(searchHit)
              else if (projectionHasNestedFields(projection))
                projectSourceToValueMap(projectionSeq, searchHit.sourceAsMap)
              else {
                val fieldMap = getFieldsSafe(searchHit)
                serializeProjectionFieldMapAsValueMap(projectionSeq, fieldMap)
              }

            Some(result)
          } else
            None
      }.collect { case Some(x) => x }

    Future(source)
  }

  private def findAsStreamAux(
    criterion: Criterion,
    sort: Seq[Sort],
    projection: Traversable[String],
    limit: Option[Int],
    skip: Option[Int],
    additionalQueryDef: Option[Query] = None,
    batchSize: Option[Int] = None
  )(
    implicit system: ActorSystem,
    materializer: Materializer
  ): Source[SearchHit, NotUsed] = {
    // Scroll page size: an explicit batchSize wins, else the (legacy) limit, else the configured
    // `elastic.scroll.batch.size`. Note the scroll stream is not capped by it — it is a page size only.
    val scrollLimit = org.edena.core.store.ScrollBatchLevels.pageSize(batchSize, limit, setting.scrollBatchSize)

    val searchDefinition = createSearchDefinition(
      criterion,
      sort,
      projection,
      Some(scrollLimit),
      skip,
      additionalQueryDef
    )
    val extraScrollDef = (searchDefinition scroll scrollKeepAlive)

    scrollSource(extraScrollDef)
  }

  /**
   * The hits of a scroll search, page by page: the search, then its scroll until a page is empty (as elastic4s' scroll
   * publisher did, up to 8.x). Fails on an error, and on a page that timed out (shards that didn't answer in time: its
   * hits may be incomplete).
   *
   * The scroll is cleared when the stream ends, fails or is cancelled, also if that happens while a page is on its way
   * (its scroll is cleared once it arrives). The stream doesn't wait for the clearing; a failed one is logged, and the
   * scroll expires after its keep-alive anyway.
   */
  protected def scrollSource(scrollSearch: SearchRequest): Source[SearchHit, NotUsed] = {
    require(scrollSearch.keepAlive.isDefined, "A scroll search expected.")
    val keepAlive = scrollSearch.keepAlive.get

    def clearScroll(id: String): Unit =
      client.execute(ElasticDsl.clearScroll(id)).failed.foreach { e =>
        logger.warn(s"Clearing a scroll of '$indexName' failed: ${e.getMessage}")
      }

    // The scroll's state. The stream closes it (at its end, failure or cancellation) at once, even while a page is on
    // its way: hence synchronized, and a page arriving after the close has its scroll cleared
    final class Scroll {
      private var id: Option[String] = None
      private var started = false
      private var closed = false
      private var closedId: Option[String] = None

      // the search, then the scroll's next page; none after the last page or the close
      def nextRequest(): Option[Future[Response[SearchResponse]]] = synchronized {
        if (closed || (started && id.isEmpty)) None
        else {
          val request =
            if (!started) client.execute(scrollSearch)
            else client.execute(ElasticDsl.searchScroll(id.get, keepAlive))
          started = true
          Some(request)
        }
      }

      def received(scrollId: Option[String]): Unit = {
        // the scroll of a page arriving after the close (unless the close cleared it already)
        val orphan = synchronized {
          if (closed) scrollId.filterNot(closedId.contains)
          else {
            id = scrollId.orElse(id)
            None
          }
        }
        orphan.foreach(clearScroll)
      }

      def close(): Unit = {
        val current = synchronized {
          closed = true
          closedId = id
          id = None
          closedId
        }
        current.foreach(clearScroll)
      }
    }

    def page(scroll: Scroll): Future[Option[Seq[SearchHit]]] =
      scroll.nextRequest() match {
        case None =>
          Future.successful(None)

        case Some(request) =>
          request.map { response =>
            // the scroll id first: even a timed-out page's scroll is to be cleared
            if (response.isSuccess) scroll.received(response.result.scrollId)
            val result = getResultOrError(response, "scroll")

            if (result.isTimedOut)
              throw new EdenaDataStoreException(
                s"Elasticsearch scroll of '$indexName' timed out: some shards didn't answer in time, so the hits would be incomplete."
              )

            if (result.hits.hits.isEmpty) None else Some(result.hits.hits.toSeq)
          }
      }

    Source
      .unfoldResourceAsync[Seq[SearchHit], Scroll](
        () => Future.successful(new Scroll()),
        page,
        scroll => {
          scroll.close()
          Future.successful(Done)
        }
      )
      .mapConcat(identity)
  }

  private def logSerializationExecTime(
    projection: Traversable[String],
    serializationStart: Date
  ) =
    logger.debug(s"Serialization for the projection '${projection
        .mkString(", ")}' finished in ${new Date().getTime - serializationStart.getTime} ms.")

  protected def getResultOrError[T](
    response: Response[T],
    operationName: String
  ): T = {
    checkError(response, operationName)
    response.result
  }

  protected def checkError(
    response: Response[_],
    operationName: String
  ) =
    if (response.isError) {
      val rootCauses = Option(response.error.rootCause).getOrElse(Nil).map(rc => s"${rc.`type`}: ${rc.reason}")

      // Elasticsearch names some failures only here, with an empty reason and no root cause (e.g. too many buckets of
      // an aggregation, found when the shards' answers are put together); left out if it only repeats a root cause
      val causes = Iterator
        .iterate(Option(response.error.causedBy).flatten)(_.flatMap(cause => Option(cause.causedBy).flatten))
        .takeWhile(_.isDefined)
        .take(5)
        .flatten
        .map(cause => s"${cause.`type`}: ${cause.reason}")
        .toSeq
        .distinct
        .filterNot(rootCauses.contains)

      val values = Seq(
        "reason" -> response.error.reason,
        "error type" -> response.error.`type`,
        "root cause" -> rootCauses.mkString("; "),
        "index" -> response.error.index.getOrElse("N/A")
      ) ++ (if (causes.nonEmpty) Seq("caused by" -> causes.mkString("; ")) else Nil)

      throw new EdenaDataStoreException(
        s"Elastic search failed while performing '${operationName}' due to ${values
            .map(v => s"${v._1}: ${v._2}")
            .mkString(", ")}"
      )
    }

  // a bulk request succeeds (HTTP 200) even if some of its items failed, e.g. were rejected or couldn't be mapped
  protected def checkBulkError(
    response: Response[BulkResponse],
    operationName: String,
    isIgnored: BulkResponseItem => Boolean = _ => false
  ): Unit = {
    checkError(response, operationName)

    val failures = response.result.failures.filterNot(isIgnored)

    if (failures.nonEmpty) {
      val reasons = failures.take(3).map { item =>
        val reason = item.error.map(error => s"${error.`type`}: ${error.reason}").getOrElse(s"status ${item.status}")
        s"'${item.id}' ($reason)"
      }

      throw new EdenaDataStoreException(
        s"Elastic search failed while performing '${operationName}' for ${failures.size} of ${response.result.items.size} " +
          s"items, e.g. ${reasons.mkString(", ")}."
      )
    }
  }

  protected def createSearchDefinition(
    criterion: Criterion,
    sort: Seq[Sort] = Nil,
    projection: Traversable[String] = Nil,
    limit: Option[Int] = None,
    skip: Option[Int] = None,
    additionalQueryDef: Option[Query] = None
  ): SearchRequest = {
    val projectionSeq = projection.map(toDBFieldName).toSeq
    val query = toQuery(criterion)

    // ES storedFields doesn't support nested objects — use _source includes instead
    val useSourceInclude = projection.nonEmpty && projectionHasNestedFields(projection)

    val searchDefs: Seq[(Boolean, SearchRequest => SearchRequest)] =
      Seq(
        // criteria
        (
          query.isDefined || additionalQueryDef.isDefined,
          (_: SearchRequest) bool ElasticDsl.must(query ++ additionalQueryDef)
        ),

        // projection — use storedFields only for non-nested projections
        (
          projection.nonEmpty && !useSourceInclude,
          (_: SearchRequest) storedFields projectionSeq
        ),

        // sort
        (
          sort.nonEmpty,
          (_: SearchRequest) sortBy toSort(sort)
        ),

        // start and skip
        (
          true,
          if (limit.isDefined)
            (_: SearchRequest) start skip.getOrElse(0) limit limit.get
          else
            // if undefined we still need to pass "unbound" limit, since by default ES returns only 10 items
            (_: SearchRequest) limit unboundLimit
        ),

        // fetch source — use sourceInclude for nested projections
        (
          true,
          if (useSourceInclude)
            (_: SearchRequest).sourceInclude(projectionSeq)
          else
            (_: SearchRequest) fetchSource (projection.isEmpty)
        )
      )

    searchDefs.foldLeft(ElasticDsl.search(index)) { case (sd, (cond, createNewDef)) =>
      if (cond) createNewDef(sd) else sd
    }
  }

  private def toSort(sorts: Seq[Sort]): Seq[FieldSort] =
    sorts map {
      _ match {
        case AscSort(fieldName)  => FieldSort(toDBFieldName(fieldName)) order SortOrder.ASC
        case DescSort(fieldName) => FieldSort(toDBFieldName(fieldName)) order SortOrder.DESC
      }
    }

  protected def toQuery(criterion: Criterion): Option[Query] =
    toQueryWith(criterion)(toSimpleQuery(_, _))

  /**
   * Translates a criterion, its value criteria by `toValueQuery`, which gets the nested path whose item the criterion is
   * evaluated on (its scope, see [[NestedCriterion]]), or None for the document.
   */
  protected def toQueryWith(
    criterion: Criterion
  )(
    toValueQuery: (ValueCriterion[Any], Option[String]) => Query
  ): Option[Query] = {
    def translate(
      criterion: Criterion,
      scope: Option[String]
    ): Option[Query] =
      criterion match {
        case c: And =>
          c.criteria.flatMap(translate(_, scope)) match {
            case Nil     => None
            case queries => Some(ElasticDsl.must(queries))
          }

        case c: Or =>
          c.criteria.flatMap(translate(_, scope)) match {
            case Nil     => None
            case queries => Some(ElasticDsl.should(queries))
          }

        // no condition matches everything, so its negation nothing (dropping it would match everything)
        case c: Not =>
          val query: Query = translate(c.criterion, scope) match {
            case Some(negated) => BoolQuery().not(negated)
            case None          => MatchNoneQuery()
          }
          Some(query)

        case c: NestedCriterion =>
          val path = toDBFieldName(c.path)
          if (!nestedFieldNames.contains(path))
            throw new IllegalArgumentException(
              s"A nested criterion needs a nested field, but '${c.path}' isn't one in the index '$indexName'."
            )

          val itemQuery = translate(c.criterion, Some(path)).getOrElse(MatchAllQuery())
          Some(wrapInNestedQueries(getNestedPaths(path) :+ path, scope, itemQuery))

        case NoCriterion => None

        case c: ValueCriterion[_] =>
          Some(toValueQuery(c, scope))
      }

    translate(criterion, None)
  }

  /**
   * Wraps a query in a NestedQuery for each of the nested paths (from the outermost) below the scope, e.g.
   * "addresses.city.name" with nested "addresses" and "addresses.city" becomes nested("addresses",
   * nested("addresses.city", query)), and only nested("addresses.city", query) in the scope "addresses".
   */
  protected def wrapInNestedQueries(
    nestedPaths: Seq[String],
    scope: Option[String],
    query: Query
  ): Query =
    nestedPaths
      .filter(path => scope.forall(scopePath => path.startsWith(scopePath + ".")))
      .foldRight(query)(NestedQuery(_, _))

  protected def toSimpleQuery[T, V](
    criterion: ValueCriterion[Any],
    scope: Option[String] = None
  ): Query = {
    val fieldName = toDBFieldName(criterion.fieldName)

    val qDef = criterion match {
      case c: EqualsCriterion[T] =>
        TermQuery(fieldName, toDBValue(c.value))

      case c: EqualsNullCriterion =>
        BoolQuery().not(ExistsQuery(fieldName))

      case c: RegexEqualsCriterion =>
        RegexQuery(fieldName, toDBValue(c.value).toString)

      case c: RegexNotEqualsCriterion =>
        BoolQuery().not(RegexQuery(fieldName, toDBValue(c.value).toString))

      case c: ContainsWordsCriterion =>
        toContainsWordsQuery(criterion.fieldName, fieldName, c.words)

      case c: NotEqualsCriterion[T] =>
        BoolQuery().not(TermQuery(fieldName, toDBValue(c.value)))

      case c: NotEqualsNullCriterion =>
        ExistsQuery(fieldName)

      case c: InCriterion[V] =>
        TermsQuery(fieldName, c.value.map(value => toDBValue(value).toString))

      case c: NotInCriterion[V] =>
        BoolQuery().not(TermsQuery(fieldName, c.value.map(value => toDBValue(value).toString)))

      case c: GreaterCriterion[T] =>
        RangeQuery(fieldName) gt toDBValue(c.value).toString

      case c: GreaterEqualCriterion[T] =>
        RangeQuery(fieldName) gte toDBValue(c.value).toString

      case c: LessCriterion[T] =>
        RangeQuery(fieldName) lt toDBValue(c.value).toString

      case c: LessEqualCriterion[T] =>
        RangeQuery(fieldName) lte toDBValue(c.value).toString
    }

    wrapInNestedQueries(getNestedPaths(fieldName), scope, qDef)
  }

  /**
   * Wraps a query in NestedQuery layers when the given field paths reside under nested
   * mappings. Returns the query unchanged when fields are not nested (safe for existing
   * behavior).
   */
  protected def wrapQueryForNestedFields(
    query: Query,
    fieldPaths: Seq[String],
    withInnerHits: Boolean = false,
    innerHitSourceExcludes: Set[String] = Set.empty
  ): Query = {
    val allNestedPaths = fieldPaths.flatMap(getNestedPaths).distinct.sorted
    allNestedPaths.foldRight(query: Query) {
      (
        path,
        q
      ) =>
        val nq = NestedQuery(path, q)
        if (withInnerHits) {
          val ih = QueriesInnerHit(path + "_ft")
          val ihWithExcludes =
            if (innerHitSourceExcludes.nonEmpty)
              ih.fetchSource(
                FetchSourceContext(fetchSource = true, excludes = innerHitSourceExcludes)
              )
            else ih
          nq.inner(ihWithExcludes)
        } else nq
    }
  }

  /**
    * Query for [[ContainsWordsCriterion]]. By default (unless a store knows the field is analyzed text, see the JSON
    * store) each word has to occur in the field's value as a case-insensitive substring, i.e. match the regex
    * `.*<word>.*` (with the word taken literally). No words: the field must have a value.
    */
  protected def toContainsWordsQuery(
    fieldName: String,
    dbFieldName: String,
    words: Seq[String]
  ): Query =
    if (words.isEmpty)
      ExistsQuery(dbFieldName)
    else
      ElasticDsl.must(
        words.map(word =>
          RegexQuery(dbFieldName, s".*${escapeLuceneRegex(word)}.*").caseInsensitive(true)
        )
      )

  // Lucene regex reserved chars, incl. the optional operators (# @ & < > ~) enabled by Elasticsearch's default flags
  private val luceneRegexSpecialChars = ".?+*|{}[]()\"\\#@&<>~".toSet

  private def escapeLuceneRegex(text: String) =
    text.flatMap { char =>
      if (luceneRegexSpecialChars.contains(char)) s"\\$char" else char.toString
    }

  protected def toDBValue(value: Any): Any =
    value match {
      case e: Date => e.getTime
      case _       => value
    }

  protected def toDBFieldName(fieldName: String): String = fieldName

  override def count(criterion: Criterion): Future[Int] =
    countAux(criterion)

  protected def countAux(
    criterion: Criterion = NoCriterion,
    adjustDef: SearchRequest => SearchRequest = identity(_),
    additionalQueryDef: Option[Query] = None
  ): Future[Int] = {
    val countDef = createSearchDefinition(
      criterion,
      additionalQueryDef = additionalQueryDef
    ) size 0 trackTotalHits true

    client
      .execute(adjustDef(countDef))
      .map { response =>
        val result = getResultOrError(response, "count")

        result.totalHits.toInt
      }
      .recover(handleExceptions)
  }

  override def exists(id: ID): Future[Boolean] =
    count(EqualsCriterion(identityName, id)).map(_ > 0)

  /**
    * The client the index is managed with: its existence check, its creation (with the wait for its health) and its
    * mapping updates. By default the store's client. A store whose requests run as another user (see
    * [[ElasticClientFactory.runAs]]) overrides it with the shared client: waiting for a new index's health needs the
    * cluster's `monitor` privilege, which e.g. a tenant's role (with index privileges only) lacks. Documents, and the
    * index's deletion, always go through the store's client, so they stay subject to its user's privileges.
    */
  protected def adminClient: ElasticClient[Future] = client

  // Fails with ElasticIndexAlreadyExistsException if the index exists
  protected def createIndex: Future[_] =
    for {
      createResponse <- adminClient execute {
        ElasticDsl
          .createIndex(indexName)
          .shards(setting.shards)
          .replicas(setting.replicas)
          .mapping(ElasticDsl.properties(fieldDefs.toSeq))
          .indexSetting("max_result_window", unboundLimit)
          .indexSetting("mapping.total_fields.limit", setting.indexFieldsLimit)
      }
      _ = try {
        checkError(createResponse, "createIndex")
      } catch {
        // the same failure (and message), as a type of its own
        case e: EdenaDataStoreException if createResponse.error.`type` == "resource_already_exists_exception" =>
          throw new ElasticIndexAlreadyExistsException(e.getMessage)
      }
      // Wait for the index shards to become available (yellow status = primary shards allocated)
      healthResponse <- adminClient execute {
        ElasticDsl.clusterHealth(indexName).waitForStatus(HealthStatus.Yellow).timeout("60s")
      }
      _ = checkError(healthResponse, "waitForIndexHealth")
    } yield ()

  protected def existsIndex: Future[Boolean] =
    adminClient execute {
      ElasticDsl.indexExists(indexName)
    } map { response =>
      val result = getResultOrError(response, "existsIndex")

      result.isExists
    }

  // Create the index if it doesn't exist; otherwise (only when syncMappings is explicitly set)
  // update the existing index mapping to match fieldDefs, e.g. after new fields are introduced.
  // NOTE: default is false — putMapping is additive-only, so syncing an index whose fieldDefs
  // drifted to an incompatible type throws (mapper cannot be changed). Opt in deliberately.
  // TODO: remove result
  protected def createIndexIfNeeded(syncMappings: Boolean = false): Unit =
    result(ensureIndexAux(syncMappings), 2.minutes)

  /**
    * Creates the index with the current mapping (`fieldDefs`) if it doesn't exist; otherwise, with `syncMappings`, puts
    * the mapping into it (adds new fields; a changed field type fails, Elasticsearch can't change it in place). An index
    * created meanwhile, e.g. by another process, counts as an existing one.
    *
    * Through the store's (overridable) `existsIndex`, `createIndex` and `syncMapping`.
    */
  protected def ensureIndexAux(syncMappings: Boolean): Future[Unit] =
    existsIndex.flatMap { exists =>
      if (!exists)
        createIndex.map(_ => ()).recoverWith {
          case _: ElasticIndexAlreadyExistsException => if (syncMappings) syncMapping else Future.unit
        }
      else if (syncMappings)
        syncMapping
      else
        Future.unit
    }

  // sync (add/update) the existing index mapping to match fieldDefs,
  // e.g. after new fields are introduced
  protected def syncMapping: Future[Unit] =
    if (fieldDefs.nonEmpty)
      adminClient execute {
        ElasticDsl.putMapping(Indexes(indexName)).properties(fieldDefs.toSeq)
      } map { response =>
        checkError(response, "putMapping (field-defs sync)")
      }
    else
      Future(())

  // TODO: remove result
  protected def syncMappingWithFieldDefs: Unit =
    result(syncMapping, 2.minutes)

  protected def handleExceptions[A]: PartialFunction[Throwable, A] = {
    // TODO: timeout exception?
//    case e: ElasticsearchTimeoutException =>
//      val message = "Elastic Search operation timed out."
//      logger.error(message, e)
//      throw new EdenaDataStoreException(message, e)

    case e: ResponseException =>
      val message = "Problem with Elastic Search detected."
      logger.error(message, e)
      throw new EdenaDataStoreException(message, e)
  }

  protected def asNative(refreshPolicy: RefreshPolicy.Value) = {
    ElasticRefreshPolicy.valueOf(refreshPolicy.toString)
  }
}
