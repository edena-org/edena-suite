package org.edena.core.store.aggregation

import org.edena.core.DefaultTypes.Seq

import java.time.Instant

/**
 * Named aggregation values, with typed lookups: a name that is missing or answers another kind
 * of value is `None` (or empty).
 */
trait AggregationValues {

  def values: Map[String, AggregationValue]

  /** A [[NumberValue]]'s number (none for a min / max / avg over no values). */
  def number(name: String): Option[Double] =
    values.get(name).collect { case NumberValue(value) => value }.flatten

  def count(name: String): Option[Long] =
    values.get(name).collect { case CountValue(value, _) => value }

  def stats(name: String): Option[StatsValue] =
    values.get(name).collect { case value: StatsValue => value }

  def percentiles(name: String): Option[PercentilesValue] =
    values.get(name).collect { case value: PercentilesValue => value }

  def buckets(name: String): Seq[Bucket] =
    values.get(name).collect { case value: BucketsValue => value.buckets }.getOrElse(Nil)

  def bucketsValue(name: String): Option[BucketsValue] =
    values.get(name).collect { case value: BucketsValue => value }

  def single(name: String): Option[SingleBucketValue] =
    values.get(name).collect { case value: SingleBucketValue => value }
}

/**
 * The answer of an aggregation request.
 *
 * @param docCount
 *   the documents the criterion matches (exact)
 * @param values
 *   each requested aggregation's value, by its name
 */
final case class AggregationResult(
  docCount: Long,
  values: Map[String, AggregationValue]
) extends AggregationValues

sealed trait AggregationValue

/** A sum, min, max or avg. */
final case class NumberValue(value: Option[Double]) extends AggregationValue

/** A value count (exact) or a cardinality (`approximate`). */
final case class CountValue(
  value: Long,
  approximate: Boolean
) extends AggregationValue

/** `min`, `max` and `avg` are none with no values (`count` 0); `sum` is then 0. */
final case class StatsValue(
  count: Long,
  min: Option[Double],
  max: Option[Double],
  avg: Option[Double],
  sum: Double
) extends AggregationValue

/**
 * Each requested percent with its value (none with no values), in the requested order; always
 * estimates.
 */
final case class PercentilesValue(values: Seq[(Double, Option[Double])])
    extends AggregationValue {
  def approximate: Boolean = true
}

/**
 * The buckets of a [[BucketAggregation]] that has several.
 *
 * @param otherDocCount
 *   terms: the documents in the values not listed (beyond the size)
 * @param docCountErrorUpperBound
 *   terms: how far a listed count may be off, at most (several shards' top lists missed a
 *   value); 0 = exact, -1 = unknown: Elasticsearch can't bound it for terms ordered by ascending
 *   count or by a metric, so the listed values and counts may be off
 */
final case class BucketsValue(
  buckets: Seq[Bucket],
  otherDocCount: Long = 0,
  docCountErrorUpperBound: Long = 0
) extends AggregationValue {

  /** Whether the counts may be off: an error bound above 0, or an unknown one (-1). */
  def approximate: Boolean = docCountErrorUpperBound != 0
}

/** A [[Filter]]'s or [[Missing]]'s one bucket. */
final case class SingleBucketValue(
  docCount: Long,
  values: Map[String, AggregationValue]
) extends AggregationValue
    with AggregationValues

final case class Bucket(
  key: BucketKey,
  docCount: Long,
  values: Map[String, AggregationValue]
) extends AggregationValues

/**
 * A bucket's key, by the aggregation and the field: a term (text, integer, decimal, boolean or
 * date), a histogram's start, a range, a filter's name, or the missing bucket of a terms
 * aggregation.
 */
sealed trait BucketKey {

  /**
   * The key as text: an ISO instant for a date, "true" / "false", a range's or filter's key,
   * "" for missing.
   */
  def asString: String
}

object BucketKey {

  final case class Text(value: String) extends BucketKey {
    override def asString: String = value
  }

  final case class Integer(value: Long) extends BucketKey {
    override def asString: String = value.toString
  }

  final case class Decimal(value: Double) extends BucketKey {
    override def asString: String = value.toString
  }

  final case class Bool(value: Boolean) extends BucketKey {
    override def asString: String = value.toString
  }

  /** A date term, or a date histogram's bucket start. */
  final case class Date(value: Instant) extends BucketKey {
    override def asString: String = value.toString
  }

  /** A numeric range, its bounds as requested. */
  final case class Range(
    key: String,
    from: Option[Double],
    to: Option[Double]
  ) extends BucketKey {
    override def asString: String = key
  }

  final case class DateRange(
    key: String,
    from: Option[Instant],
    to: Option[Instant]
  ) extends BucketKey {
    override def asString: String = key
  }

  /** A filter's name, or the other bucket's of a [[Filters]]. */
  final case class Named(name: String) extends BucketKey {
    override def asString: String = name
  }

  /** The documents without a value, of a terms aggregation with `missingBucket`. */
  case object Missing extends BucketKey {
    override def asString: String = ""
  }
}
