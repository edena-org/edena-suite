package org.edena.core.store.aggregation

import org.edena.core.DefaultTypes.Seq
import org.edena.core.store.Criterion

import java.time.{Duration, Instant, ZoneId, ZoneOffset}

/**
 * What to compute over the documents a criterion matches, store-side: a metric (a sum, a
 * count, ...) or a split of the documents into buckets (by term, by date, by range, by
 * filter), each bucket with its own named aggregations - so e.g. "per day, per model: the sum
 * of the cost" is a date histogram holding a terms aggregation holding a sum.
 *
 * Aggregations are named in a request (`Seq[(String, Aggregation)]`, names as
 * [[Aggregation.validName]]) and their results come back under the same names
 * ([[AggregationResult]]). The model is store-neutral; stores that support it offer
 * `aggregate` (e.g. the Elasticsearch store's, as Elasticsearch aggregations).
 *
 * Bucket counts are bounded ([[Aggregation.validate]]) and a time zone is always explicit (UTC
 * by default, never the server's). A date is a date field or, as Ada stores it, a long field of
 * epoch millis, within epoch millis' range. The date aggregations ([[DateHistogram]],
 * [[DateRanges]]) answer dates for both, but a [[Terms]] key is as the field is mapped: a date
 * of a date field, an integer of a long one.
 */
sealed trait Aggregation

/** An aggregation of a field's values. */
sealed trait FieldAggregation extends Aggregation {
  def fieldName: String
}

/**
 * One value over the documents of its scope (the whole criterion, or a bucket). Documents
 * without a value of the field don't count; a multi-valued field counts each value.
 */
sealed trait MetricAggregation extends FieldAggregation

/**
 * A metric with a single number: what a terms aggregation can be ordered by
 * ([[TermsOrder.ByMetric]]).
 */
sealed trait SingleValueMetric extends MetricAggregation

/** The sum of the values: 0 with none. Answers a [[NumberValue]]. */
final case class Sum(fieldName: String) extends SingleValueMetric

/** The least value: none with no values (dates: epoch millis). Answers a [[NumberValue]]. */
final case class Min(fieldName: String) extends SingleValueMetric

/**
 * The greatest value: none with no values (dates: epoch millis). Answers a [[NumberValue]].
 */
final case class Max(fieldName: String) extends SingleValueMetric

/** The mean of the values: none with no values. Answers a [[NumberValue]]. */
final case class Avg(fieldName: String) extends SingleValueMetric

/** The number of values (exact). Answers a [[CountValue]]. */
final case class ValueCount(fieldName: String) extends SingleValueMetric

/**
 * The number of distinct values - an estimate (Elasticsearch: HyperLogLog++), so its
 * [[CountValue]] is always `approximate`, even below the precision threshold (measured: 17,748
 * for 17,747 values).
 *
 * @param precisionThreshold
 *   below about this many values the estimate is close to exact (Elasticsearch's default 3000,
 *   at most 40,000); memory grows with it, per bucket
 */
final case class Cardinality(
  fieldName: String,
  precisionThreshold: Option[Int] = None
) extends SingleValueMetric

/** The count, min, max, mean and sum of the values in one go. Answers a [[StatsValue]]. */
final case class Stats(fieldName: String) extends MetricAggregation

/**
 * Percentiles of the values - estimates (Elasticsearch: TDigest). Answers a
 * [[PercentilesValue]].
 *
 * @param percents
 *   0 to 100, at most [[Aggregation.MaxPercents]]
 */
final case class Percentiles(
  fieldName: String,
  percents: Seq[Double]
) extends MetricAggregation

/**
 * Splits the documents of its scope into buckets, each with its own named aggregations (nested
 * bucket aggregations included). Answers a [[BucketsValue]], or a [[SingleBucketValue]] for
 * [[Filter]] and [[Missing]].
 */
sealed trait BucketAggregation extends Aggregation {
  def aggregations: Seq[(String, Aggregation)]
}

/**
 * A bucket per value of the field (keyword, numeric, date, boolean; e.g. a key of a flattened
 * field, not a text field), the top `size` by `order`. A document is in the bucket of each of
 * its values.
 *
 * @param size
 *   buckets listed, at most [[Aggregation.MaxTermsSize]]; the documents of the others are the
 *   result's `otherDocCount`
 * @param minDocCount
 *   values held by fewer documents are not listed (0 lists values no matching document holds,
 *   if the index has them)
 * @param shardSize
 *   values each shard reports (Elasticsearch's default: size x 1.5 + 10): more is more
 *   accurate over several shards, see the result's `docCountErrorUpperBound`
 * @param missingBucket
 *   also a last bucket ([[BucketKey.Missing]]) for the documents without a value, listed as the
 *   values are: if at least `minDocCount` documents have none (so not an empty one by default)
 */
final case class Terms(
  fieldName: String,
  size: Int = 10,
  order: TermsOrder = TermsOrder.CountDesc,
  minDocCount: Int = 1,
  shardSize: Option[Int] = None,
  missingBucket: Boolean = false,
  aggregations: Seq[(String, Aggregation)] = Nil
) extends BucketAggregation
    with FieldAggregation

/** The order of a terms aggregation's buckets; ties go by key, ascending. */
sealed trait TermsOrder

object TermsOrder {
  case object CountDesc extends TermsOrder
  case object CountAsc extends TermsOrder
  case object KeyAsc extends TermsOrder
  case object KeyDesc extends TermsOrder

  /**
   * By a [[SingleValueMetric]] among the terms aggregation's own aggregations, named `name`.
   */
  final case class ByMetric(
    name: String,
    descending: Boolean = true
  ) extends TermsOrder
}

/**
 * A bucket per interval of a date field: calendar days, months, ... in the time zone
 * (DST-aware), or fixed durations. Buckets are [start, next start); listed by start.
 *
 * @param timeZone
 *   the zone calendar intervals are in (an IANA zone or an offset); UTC by default. A long field
 *   of epoch millis has UTC only: Elasticsearch refuses another zone for it
 * @param minDocCount
 *   0 (default) lists empty buckets too, from the first to the last value - and over `bounds`
 * @param bounds
 *   empty buckets over this span too, with `minDocCount` 0. It does not filter: the documents
 *   outside it get their buckets too (use the criterion), so [[Aggregation.validate]] can't count
 *   them all
 */
final case class DateHistogram(
  fieldName: String,
  interval: DateInterval,
  timeZone: ZoneId = ZoneOffset.UTC,
  minDocCount: Int = 0,
  bounds: Option[(Instant, Instant)] = None,
  aggregations: Seq[(String, Aggregation)] = Nil
) extends BucketAggregation
    with FieldAggregation

sealed trait DateInterval

object DateInterval {

  /** One calendar unit: a day of 23 hours on a DST change is one day. */
  final case class Calendar(unit: CalendarUnit) extends DateInterval

  /** A fixed duration, whole seconds, e.g. 15 minutes. */
  final case class Fixed(duration: Duration) extends DateInterval
}

/**
 * A calendar unit, with its shortest length: what bounds the number of buckets over a span.
 */
sealed abstract class CalendarUnit(
  val id: String,
  val minSeconds: Long
)

object CalendarUnit {
  case object Minute extends CalendarUnit("minute", 60)
  case object Hour extends CalendarUnit("hour", 3600)
  // 23 hours on a change to daylight saving time
  case object Day extends CalendarUnit("day", 23 * 3600)
  case object Week extends CalendarUnit("week", 7 * 24 * 3600 - 3600)
  case object Month extends CalendarUnit("month", 28 * 24 * 3600 - 3600)
  case object Quarter extends CalendarUnit("quarter", 89 * 24 * 3600 - 3600)
  case object Year extends CalendarUnit("year", 365 * 24 * 3600 - 3600)
}

/**
 * A bucket per interval of a numeric field: [k x interval + offset, (k + 1) x interval +
 * offset), listed by start.
 *
 * @param minDocCount
 *   0 (default) lists empty buckets too, from the first to the last value - and over `bounds`
 * @param bounds
 *   empty buckets over this span too, with `minDocCount` 0. It does not filter: the documents
 *   outside it get their buckets too (use the criterion), so [[Aggregation.validate]] can't count
 *   them all
 */
final case class Histogram(
  fieldName: String,
  interval: Double,
  offset: Double = 0,
  minDocCount: Int = 0,
  bounds: Option[(Double, Double)] = None,
  aggregations: Seq[(String, Aggregation)] = Nil
) extends BucketAggregation
    with FieldAggregation

/**
 * A bucket per range of a numeric field, [from, to), in the given order. Ranges may overlap: a
 * document counts in each of its ranges.
 */
final case class Ranges(
  fieldName: String,
  ranges: Seq[NumberRange],
  aggregations: Seq[(String, Aggregation)] = Nil
) extends BucketAggregation
    with FieldAggregation

/**
 * [from, to) with at least one bound; at most one range of a [[Ranges]] may be open below, and
 * one open above.
 *
 * @param key
 *   the bucket's key; by default "from-to", "*" for an open bound (e.g. "10.0-20.0", "*-10.0")
 */
final case class NumberRange(
  from: Option[Double],
  to: Option[Double],
  key: Option[String] = None
) {
  def keyOrDefault: String =
    key.getOrElse(s"${from.fold("*")(_.toString)}-${to.fold("*")(_.toString)}")
}

/**
 * A bucket per range of a date field (or a long field of epoch millis), [from, to), in the
 * given order. Several ranges may be open below or above, e.g. the last 7 and the last 30 days.
 */
final case class DateRanges(
  fieldName: String,
  ranges: Seq[DateRange],
  aggregations: Seq[(String, Aggregation)] = Nil
) extends BucketAggregation
    with FieldAggregation

/**
 * [from, to) with at least one bound.
 *
 * @param key
 *   the bucket's key; by default "from-to" in ISO instants, "*" for an open bound
 */
final case class DateRange(
  from: Option[Instant],
  to: Option[Instant],
  key: Option[String] = None
) {
  def keyOrDefault: String =
    key.getOrElse(s"${from.fold("*")(_.toString)}-${to.fold("*")(_.toString)}")
}

/**
 * A bucket per named criterion, in the given order; a document counts in each criterion it
 * matches.
 *
 * @param otherBucket
 *   also a last bucket, so named, for the documents matching none
 */
final case class Filters(
  filters: Seq[(String, Criterion)],
  otherBucket: Option[String] = None,
  aggregations: Seq[(String, Aggregation)] = Nil
) extends BucketAggregation

/**
 * One bucket: the documents of the scope that match the criterion. Answers a
 * [[SingleBucketValue]].
 */
final case class Filter(
  criterion: Criterion,
  aggregations: Seq[(String, Aggregation)] = Nil
) extends BucketAggregation

/**
 * One bucket: the documents of the scope without a value of the field. Answers a
 * [[SingleBucketValue]].
 */
final case class Missing(
  fieldName: String,
  aggregations: Seq[(String, Aggregation)] = Nil
) extends BucketAggregation
    with FieldAggregation

object Aggregation {

  /**
   * Buckets one request may produce by default; Elasticsearch refuses more than 65,536
   * (`search.max_buckets`).
   */
  val DefaultMaxBuckets = 50000

  val MaxTermsSize = 10000
  val MaxRanges = 1000
  val MaxFilters = 1000
  val MaxPercents = 100
  val MaxPrecisionThreshold = 40000
  val MaxNameLength = 64

  private val namePattern = "[A-Za-z][A-Za-z0-9_]*".r

  /** A letter, then letters, digits and underscores; at most [[MaxNameLength]]. */
  def validName(name: String): Boolean =
    name.length <= MaxNameLength && namePattern.matches(name)

  /**
   * Checks a request before it reaches a store: names (valid, unique per level), sizes and
   * bounds, terms orders (naming a single-value metric of the same terms aggregation), dates
   * within epoch millis' range, and the buckets the request may produce: at most `maxBuckets`.
   * The buckets of a histogram follow the data, which can't be told in advance: it counts its
   * buckets over its bounds, or as a single bucket without bounds (so what it holds and what is
   * beside it is still checked), and the store enforces its own limit. The message names the
   * aggregation, by its path (`perDay.perModel`).
   */
  def validate(
    aggregations: Seq[(String, Aggregation)],
    maxBuckets: Int = DefaultMaxBuckets
  ): Either[String, Unit] =
    for {
      _ <- validateLevel("", aggregations)
      _ <- countBuckets(aggregations) match {
        case (count, complete) if count > maxBuckets =>
          val buckets =
            if (count == Long.MaxValue) "more than 9 * 10^18 buckets"
            else if (complete) s"up to $count buckets"
            else s"$count buckets or more (a histogram counted over its bounds, or as one bucket without)"

          Left(
            s"The aggregations may produce $buckets, more than the $maxBuckets allowed in one request."
          )
        case _ =>
          Right(())
      }
    } yield ()

  /**
   * The most buckets the aggregations may produce (bucket counts multiply down a nesting; at
   * most `Long.MaxValue`), if that can be told in advance: not with a histogram or a date
   * histogram, whose buckets follow the data (bounds only add empty ones).
   */
  def maxBucketCount(aggregations: Seq[(String, Aggregation)]): Option[Long] =
    countBuckets(aggregations) match {
      case (count, true) => Some(count)
      case _             => None
    }

  // The most buckets that can be told in advance, and whether that is all of them: a histogram counts its buckets over
  // its bounds, or one without bounds (it has at least one for any document), and makes the count incomplete, as the
  // documents outside the bounds get their buckets too (Elasticsearch's extended_bounds). The count stops at
  // Long.MaxValue, rather than wrapping to a small or negative number that passes the check.
  private def countBuckets(aggregations: Seq[(String, Aggregation)]): (Long, Boolean) =
    aggregations.foldLeft((0L, true)) {
      case (result, (_, _: MetricAggregation)) =>
        result

      case ((total, complete), (_, bucketing: BucketAggregation)) =>
        val (ownCount, ownComplete) = ownBuckets(bucketing)
        val (inner, innerComplete) = countBuckets(bucketing.aggregations)

        (
          plus(total, plus(ownCount, times(ownCount, inner))),
          complete && ownComplete && innerComplete
        )
    }

  // of non-negative numbers, at most Long.MaxValue
  private def plus(
    a: Long,
    b: Long
  ): Long =
    if (a > Long.MaxValue - b) Long.MaxValue else a + b

  private def times(
    a: Long,
    b: Long
  ): Long =
    if (a == 0 || b == 0) 0L else if (a > Long.MaxValue / b) Long.MaxValue else a * b

  // the aggregation's own buckets, and whether that is all of them
  private def ownBuckets(aggregation: BucketAggregation): (Long, Boolean) =
    aggregation match {
      case a: Terms =>
        (a.size.toLong + (if (a.missingBucket) 1 else 0), true)

      case a: DateHistogram =>
        val overBounds = a.bounds.map { case (from, to) =>
          val seconds = Math.max(0L, to.getEpochSecond - from.getEpochSecond)
          val unitSeconds = a.interval match {
            case DateInterval.Calendar(unit)  => unit.minSeconds
            case DateInterval.Fixed(duration) => Math.max(1L, duration.getSeconds)
          }
          // a span starting mid-interval touches one more
          plus(seconds / unitSeconds, 2)
        }
        (overBounds.getOrElse(1L), false)

      case a: Histogram =>
        val overBounds = a.bounds.map { case (from, to) =>
          // a Double beyond the Longs converts to Long.MaxValue
          plus((Math.max(0d, to - from) / a.interval).ceil.toLong, 1)
        }
        (overBounds.getOrElse(1L), false)

      case a: Ranges =>
        (a.ranges.size.toLong, true)

      case a: DateRanges =>
        (a.ranges.size.toLong, true)

      case a: Filters =>
        (a.filters.size.toLong + a.otherBucket.size, true)

      case _: Filter | _: Missing =>
        (1L, true)
    }

  private def validateLevel(
    path: String,
    aggregations: Seq[(String, Aggregation)]
  ): Either[String, Unit] = {
    val names = aggregations.map(_._1)
    val duplicates = names.diff(names.distinct).distinct

    if (names.exists(!validName(_)))
      Left(
        s"Aggregation names must start with a letter and hold only letters, digits and underscores, at most " +
          s"$MaxNameLength characters: ${names.filterNot(validName).map(name => s"'${pathOf(path, name)}'").mkString(", ")}."
      )
    else if (duplicates.nonEmpty)
      Left(
        s"Aggregation names must be unique per level: ${duplicates.map(d => s"'${pathOf(path, d)}'").mkString(", ")}."
      )
    else
      aggregations.foldLeft[Either[String, Unit]](Right(())) {
        case (result, (name, aggregation)) =>
          result.flatMap(_ => validateOne(pathOf(path, name), aggregation))
      }
  }

  private def pathOf(
    path: String,
    name: String
  ) =
    if (path.isEmpty) name else s"$path.$name"

  private def validateOne(
    path: String,
    aggregation: Aggregation
  ): Either[String, Unit] = {
    def fail(message: String) = Left(s"Aggregation '$path': $message")
    def ok = Right(())

    val own: Either[String, Unit] = aggregation match {
      case a: FieldAggregation if a.fieldName.trim.isEmpty =>
        fail("a field name is required.")

      case a: Cardinality
          if a.precisionThreshold.exists(t => t < 0 || t > MaxPrecisionThreshold) =>
        fail(s"the precision threshold must be from 0 to $MaxPrecisionThreshold.")

      case a: Percentiles if a.percents.isEmpty || a.percents.size > MaxPercents =>
        fail(s"from 1 to $MaxPercents percents are required.")

      case a: Percentiles if a.percents.exists(p => p.isNaN || p < 0 || p > 100) =>
        fail("percents must be from 0 to 100.")

      case _: MetricAggregation =>
        ok

      case a: Terms if a.size < 1 || a.size > MaxTermsSize =>
        fail(s"the size must be from 1 to $MaxTermsSize.")

      case a: Terms if a.minDocCount < 0 =>
        fail("the minimum document count must not be negative.")

      case a: Terms if a.shardSize.exists(_ < a.size) =>
        fail("the shard size must not be less than the size.")

      case Terms(_, _, TermsOrder.ByMetric(name, _), _, _, _, aggregations) =>
        aggregations.find(_._1 == name).map(_._2) match {
          case Some(_: SingleValueMetric) => ok
          case Some(_) =>
            fail(
              s"ordered by '$name', which is not a single-value metric (a sum, min, max, avg, count)."
            )
          case None => fail(s"ordered by '$name', which is none of its aggregations.")
        }

      case _: Terms =>
        ok

      case a: DateHistogram if a.minDocCount < 0 =>
        fail("the minimum document count must not be negative.")

      case DateHistogram(_, DateInterval.Fixed(duration), _, _, _, _)
          if duration.isNegative || duration.getSeconds < 1 || duration.getNano != 0 =>
        fail("a fixed interval must be whole seconds, at least one.")

      case DateHistogram(_, _, _, _, Some((from, to)), _) if !from.isBefore(to) =>
        fail("the bounds' start must be before their end.")

      case DateHistogram(_, _, _, _, Some((from, to)), _) if !inEpochMillis(from) || !inEpochMillis(to) =>
        fail("the bounds must be within epoch millis' range.")

      case _: DateHistogram =>
        ok

      case a: Histogram if a.interval.isNaN || a.interval <= 0 || a.interval.isInfinite =>
        fail("the interval must be positive.")

      case a: Histogram if a.offset.isNaN || a.offset.isInfinite =>
        fail("the offset must be a number.")

      case a: Histogram if a.minDocCount < 0 =>
        fail("the minimum document count must not be negative.")

      case Histogram(_, _, _, _, Some((from, to)), _) if !(from < to) =>
        fail("the bounds' start must be before their end.")

      case _: Histogram =>
        ok

      case a: Ranges =>
        validateRanges(
          a.ranges.map(r => (r.from, r.to, r.keyOrDefault)),
          (
            from: Double,
            to: Double
          ) => from < to,
          allowSeveralOpen = false
        ).left.map(m => s"Aggregation '$path': $m")

      case a: DateRanges =>
        validateRanges(
          a.ranges.map(r => (r.from, r.to, r.keyOrDefault)),
          (
            from: Instant,
            to: Instant
          ) => from.isBefore(to),
          allowSeveralOpen = true
        ).left.map(m => s"Aggregation '$path': $m")

      case a: Filters if a.filters.isEmpty || a.filters.size > MaxFilters =>
        fail(s"from 1 to $MaxFilters filters are required.")

      case a: Filters =>
        val keys = a.filters.map(_._1) ++ a.otherBucket
        val duplicates = keys.diff(keys.distinct).distinct
        if (keys.exists(_.trim.isEmpty))
          fail("filter names must not be empty.")
        else if (duplicates.nonEmpty)
          fail(s"filter names must be unique: ${duplicates.mkString(", ")}.")
        else
          ok

      case _: Filter | _: Missing =>
        ok
    }

    aggregation match {
      case bucketing: BucketAggregation =>
        own.flatMap(_ => validateLevel(path, bucketing.aggregations))
      case _ => own
    }
  }

  private def validateRanges[T](
    ranges: Seq[(Option[T], Option[T], String)],
    ordered: (T, T) => Boolean,
    allowSeveralOpen: Boolean
  ): Either[String, Unit] = {
    val keys = ranges.map(_._3)
    val duplicates = keys.diff(keys.distinct).distinct
    val openBelow = ranges.count(r => r._1.isEmpty)
    val openAbove = ranges.count(r => r._2.isEmpty)

    if (ranges.isEmpty || ranges.size > MaxRanges)
      Left(s"from 1 to $MaxRanges ranges are required.")
    else if (ranges.exists(r => r._1.isEmpty && r._2.isEmpty))
      Left("a range needs a bound.")
    else if (
      ranges.exists { case (from, to, _) =>
        from.isDefined && to.isDefined && !ordered(from.get, to.get)
      }
    )
      Left("a range's start must be before its end.")
    else if (
      ranges.exists { case (from, to, _) => (from.toSeq ++ to.toSeq).exists(isNotFinite) }
    )
      Left("range bounds must be finite numbers, or dates within epoch millis' range.")
    else if (!allowSeveralOpen && (openBelow > 1 || openAbove > 1))
      Left("at most one range may be open below, and one open above.")
    else if (keys.exists(_.trim.isEmpty))
      Left("range keys must not be empty.")
    else if (duplicates.nonEmpty)
      Left(s"range keys must be unique: ${duplicates.mkString(", ")}.")
    else
      Right(())
  }

  private def isNotFinite(value: Any): Boolean =
    value match {
      case d: Double  => d.isNaN || d.isInfinite
      case i: Instant => !inEpochMillis(i)
      case _          => false
    }

  // what a store takes as epoch millis (a long), e.g. not Instant.MAX
  private val MinEpochMillis = Instant.ofEpochMilli(Long.MinValue)
  private val MaxEpochMillis = Instant.ofEpochMilli(Long.MaxValue)

  private def inEpochMillis(instant: Instant): Boolean =
    !instant.isBefore(MinEpochMillis) && !instant.isAfter(MaxEpochMillis)
}
