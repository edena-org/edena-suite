package org.edena.store.elastic.aggregation

import com.sksamuel.elastic4s.ElasticDsl
import com.sksamuel.elastic4s.handlers.JacksonSupport
import com.sksamuel.elastic4s.requests.searches.SearchBodyBuilderFn
import com.sksamuel.elastic4s.requests.searches.queries.Query
import com.sksamuel.elastic4s.requests.searches.term.TermQuery
import org.edena.core.store.Criterion._
import org.edena.core.store.aggregation._
import org.edena.core.store.{Criterion, EdenaDataStoreException, EqualsCriterion, NoCriterion}
import org.edena.store.elastic.ElasticAggregations
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.{Duration, Instant, ZoneId, ZoneOffset}

/**
 * Edena's aggregations without Elasticsearch: the checks before a request, the request
 * Elasticsearch gets, and the typed values read from its answer (answers as Elasticsearch 8.19
 * gives them).
 */
class ElasticAggregationsTest extends AnyFlatSpec with Matchers {

  private val t0 = Instant.parse("2026-11-01T00:00:00Z")

  // the store's translation, simplified: equality only
  private def toQuery(criterion: Criterion): Option[Query] =
    criterion match {
      case NoCriterion                   => None
      case EqualsCriterion(field, value) => Some(TermQuery(field, value))
      case other                         => fail(s"unexpected criterion $other")
    }

  private def requestJson(
    aggregations: Seq[(String, Aggregation)],
    toFieldName: String => String = identity
  ): Map[String, Any] = {
    val request = ElasticDsl
      .search("calls")
      .size(0)
      .aggs(ElasticAggregations.toElastic(aggregations, toQuery, toFieldName))
    JacksonSupport.mapper.readValue[Map[String, Any]](SearchBodyBuilderFn(request).string)
  }

  private def at(
    json: Any,
    path: String*
  ): Any =
    path.foldLeft(json) {
      case (map: collection.Map[_, _], key) =>
        map.asInstanceOf[collection.Map[String, Any]](key)
      case (seq: collection.Seq[_], index) => seq(index.toInt)
      case (other, key)                    => fail(s"no '$key' in $other")
    }

  private def answer(json: String): Map[String, Any] =
    JacksonSupport.mapper.readValue[Map[String, Any]](json)

  // per day, per model: calls, the cost and the tokens - the usage report's shape
  private val usage: Seq[(String, Aggregation)] = List(
    "perDay" -> DateHistogram(
      "startedAt",
      DateInterval.Calendar(CalendarUnit.Day),
      timeZone = ZoneId.of("Europe/Prague"),
      bounds = Some((t0, t0.plusSeconds(3 * 86400))),
      aggregations = List(
        "perModel" -> Terms(
          "modelId",
          size = 5,
          missingBucket = true,
          aggregations = List("cost" -> Sum("costUsd"), "tokens" -> Sum("totalTokens"))
        )
      )
    ),
    "cost" -> Sum("costUsd"),
    "unpriced" -> Missing("costUsd")
  )

  "validate" should "accept a nested report within its buckets" in {
    // 3 days touch at most 5 day buckets of 23 hours, each with 5 + 1 terms buckets; plus the missing bucket: 36
    Aggregation.validate(usage) shouldBe Right(())
    Aggregation.validate(usage, maxBuckets = 35).left.toOption.get should include("36 buckets or more")
    // the documents outside the bounds get their day buckets too (extended bounds don't filter): not all told
    Aggregation.maxBucketCount(usage) shouldBe None
    Aggregation.maxBucketCount(usage.filterNot(_._1 == "perDay")) shouldBe Some(1L)
  }

  it should "refuse bad names, by their path" in {
    Aggregation.validate(List("1st" -> Sum("x"))).left.toOption.get should include("'1st'")
    Aggregation
      .validate(List("a" -> Sum("x"), "a" -> Max("x")))
      .left
      .toOption
      .get should include("unique")
    Aggregation
      .validate(List("t" -> Terms("m", aggregations = List("bad-name" -> Sum("x")))))
      .left
      .toOption
      .get should include("'t.bad-name'")
  }

  it should "refuse requests that may produce too many buckets" in {
    val wide =
      List("a" -> Terms("x", size = 1000, aggregations = List("b" -> Terms("y", size = 100))))
    Aggregation.validate(wide).left.toOption.get should include("101000 buckets")
    Aggregation.validate(wide, maxBuckets = 200000) shouldBe Right(())

    val years = List(
      "h" -> DateHistogram(
        "at",
        DateInterval.Fixed(Duration.ofMinutes(1)),
        bounds = Some((t0, t0.plusSeconds(365L * 86400)))
      )
    )
    Aggregation.validate(years).left.toOption.get should include("buckets")
    // unbounded: told by the store
    Aggregation.maxBucketCount(
      List("h" -> DateHistogram("at", DateInterval.Fixed(Duration.ofMinutes(1))))
    ) shouldBe None
  }

  it should "check what can be counted beside and inside a histogram without bounds" in {
    val perMinute = DateInterval.Fixed(Duration.ofMinutes(1))
    val wide = Terms("x", size = 1000, aggregations = List("b" -> Terms("y", size = 100)))

    // a bucket of the histogram at least, with the terms' 101,000
    val inside = List("h" -> DateHistogram("at", perMinute, aggregations = List("a" -> wide)))
    Aggregation.maxBucketCount(inside) shouldBe None
    Aggregation.validate(inside).left.toOption.get should include("101001 buckets or more")

    val beside = List("h" -> Histogram("n", interval = 1), "a" -> wide)
    Aggregation.maxBucketCount(beside) shouldBe None
    Aggregation.validate(beside).left.toOption.get should include("101001 buckets or more")

    // within the limit as far as it can be told
    Aggregation.validate(
      List("h" -> DateHistogram("at", perMinute, aggregations = List("a" -> Terms("x", size = 100))))
    ) shouldBe Right(())
  }

  it should "refuse counts beyond the numbers, rather than let them wrap" in {
    // 10^300 buckets
    val tiny = List("h" -> Histogram("x", interval = 1e-300, bounds = Some((0d, 1d))))
    Aggregation.maxBucketCount(tiny) shouldBe None
    Aggregation.validate(tiny).left.toOption.get should include("more than 9 * 10^18 buckets")

    def nested(levels: Int): Seq[(String, Aggregation)] =
      if (levels == 0) Nil
      else List("t" -> Terms("x", size = Aggregation.MaxTermsSize, aggregations = nested(levels - 1)))

    Aggregation.maxBucketCount(nested(2)) shouldBe Some(100010000L)
    // 10^20 and more
    (5 to 12).foreach { levels =>
      withClue(s"$levels levels: ") {
        Aggregation.maxBucketCount(nested(levels)) shouldBe Some(Long.MaxValue)
        Aggregation.validate(nested(levels), maxBuckets = Int.MaxValue).isLeft shouldBe true
      }
    }
  }

  it should "refuse dates beyond epoch millis' range, which a store can't take" in {
    def problem(aggregation: Aggregation) =
      Aggregation.validate(List("a" -> aggregation)).left.toOption

    problem(DateRanges("at", List(DateRange(Some(t0), Some(Instant.MAX))))).get should include("epoch millis")
    problem(DateRanges("at", List(DateRange(None, Some(Instant.MIN))))).get should include("epoch millis")
    problem(
      DateHistogram("at", DateInterval.Calendar(CalendarUnit.Year), bounds = Some((t0, Instant.MAX)))
    ).get should include("epoch millis")

    val greatest = Instant.ofEpochMilli(Long.MaxValue)
    problem(DateRanges("at", List(DateRange(Some(t0), Some(greatest))))) shouldBe None
  }

  it should "refuse bad sizes, orders, ranges and percents" in {
    def problem(aggregation: Aggregation) =
      Aggregation.validate(List("a" -> aggregation)).left.toOption

    problem(Terms("x", size = 0)).get should include("size")
    problem(Terms("x", size = Aggregation.MaxTermsSize + 1)).get should include("size")
    problem(Terms("x", order = TermsOrder.ByMetric("cost"))).get should include(
      "none of its aggregations"
    )
    problem(
      Terms("x", order = TermsOrder.ByMetric("s"), aggregations = List("s" -> Stats("c")))
    ).get should include(
      "not a single-value metric"
    )
    problem(
      Terms("x", order = TermsOrder.ByMetric("s"), aggregations = List("s" -> Sum("c")))
    ) shouldBe None
    problem(Ranges("x", Nil)).get should include("ranges")
    problem(Ranges("x", List(NumberRange(None, None)))).get should include("a bound")
    problem(Ranges("x", List(NumberRange(Some(2), Some(1))))).get should include(
      "before its end"
    )
    problem(
      Ranges("x", List(NumberRange(None, Some(1)), NumberRange(None, Some(2))))
    ).get should include("open below")
    problem(
      Ranges("x", List(NumberRange(Some(1), Some(2)), NumberRange(Some(1), Some(2))))
    ).get should include("unique")
    problem(
      DateRanges(
        "x",
        List(DateRange(None, Some(t0)), DateRange(None, Some(t0.plusSeconds(1))))
      )
    ) shouldBe None
    problem(Percentiles("x", Nil)).get should include("percents")
    problem(Percentiles("x", List(101))).get should include("from 0 to 100")
    problem(DateHistogram("x", DateInterval.Fixed(Duration.ofMillis(500)))).get should include(
      "whole seconds"
    )
    problem(
      DateHistogram("x", DateInterval.Calendar(CalendarUnit.Day), bounds = Some((t0, t0)))
    ).get should include(
      "before their end"
    )
    problem(Histogram("x", interval = 0)).get should include("positive")
    problem(Filters(List("a" -> NoCriterion), otherBucket = Some("a"))).get should include(
      "unique"
    )
    problem(Cardinality("x", Some(50000))).get should include("precision")
  }

  "the request" should "nest the aggregations as Elasticsearch's, with the time zone and bounds" in {
    val json = requestJson(usage)
    val perDay = at(json, "aggs", "perDay")

    at(perDay, "date_histogram", "field") shouldBe "startedAt"
    at(perDay, "date_histogram", "calendar_interval") shouldBe "day"
    at(perDay, "date_histogram", "time_zone") shouldBe "Europe/Prague"
    at(perDay, "date_histogram", "min_doc_count") shouldBe 0
    at(perDay, "date_histogram", "extended_bounds", "min") shouldBe t0.toEpochMilli
    // inclusive in Elasticsearch: the last millisecond before the end
    at(perDay, "date_histogram", "extended_bounds", "max") shouldBe t0
      .plusSeconds(3 * 86400)
      .toEpochMilli - 1

    at(perDay, "aggs", "perModel", "terms", "field") shouldBe "modelId"
    at(perDay, "aggs", "perModel", "terms", "size") shouldBe 5
    at(perDay, "aggs", "perModel", "terms", "order") shouldBe List(
      Map("_count" -> "desc"),
      Map("_key" -> "asc")
    )
    at(perDay, "aggs", "perModel", "aggs", "cost", "sum", "field") shouldBe "costUsd"
    // the missing bucket: a sibling with the same aggregations
    at(perDay, "aggs", "perModel-missing", "missing", "field") shouldBe "modelId"
    at(
      perDay,
      "aggs",
      "perModel-missing",
      "aggs",
      "tokens",
      "sum",
      "field"
    ) shouldBe "totalTokens"

    at(json, "aggs", "cost", "sum", "field") shouldBe "costUsd"
    at(json, "aggs", "unpriced", "missing", "field") shouldBe "costUsd"
  }

  it should "send offsets and zones as Elasticsearch takes them, and none for UTC" in {
    def zone(timeZone: ZoneId) =
      at(
        requestJson(
          List("h" -> DateHistogram("at", DateInterval.Calendar(CalendarUnit.Month), timeZone))
        ),
        "aggs",
        "h",
        "date_histogram"
      ).asInstanceOf[collection.Map[String, Any]].get("time_zone")

    // Elasticsearch's default, and the only one a long field of epoch millis takes: it refuses any sent, even UTC
    zone(ZoneOffset.UTC) shouldBe None
    zone(ZoneId.of("UTC")) shouldBe None
    zone(ZoneId.of("Etc/UTC")) shouldBe None
    zone(ZoneOffset.ofHoursMinutes(5, 30)) shouldBe Some("+05:30")
    zone(ZoneId.of("Asia/Kolkata")) shouldBe Some("Asia/Kolkata")
  }

  it should "send date ranges as ranges of epoch millis, also several open ones" in {
    val week = t0.minusSeconds(7 * 86400)
    val month = t0.minusSeconds(30 * 86400)

    val json = requestJson(
      List(
        "when" -> DateRanges(
          "at",
          List(
            DateRange(Some(week), None, Some("last 7 days")),
            DateRange(Some(month), None, Some("last 30 days")),
            DateRange(Some(month), Some(week), Some("between")),
            DateRange(None, Some(month), Some("before")),
            DateRange(None, Some(week), Some("before the week"))
          )
        )
      )
    )

    // numbers, which a date field of any format and a long field of epoch millis both take
    at(json, "aggs", "when", "range", "field") shouldBe "at"
    at(json, "aggs", "when", "range", "ranges").asInstanceOf[collection.Seq[Any]].toSet shouldBe Set(
      Map("key" -> "last 7 days", "from" -> week.toEpochMilli.toDouble),
      // a further open range: up to the bound no value is beyond
      Map("key" -> "last 30 days", "from" -> month.toEpochMilli.toDouble, "to" -> Long.MaxValue.toDouble),
      Map("key" -> "between", "from" -> month.toEpochMilli.toDouble, "to" -> week.toEpochMilli.toDouble),
      Map("key" -> "before", "to" -> month.toEpochMilli.toDouble),
      Map("key" -> "before the week", "from" -> Long.MinValue.toDouble, "to" -> week.toEpochMilli.toDouble)
    )
  }

  it should "translate fixed intervals, filters, ranges and metric orders" in {
    val json = requestJson(
      List(
        "q" -> DateHistogram("at", DateInterval.Fixed(Duration.ofMinutes(15))),
        "outcomes" -> Filters(
          List("ok" -> ("outcome" #== "success"), "all" -> NoCriterion),
          otherBucket = Some("other")
        ),
        "failed" -> Filter("outcome" #== "failed", List("n" -> ValueCount("id"))),
        "sizes" -> Ranges(
          "tokens",
          List(
            NumberRange(None, Some(100)),
            NumberRange(Some(100), Some(1000), Some("mid")),
            NumberRange(Some(1000), None)
          )
        ),
        "byCost" -> Terms(
          "model",
          order = TermsOrder.ByMetric("cost"),
          aggregations = List("cost" -> Sum("costUsd"))
        ),
        "p" -> Percentiles("durationMs", List(50, 99.9))
      )
    )

    at(json, "aggs", "q", "date_histogram", "fixed_interval") shouldBe "900s"
    at(
      json,
      "aggs",
      "outcomes",
      "filters",
      "filters",
      "ok",
      "term",
      "outcome",
      "value"
    ) shouldBe "success"
    at(json, "aggs", "outcomes", "filters", "filters", "all") shouldBe Map(
      "match_all" -> Map()
    )
    at(json, "aggs", "outcomes", "filters", "other_bucket_key") shouldBe "other"
    at(json, "aggs", "failed", "filter", "term", "outcome", "value") shouldBe "failed"
    at(json, "aggs", "sizes", "range", "ranges") shouldBe List(
      Map("key" -> "*-100.0", "to" -> 100.0),
      Map("key" -> "mid", "from" -> 100.0, "to" -> 1000.0),
      Map("key" -> "1000.0-*", "from" -> 1000.0)
    )
    at(json, "aggs", "byCost", "terms", "order") shouldBe List(
      Map("cost" -> "desc"),
      Map("_key" -> "asc")
    )
    at(json, "aggs", "p", "percentiles", "percents") shouldBe List(50.0, 99.9)
  }

  it should "use the store's field names" in {
    val json = requestJson(
      List("ids" -> Terms("_id")),
      toFieldName = name => if (name == "_id") "__id" else name
    )
    at(json, "aggs", "ids", "terms", "field") shouldBe "__id"
  }

  "the answer" should "be read into typed values, in the requested shape" in {
    val day1 = t0.toEpochMilli
    val day2 = t0.plusSeconds(86400).toEpochMilli
    val raw = answer(s"""{
      "perDay": {"buckets": [
        {"key_as_string": "2026-11-01T00:00:00.000+01:00", "key": $day1, "doc_count": 3,
         "perModel": {"doc_count_error_upper_bound": 0, "sum_other_doc_count": 1, "buckets": [
           {"key": "openai-gpt-5.4-mini", "doc_count": 2, "cost": {"value": 0.0021}, "tokens": {"value": 300.0}}
         ]},
         "perModel-missing": {"doc_count": 0, "cost": {"value": 0.0}, "tokens": {"value": 0.0}}},
        {"key_as_string": "2026-11-02T00:00:00.000+01:00", "key": $day2, "doc_count": 0,
         "perModel": {"doc_count_error_upper_bound": 0, "sum_other_doc_count": 0, "buckets": []},
         "perModel-missing": {"doc_count": 0, "cost": {"value": 0.0}, "tokens": {"value": 0.0}}}
      ]},
      "cost": {"value": 0.0042},
      "unpriced": {"doc_count": 1}
    }""")

    val values = ElasticAggregations.parse(usage, raw)
    val result = AggregationResult(4, values)
    val days = result.buckets("perDay")

    days.map(_.key) shouldBe List(BucketKey.Date(t0), BucketKey.Date(t0.plusSeconds(86400)))
    days.map(_.docCount) shouldBe List(3, 0)
    days.head.bucketsValue("perModel").map(_.otherDocCount) shouldBe Some(1)
    days.head
      .buckets("perModel")
      .map(b => (b.key, b.docCount, b.number("cost"), b.number("tokens"))) shouldBe List(
      // not the missing bucket, which is empty
      (BucketKey.Text("openai-gpt-5.4-mini"), 2, Some(0.0021), Some(300.0))
    )
    result.number("cost") shouldBe Some(0.0042)
    result.single("unpriced").map(_.docCount) shouldBe Some(1)
  }

  it should "list the missing bucket as the values: with the minimum of documents" in {
    def keys(
      minDocCount: Int,
      missingDocCount: Int
    ) = {
      val raw = answer(s"""{
        "t": {"doc_count_error_upper_bound": 0, "sum_other_doc_count": 0, "buckets": [{"key": "a", "doc_count": 7}]},
        "t-missing": {"doc_count": $missingDocCount}
      }""")
      val aggregations = List("t" -> Terms("f", minDocCount = minDocCount, missingBucket = true))

      AggregationResult(9, ElasticAggregations.parse(aggregations, raw)).buckets("t").map(b => (b.key, b.docCount))
    }

    keys(minDocCount = 1, missingDocCount = 2) shouldBe List((BucketKey.Text("a"), 7), (BucketKey.Missing, 2))
    keys(minDocCount = 1, missingDocCount = 0) shouldBe List((BucketKey.Text("a"), 7))
    keys(minDocCount = 0, missingDocCount = 0) shouldBe List((BucketKey.Text("a"), 7), (BucketKey.Missing, 0))
    keys(minDocCount = 3, missingDocCount = 2) shouldBe List((BucketKey.Text("a"), 7))
  }

  it should "read metrics over no values as none, a sum as 0" in {
    val aggregations = List(
      "s" -> Sum("x"),
      "min" -> Min("x"),
      "avg" -> Avg("x"),
      "n" -> ValueCount("x"),
      "d" -> Cardinality("x"),
      "st" -> Stats("x"),
      "p" -> Percentiles("x", List(50, 99.9))
    )
    val raw = answer("""{
      "s": {"value": 0.0}, "min": {"value": null}, "avg": {"value": null}, "n": {"value": 0}, "d": {"value": 0},
      "st": {"count": 0, "min": null, "max": null, "avg": null, "sum": 0.0},
      "p": {"values": [{"key": 50.0, "value": null}, {"key": 99.9, "value": null}]}
    }""")
    val result = AggregationResult(0, ElasticAggregations.parse(aggregations, raw))

    result.values("s") shouldBe NumberValue(Some(0))
    result.values("min") shouldBe NumberValue(None)
    result.values("avg") shouldBe NumberValue(None)
    result.values("n") shouldBe CountValue(0, approximate = false)
    result.values("d") shouldBe CountValue(0, approximate = true)
    result.values("st") shouldBe StatsValue(0, None, None, None, 0)
    result.values("p") shouldBe PercentilesValue(List(50.0 -> None, 99.9 -> None))
  }

  it should "read stats, percentiles and an approximate terms count" in {
    val aggregations = List(
      "st" -> Stats("ms"),
      "p" -> Percentiles("ms", List(99.9, 50)),
      "t" -> Terms("flag")
    )
    val raw = answer("""{
      "st": {"count": 4, "min": 100.0, "max": 900.0, "avg": 400.0, "sum": 1600.0},
      "p": {"values": [{"key": 50.0, "value": 350.0}, {"key": 99.9, "value": 899.5}]},
      "t": {"doc_count_error_upper_bound": 3, "sum_other_doc_count": 10, "buckets": [{"key": "on", "doc_count": 7}]}
    }""")
    val result = AggregationResult(17, ElasticAggregations.parse(aggregations, raw))

    result.stats("st") shouldBe Some(StatsValue(4, Some(100), Some(900), Some(400), 1600))
    // in the requested order
    result.percentiles("p").map(_.values) shouldBe Some(
      List(99.9 -> Some(899.5), 50.0 -> Some(350.0))
    )
    result.bucketsValue("t").map(t => (t.approximate, t.otherDocCount)) shouldBe Some(
      (true, 10)
    )
  }

  it should "read an unknown terms count error (-1) as approximate, 0 as exact" in {
    def terms(errorUpperBound: Int) =
      ElasticAggregations
        .parse(
          List("t" -> Terms("model", order = TermsOrder.CountAsc)),
          answer(s"""{"t": {"doc_count_error_upper_bound": $errorUpperBound, "sum_other_doc_count": 0, "buckets": []}}""")
        )("t")
        .asInstanceOf[BucketsValue]

    // Elasticsearch's answer for terms ordered by ascending count or by a metric over several shards
    terms(-1).approximate shouldBe true
    terms(-1).docCountErrorUpperBound shouldBe -1
    terms(0).approximate shouldBe false
  }

  it should "type term keys by what Elasticsearch answers" in {
    val raw = answer("""{
      "text": {"buckets": [{"key": "eu", "doc_count": 1}]},
      "long": {"buckets": [{"key": 42, "doc_count": 1}, {"key": 9007199254740993, "doc_count": 1}]},
      "double": {"buckets": [{"key": 0.5, "doc_count": 1}]},
      "bool": {"buckets": [{"key": 1, "key_as_string": "true", "doc_count": 1}, {"key": 0, "key_as_string": "false", "doc_count": 2}]},
      "date": {"buckets": [{"key": 1761955200000, "key_as_string": "2025-11-01T00:00:00.000Z", "doc_count": 1}]}
    }""")
    val names = List("text", "long", "double", "bool", "date")
    val result =
      AggregationResult(1, ElasticAggregations.parse(names.map(_ -> Terms("f")), raw))

    names.map(name => result.buckets(name).map(_.key)) shouldBe List(
      List(BucketKey.Text("eu")),
      List(BucketKey.Integer(42), BucketKey.Integer(9007199254740993L)),
      List(BucketKey.Decimal(0.5)),
      List(BucketKey.Bool(true), BucketKey.Bool(false)),
      List(BucketKey.Date(Instant.parse("2025-11-01T00:00:00Z")))
    )
  }

  it should "answer ranges and filters in the requested order, whatever Elasticsearch's" in {
    val aggregations = List(
      "sizes" -> Ranges(
        "tokens",
        List(NumberRange(Some(1000), None), NumberRange(None, Some(1000)))
      ),
      "when" -> DateRanges("at", List(DateRange(Some(t0), None, Some("since")))),
      "outcomes" -> Filters(
        List("ok" -> NoCriterion, "failed" -> NoCriterion),
        otherBucket = Some("other")
      )
    )
    val raw = answer("""{
      "sizes": {"buckets": [{"key": "*-1000.0", "to": 1000.0, "doc_count": 5}, {"key": "1000.0-*", "from": 1000.0, "doc_count": 2}]},
      "when": {"buckets": [{"key": "since", "from": 1761955200000.0, "from_as_string": "2026-11-01T00:00:00.000Z", "doc_count": 4}]},
      "outcomes": {"buckets": {"failed": {"doc_count": 1}, "ok": {"doc_count": 6}, "other": {"doc_count": 0}}}
    }""")
    val result = AggregationResult(7, ElasticAggregations.parse(aggregations, raw))

    result.buckets("sizes").map(b => (b.key, b.docCount)) shouldBe List(
      (BucketKey.Range("1000.0-*", Some(1000), None), 2),
      (BucketKey.Range("*-1000.0", None, Some(1000)), 5)
    )
    result.buckets("when").map(b => (b.key, b.docCount)) shouldBe List(
      (BucketKey.DateRange("since", Some(t0), None), 4)
    )
    result.buckets("outcomes").map(b => (b.key.asString, b.docCount)) shouldBe List(
      ("ok", 6),
      ("failed", 1),
      ("other", 0)
    )
  }

  it should "fail clearly on an answer of another shape" in {
    val error = intercept[EdenaDataStoreException](
      ElasticAggregations.parse(List("s" -> Terms("x")), answer("""{"s": {"value": 1}}"""))
    )
    error.getMessage should include("'s'")
    error.getMessage should include("no buckets")
  }
}
