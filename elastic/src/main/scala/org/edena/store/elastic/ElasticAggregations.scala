package org.edena.store.elastic

import com.sksamuel.elastic4s.requests.searches.DateHistogramInterval
import com.sksamuel.elastic4s.requests.searches.aggs.{
  AbstractAggregation,
  AvgAggregation,
  CardinalityAggregation,
  DateHistogramAggregation,
  DoubleExtendedBounds,
  FilterAggregation,
  HistogramAggregation,
  KeyedFiltersAggregation,
  LongExtendedBounds,
  MaxAggregation,
  MinAggregation,
  MissingAggregation,
  PercentilesAggregation,
  RangeAggregation,
  StatsAggregation,
  SumAggregation,
  TermsAggregation,
  TermsOrder => ElasticTermsOrder,
  ValueCountAggregation
}
import com.sksamuel.elastic4s.requests.searches.queries.Query
import com.sksamuel.elastic4s.requests.searches.queries.matches.MatchAllQuery
import org.edena.core.DefaultTypes.Seq
import org.edena.core.store.aggregation._
import org.edena.core.store.{Criterion, EdenaDataStoreException}

import java.time.{Instant, ZoneId, ZoneOffset}
import java.util.SimpleTimeZone
import scala.jdk.CollectionConverters._

/**
 * Edena's aggregations ([[Aggregation]]) as Elasticsearch aggregations, and Elasticsearch's
 * answer as typed values ([[AggregationValue]]). Pure: the store runs the request
 * ([[ElasticReadonlyStoreExtra.aggregate]]).
 *
 * The translation:
 *   - a terms aggregation's missing bucket is a sibling `missing` aggregation (named
 *     `<name>-missing`, a name no request can use) with the same aggregations, answered as the
 *     last bucket if it has the terms' minimum of documents - Elasticsearch's own `missing`
 *     setting would give it the key of a value;
 *   - ties of a terms order go by key, so the listed buckets are stable;
 *   - ranges carry their keys, so buckets are answered in the requested order whatever order
 *     Elasticsearch uses;
 *   - a date histogram's time zone is sent unless it's UTC (Elasticsearch's default too), and
 *     its bounds are [from, to);
 *   - dates may be date fields or long fields of epoch millis (e.g. Ada's): date ranges are a
 *     `range` aggregation with its bounds in epoch millis, which both take, and a date histogram
 *     in UTC works on both (Elasticsearch refuses any time zone, even UTC, for a long field);
 *   - criteria are translated by the store, exactly as for `find` and `count`.
 */
object ElasticAggregations {

  private[elastic] val MissingSuffix = "-missing"

  private val Utc = "UTC"

  // the bounds of all the values of a long (and so of a date): from is inclusive, to (2^63) exclusive
  private val LeastBound = Long.MinValue.toDouble
  private val GreatestBound = Long.MaxValue.toDouble

  /**
   * @param toQuery
   *   the store's criterion translation
   * @param toFieldName
   *   the store's field names in the index (e.g. a JSON store's renamed id)
   */
  def toElastic(
    aggregations: Seq[(String, Aggregation)],
    toQuery: Criterion => Option[Query],
    toFieldName: String => String = identity
  ): Seq[AbstractAggregation] =
    aggregations.flatMap { case (name, aggregation) =>
      toElastic(name, aggregation, toQuery, toFieldName)
    }

  private def toElastic(
    name: String,
    aggregation: Aggregation,
    toQuery: Criterion => Option[Query],
    toFieldName: String => String
  ): Seq[AbstractAggregation] = {
    def subs(aggregations: Seq[(String, Aggregation)]) =
      toElastic(aggregations, toQuery, toFieldName)
    def field(name: String) = Some(toFieldName(name))

    aggregation match {
      case Sum(fieldName) =>
        List(SumAggregation(name, field = field(fieldName)))

      case Min(fieldName) =>
        List(MinAggregation(name, field = field(fieldName)))

      case Max(fieldName) =>
        List(MaxAggregation(name, field = field(fieldName)))

      case Avg(fieldName) =>
        List(AvgAggregation(name, field = field(fieldName)))

      case ValueCount(fieldName) =>
        List(ValueCountAggregation(name, field = field(fieldName)))

      case Cardinality(fieldName, precisionThreshold) =>
        List(
          CardinalityAggregation(
            name,
            field = field(fieldName),
            precisionThreshold = precisionThreshold.map(_.toLong)
          )
        )

      case Stats(fieldName) =>
        List(StatsAggregation(name, field = field(fieldName)))

      case Percentiles(fieldName, percents) =>
        List(
          PercentilesAggregation(
            name,
            field = field(fieldName),
            percents = percents.distinct,
            keyed = Some(false)
          )
        )

      case a: Terms =>
        val terms = TermsAggregation(
          name,
          field = field(a.fieldName),
          size = Some(a.size),
          minDocCount = Some(a.minDocCount.toLong),
          shardSize = a.shardSize,
          orders = termsOrders(a.order),
          subaggs = subs(a.aggregations)
        )
        val missing =
          if (a.missingBucket)
            List(
              MissingAggregation(
                name + MissingSuffix,
                field(a.fieldName),
                subs(a.aggregations)
              )
            )
          else Nil

        terms :: missing

      case a: DateHistogram =>
        val (calendar, fixed) = a.interval match {
          case DateInterval.Calendar(unit) =>
            (Some(DateHistogramInterval.fromString(unit.id)), None)
          case DateInterval.Fixed(duration) =>
            (None, Some(DateHistogramInterval.seconds(duration.getSeconds)))
        }

        List(
          DateHistogramAggregation(
            name,
            calendarInterval = calendar,
            fixedInterval = fixed,
            minDocCount = Some(a.minDocCount.toLong),
            // not sent for UTC (Elasticsearch's default): a long field of epoch millis takes none
            timeZone = Some(timeZoneId(a.timeZone))
              .filter(_ != Utc)
              .map(new SimpleTimeZone(0, _)),
            field = field(a.fieldName),
            // extended bounds are inclusive: the last millisecond before the end
            extendedBounds = a.bounds.map { case (from, to) =>
              LongExtendedBounds(from.toEpochMilli, to.toEpochMilli - 1)
            },
            subaggs = subs(a.aggregations)
          )
        )

      case a: Histogram =>
        List(
          HistogramAggregation(
            name,
            field = field(a.fieldName),
            interval = Some(a.interval),
            offset = if (a.offset != 0) Some(a.offset) else None,
            minDocCount = Some(a.minDocCount.toLong),
            extendedBounds = a.bounds.map { case (from, to) =>
              DoubleExtendedBounds(from, Math.nextDown(to))
            },
            subaggs = subs(a.aggregations)
          )
        )

      case a: Ranges =>
        val closed = a.ranges.collect { case r @ NumberRange(Some(from), Some(to), _) =>
          (Some(r.keyOrDefault), from, to)
        }
        val openBelow = a.ranges.collectFirst { case r @ NumberRange(None, Some(to), _) =>
          (Some(r.keyOrDefault), to)
        }
        val openAbove = a.ranges.collectFirst { case r @ NumberRange(Some(from), None, _) =>
          (Some(r.keyOrDefault), from)
        }

        // elastic4s' naming: "unboundedTo" is a range with only an end, "unboundedFrom" one with only a start
        List(
          RangeAggregation(
            name,
            field = field(a.fieldName),
            keyed = Some(false),
            ranges = closed,
            unboundedTo = openBelow,
            unboundedFrom = openAbove,
            subaggs = subs(a.aggregations)
          )
        )

      case a: DateRanges =>
        // a range aggregation with its bounds in epoch millis: a date field of any format and a long field of epoch
        // millis both take it, while a date_range's bounds are read by the field's date format
        def millis(at: Instant) = at.toEpochMilli.toDouble

        val closed = a.ranges.collect { case r @ DateRange(Some(from), Some(to), _) =>
          (Some(r.keyOrDefault), millis(from), millis(to))
        }
        val openBelow = a.ranges.collect { case r @ DateRange(None, Some(to), _) =>
          (Some(r.keyOrDefault), millis(to))
        }
        val openAbove = a.ranges.collect { case r @ DateRange(Some(from), None, _) =>
          (Some(r.keyOrDefault), millis(from))
        }

        // elastic4s has one range open below and one open above: a further one gets the bound no value is beyond
        List(
          RangeAggregation(
            name,
            field = field(a.fieldName),
            keyed = Some(false),
            ranges = closed ++
              openBelow.drop(1).map { case (key, to) => (key, LeastBound, to) } ++
              openAbove.drop(1).map { case (key, from) => (key, from, GreatestBound) },
            unboundedTo = openBelow.headOption,
            unboundedFrom = openAbove.headOption,
            subaggs = subs(a.aggregations)
          )
        )

      case a: Filters =>
        List(
          KeyedFiltersAggregation(
            name,
            filters = a.filters.map { case (key, criterion) =>
              (key, queryOf(criterion, toQuery))
            },
            otherBucket = a.otherBucket.map(_ => true),
            otherBucketKey = a.otherBucket,
            subaggs = subs(a.aggregations)
          )
        )

      case a: Filter =>
        List(FilterAggregation(name, queryOf(a.criterion, toQuery), subs(a.aggregations)))

      case a: Missing =>
        List(MissingAggregation(name, field(a.fieldName), subs(a.aggregations)))
    }
  }

  private def queryOf(
    criterion: Criterion,
    toQuery: Criterion => Option[Query]
  ): Query =
    toQuery(criterion).getOrElse(MatchAllQuery())

  private def termsOrders(order: TermsOrder): Seq[ElasticTermsOrder] = {
    val byKey = ElasticTermsOrder("_key", asc = true)

    order match {
      case TermsOrder.CountDesc => List(ElasticTermsOrder("_count", asc = false), byKey)
      case TermsOrder.CountAsc  => List(ElasticTermsOrder("_count", asc = true), byKey)
      case TermsOrder.KeyAsc    => List(byKey)
      case TermsOrder.KeyDesc   => List(ElasticTermsOrder("_key", asc = false))
      case TermsOrder.ByMetric(metric, descending) =>
        List(ElasticTermsOrder(metric, asc = !descending), byKey)
    }
  }

  // Elasticsearch takes an IANA zone or an offset; never java.util.TimeZone's ids ("GMT+05:30") or its silent GMT
  // for an id it doesn't know
  private[elastic] def timeZoneId(zone: ZoneId): String =
    zone.normalized() match {
      case ZoneOffset.UTC     => Utc
      case offset: ZoneOffset => offset.getId
      case region             => region.getId
    }

  // ---------------- the answer ----------------

  /**
   * The values of the requested aggregations from Elasticsearch's `aggregations` (as parsed:
   * maps, sequences and numbers, Scala's or Java's).
   */
  def parse(
    aggregations: Seq[(String, Aggregation)],
    raw: collection.Map[String, Any]
  ): Map[String, AggregationValue] =
    aggregations.map { case (name, aggregation) =>
      name -> parseOne(name, aggregation, raw)
    }.toMap

  private def parseOne(
    name: String,
    aggregation: Aggregation,
    parent: collection.Map[String, Any]
  ): AggregationValue = {
    def fail(problem: String) =
      throw new EdenaDataStoreException(
        s"Unexpected Elasticsearch answer for the aggregation '$name': $problem."
      )

    val data = parent.get(name).flatMap(asMap).getOrElse(fail("missing"))

    def number(key: String): Option[Double] = data.get(key).flatMap(asDouble)
    def long(key: String): Long = data.get(key).flatMap(asLong).getOrElse(fail(s"no '$key'"))
    def bucketList: Seq[collection.Map[String, Any]] =
      data
        .get("buckets")
        .map(asSeq)
        .getOrElse(fail("no buckets"))
        .map(asMap(_).getOrElse(fail("a bucket is no object")))

    def bucketValues(
      bucket: collection.Map[String, Any],
      aggregations: Seq[(String, Aggregation)]
    ) = parse(aggregations, bucket)

    // the ranges' buckets in the requested order, found by their keys (each key is a range's asString)
    def rangeBuckets(
      keys: Seq[BucketKey],
      aggregations: Seq[(String, Aggregation)]
    ) = {
      val byKey = bucketList
        .map(bucket =>
          bucket
            .get("key")
            .map(_.toString)
            .getOrElse(fail("a range without a key")) -> bucket
        )
        .toMap

      BucketsValue(
        keys.map { key =>
          val bucket = byKey.getOrElse(key.asString, fail(s"no range '${key.asString}'"))
          Bucket(key, longOf(bucket, "doc_count", fail), bucketValues(bucket, aggregations))
        }
      )
    }

    aggregation match {
      case _: Sum =>
        NumberValue(Some(number("value").getOrElse(0d)))

      case _: Min | _: Max | _: Avg =>
        NumberValue(number("value"))

      case _: ValueCount =>
        CountValue(long("value"), approximate = false)

      case _: Cardinality =>
        CountValue(long("value"), approximate = true)

      case _: Stats =>
        val count = long("count")
        StatsValue(
          count,
          if (count > 0) number("min") else None,
          if (count > 0) number("max") else None,
          if (count > 0) number("avg") else None,
          number("sum").getOrElse(0d)
        )

      case a: Percentiles =>
        // keyed: false - [{"key": 50.0, "value": 12.5}, ...]
        val byPercent = data
          .get("values")
          .map(asSeq)
          .getOrElse(fail("no values"))
          .flatMap(asMap)
          .flatMap(entry =>
            entry.get("key").flatMap(asDouble).map(_ -> entry.get("value").flatMap(asDouble))
          )
          .toMap

        PercentilesValue(a.percents.map(percent => percent -> byPercent.get(percent).flatten))

      case a: Terms =>
        val listed = bucketList.map { bucket =>
          Bucket(
            termKey(bucket, fail),
            longOf(bucket, "doc_count", fail),
            bucketValues(bucket, a.aggregations)
          )
        }
        // listed as the values are: with at least the minimum of documents
        val missing =
          if (a.missingBucket) {
            val bucket = parent
              .get(name + MissingSuffix)
              .flatMap(asMap)
              .getOrElse(fail("no missing bucket"))
            val docCount = longOf(bucket, "doc_count", fail)

            if (docCount >= a.minDocCount)
              List(Bucket(BucketKey.Missing, docCount, bucketValues(bucket, a.aggregations)))
            else Nil
          } else Nil

        BucketsValue(
          listed ++ missing,
          otherDocCount = data.get("sum_other_doc_count").flatMap(asLong).getOrElse(0L),
          docCountErrorUpperBound =
            data.get("doc_count_error_upper_bound").flatMap(asLong).getOrElse(0L)
        )

      case a: DateHistogram =>
        BucketsValue(
          bucketList.map { bucket =>
            val start =
              bucket.get("key").flatMap(asLong).getOrElse(fail("a bucket without a key"))
            Bucket(
              BucketKey.Date(Instant.ofEpochMilli(start)),
              longOf(bucket, "doc_count", fail),
              bucketValues(bucket, a.aggregations)
            )
          }
        )

      case a: Histogram =>
        BucketsValue(
          bucketList.map { bucket =>
            val start =
              bucket.get("key").flatMap(asDouble).getOrElse(fail("a bucket without a key"))
            Bucket(
              BucketKey.Decimal(start),
              longOf(bucket, "doc_count", fail),
              bucketValues(bucket, a.aggregations)
            )
          }
        )

      case a: Ranges =>
        rangeBuckets(
          a.ranges.map(range => BucketKey.Range(range.keyOrDefault, range.from, range.to)),
          a.aggregations
        )

      case a: DateRanges =>
        rangeBuckets(
          a.ranges.map(range => BucketKey.DateRange(range.keyOrDefault, range.from, range.to)),
          a.aggregations
        )

      case a: Filters =>
        // keyed: {"buckets": {"<name>": {...}, ...}}
        val byName = data.get("buckets").flatMap(asMap).getOrElse(fail("no buckets"))

        BucketsValue(
          (a.filters.map(_._1) ++ a.otherBucket).map { key =>
            val bucket = byName.get(key).flatMap(asMap).getOrElse(fail(s"no filter '$key'"))
            Bucket(
              BucketKey.Named(key),
              longOf(bucket, "doc_count", fail),
              bucketValues(bucket, a.aggregations)
            )
          }
        )

      case a: Filter =>
        SingleBucketValue(long("doc_count"), bucketValues(data, a.aggregations))

      case a: Missing =>
        SingleBucketValue(long("doc_count"), bucketValues(data, a.aggregations))
    }
  }

  // a terms bucket's key: Elasticsearch answers a string for keyword (and ip) fields, a number for numeric ones, and a
  // number with its text for dates ("2026-11-26T00:00:00.000Z") and booleans (1 / "true")
  private def termKey(
    bucket: collection.Map[String, Any],
    fail: String => Nothing
  ): BucketKey =
    (bucket.get("key"), bucket.get("key_as_string").map(_.toString)) match {
      case (Some(text: String), _) =>
        BucketKey.Text(text)

      case (Some(_: Number), Some("true")) =>
        BucketKey.Bool(true)

      case (Some(_: Number), Some("false")) =>
        BucketKey.Bool(false)

      case (Some(number: Number), Some(_)) =>
        BucketKey.Date(Instant.ofEpochMilli(number.longValue))

      case (
            Some(
              number @ (_: java.lang.Integer | _: java.lang.Long | _: java.lang.Short |
              _: java.math.BigInteger)
            ),
            None
          ) =>
        BucketKey.Integer(number.asInstanceOf[Number].longValue)

      case (Some(number: Number), None) =>
        BucketKey.Decimal(number.doubleValue)

      case (Some(other: Boolean), _) =>
        BucketKey.Bool(other)

      case (other, _) =>
        fail(s"a bucket key $other")
    }

  private def longOf(
    map: collection.Map[String, Any],
    key: String,
    fail: String => Nothing
  ): Long =
    map.get(key).flatMap(asLong).getOrElse(fail(s"no '$key'"))

  private def asMap(value: Any): Option[collection.Map[String, Any]] =
    value match {
      case map: collection.Map[_, _] => Some(map.asInstanceOf[collection.Map[String, Any]])
      case map: java.util.Map[_, _] =>
        Some(map.asScala.asInstanceOf[collection.Map[String, Any]])
      case _ => None
    }

  private def asSeq(value: Any): Seq[Any] =
    value match {
      case seq: Iterable[_]        => seq.toList
      case list: java.util.List[_] => list.asScala.toList
      case _                       => Nil
    }

  private def asDouble(value: Any): Option[Double] =
    value match {
      case number: Number => Some(number.doubleValue)
      case _              => None
    }

  private def asLong(value: Any): Option[Long] =
    value match {
      case number: Number => Some(number.longValue)
      case _              => None
    }
}
