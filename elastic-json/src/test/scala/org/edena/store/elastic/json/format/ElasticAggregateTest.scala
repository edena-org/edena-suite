package org.edena.store.elastic.json.format

import com.sksamuel.elastic4s.ElasticClient
import com.sksamuel.elastic4s.ElasticDsl._
import org.edena.core.UUIDIdentity
import org.edena.core.store.Criterion._
import org.edena.core.store.EdenaDataStoreException
import org.edena.core.store.aggregation._
import org.edena.store.elastic._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import play.api.libs.json.{Json, OFormat}

import java.time.{Instant, ZoneId}
import java.util.UUID
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

// the same moment three ways: epoch millis in a long field (as Ada stores dates), a date field, and a date field with
// a format of its own (days)
case class AggregatedItem(
  id: Option[UUID] = None,
  category: Option[String],
  amount: Double,
  atMillis: Long,
  at: String,
  day: String
)

object AggregatedItem {
  implicit val format: OFormat[AggregatedItem] = Json.format[AggregatedItem]

  implicit object AggregatedItemIdentity extends UUIDIdentity[AggregatedItem] {
    override val name = "id"
    override def of(entity: AggregatedItem) = entity.id
    override protected def set(entity: AggregatedItem, id: Option[UUID]) = entity.copy(id = id)
  }
}

/**
 * `aggregate` against Elasticsearch: the metrics and the buckets of a store's documents, and dates in each kind of
 * field a store may hold them in.
 */
class ElasticAggregateTest extends AnyFlatSpec with BeforeAndAfterAll with ElasticBaseTest {

  private lazy val client = instance[ElasticClient[Future]]
  private lazy val admin = ElasticIndexAdmin(client)

  private val indexName = "edena-test-aggregate"

  private val fields = Seq(
    keywordField("id"),
    keywordField("category"),
    doubleField("amount"),
    longField("atMillis"),
    dateField("at"),
    dateField("day").format("yyyy-MM-dd")
  )

  private lazy val store = ElasticFormatStores.crud[AggregatedItem, UUID](
    client,
    indexName,
    fields,
    // found by the next search
    ElasticSetting(saveBulkRefresh = RefreshPolicy.WaitFor, shards = 1, replicas = 0)
  )

  // Saturday 28 March 2026, 10:00 UTC: the day before Prague's change to daylight saving time (a day of 23 hours)
  private val t0 = Instant.parse("2026-03-28T10:00:00Z")
  private def after(hours: Int) = t0.plusSeconds(hours * 3600L)

  private def item(
    category: Option[String],
    amount: Double,
    hoursAfter: Int
  ) =
    AggregatedItem(
      category = category,
      amount = amount,
      atMillis = after(hoursAfter).toEpochMilli,
      at = after(hoursAfter).toString,
      day = after(hoursAfter).toString.take(10)
    )

  private val items = Seq(
    item(Some("pets"), 1.0, 0),
    item(Some("pets"), 2.0, 1),
    item(Some("pets"), 4.5, 24),
    item(Some("nature"), 3.0, 24),
    item(Some("nature"), 5.0, 48),
    item(None, 2.5, 49)
  )

  private val dateFields = Seq("atMillis", "at", "day")

  private def await[T](future: Future[T]) = Await.result(future, 1.minute)

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    await(admin.delete(Seq(indexName)))
    await(store.ensureIndex())
    await(store.save(items))
  }

  override protected def afterAll(): Unit = {
    await(admin.delete(Seq(indexName)))
    super.afterAll()
  }

  private def countsByKey(buckets: Seq[Bucket]) = buckets.map(bucket => (bucket.key.asString, bucket.docCount))

  "aggregate" should "compute the metrics of the documents matching the criterion" in {
    val metrics = List(
      "sum" -> Sum("amount"),
      "min" -> Min("amount"),
      "max" -> Max("amount"),
      "avg" -> Avg("amount"),
      "values" -> ValueCount("amount"),
      "categories" -> Cardinality("category"),
      "stats" -> Stats("amount"),
      "percentiles" -> Percentiles("amount", List(99.9, 50))
    )

    val all = await(store.aggregate(aggregations = metrics))
    val pets = await(store.aggregate("category" #== "pets", metrics))
    val none = await(store.aggregate("category" #== "none", metrics))

    all.docCount shouldBe await(store.count())
    all.docCount shouldBe 6
    all.number("sum") shouldBe Some(18.0)
    all.number("min") shouldBe Some(1.0)
    all.number("max") shouldBe Some(5.0)
    all.number("avg") shouldBe Some(3.0)
    all.count("values") shouldBe Some(6)
    all.count("categories") shouldBe Some(2)
    all.stats("stats") shouldBe Some(StatsValue(6, Some(1.0), Some(5.0), Some(3.0), 18.0))
    // in the requested order
    all.percentiles("percentiles").get.values.map(_._1) shouldBe List(99.9, 50.0)
    all.percentiles("percentiles").get.values.map(_._2.isDefined) shouldBe List(true, true)

    pets.docCount shouldBe 3
    pets.number("sum") shouldBe Some(7.5)

    none.docCount shouldBe 0
    none.number("sum") shouldBe Some(0.0)
    none.number("min") shouldBe None
    none.stats("stats") shouldBe Some(StatsValue(0, None, None, None, 0.0))
  }

  it should "split the documents into buckets, each with its aggregations" in {
    val result = await(
      store.aggregate(aggregations =
        List(
          "byCategory" -> Terms(
            "category",
            order = TermsOrder.ByMetric("total"),
            missingBucket = true,
            aggregations = List("total" -> Sum("amount"), "top" -> Max("amount"))
          ),
          "byAmount" -> Histogram("amount", interval = 2, bounds = Some((0d, 8d))),
          "sizes" -> Ranges(
            "amount",
            List(NumberRange(Some(3), None), NumberRange(None, Some(3)), NumberRange(Some(2), Some(4), Some("mid")))
          ),
          "which" -> Filters(
            List("pets" -> ("category" #== "pets"), "large" -> ("amount" #>= 3.0)),
            otherBucket = Some("other")
          ),
          "onlyPets" -> Filter("category" #== "pets", List("avg" -> Avg("amount"))),
          "uncategorized" -> Missing("category", List("total" -> Sum("amount")))
        )
      )
    )

    // by the total, descending; the documents without a category last
    result.buckets("byCategory").map(b => (b.key, b.docCount, b.number("total"), b.number("top"))) shouldBe List(
      (BucketKey.Text("nature"), 2, Some(8.0), Some(5.0)),
      (BucketKey.Text("pets"), 3, Some(7.5), Some(4.5)),
      (BucketKey.Missing, 1, Some(2.5), Some(2.5))
    )
    // the empty bucket of the bounds too
    result.buckets("byAmount").map(b => (b.key, b.docCount)) shouldBe List(
      (BucketKey.Decimal(0.0), 1),
      (BucketKey.Decimal(2.0), 3),
      (BucketKey.Decimal(4.0), 2),
      (BucketKey.Decimal(6.0), 0)
    )
    // in the requested order
    countsByKey(result.buckets("sizes")) shouldBe List(("3.0-*", 3), ("*-3.0", 3), ("mid", 3))
    countsByKey(result.buckets("which")) shouldBe List(("pets", 3), ("large", 3), ("other", 1))
    result.single("onlyPets").map(bucket => (bucket.docCount, bucket.number("avg"))) shouldBe Some((3, Some(2.5)))
    result.single("uncategorized").map(bucket => (bucket.docCount, bucket.number("total"))) shouldBe Some((1, Some(2.5)))
  }

  it should "range dates in a long field of epoch millis and in date fields of any format alike" in {
    // midnights (UTC), which the field of days holds too
    def midnight(day: Int) = Instant.parse(s"2026-03-${day}T00:00:00Z")

    dateFields.foreach { fieldName =>
      val result = await(
        store.aggregate(aggregations =
          List(
            "when" -> DateRanges(
              fieldName,
              List(
                // several ranges open above, and below
                DateRange(Some(midnight(30)), None, Some("last day")),
                DateRange(Some(midnight(29)), None, Some("last two days")),
                DateRange(Some(midnight(28)), Some(midnight(29)), Some("first day")),
                DateRange(None, Some(midnight(29)), Some("before the second day")),
                DateRange(None, Some(midnight(28)), Some("before all")),
                DateRange(None, Some(midnight(31)), Some("all"))
              ),
              aggregations = List("total" -> Sum("amount"))
            )
          )
        )
      )

      withClue(s"Field '$fieldName': ") {
        countsByKey(result.buckets("when")) shouldBe List(
          ("last day", 2),
          ("last two days", 4),
          ("first day", 2),
          ("before the second day", 2),
          ("before all", 0),
          ("all", 6)
        )
        result.buckets("when").map(_.number("total")) shouldBe
          List(Some(7.5), Some(15.0), Some(3.0), Some(3.0), Some(0.0), Some(18.0))
        result.buckets("when").head.key shouldBe BucketKey.DateRange("last day", Some(midnight(30)), None)
      }
    }
  }

  it should "split dates by UTC days in a long field of epoch millis and in date fields alike" in {
    dateFields.foreach { fieldName =>
      val result = await(
        store.aggregate(aggregations =
          List(
            "perDay" -> DateHistogram(
              fieldName,
              DateInterval.Calendar(CalendarUnit.Day),
              // the empty day after too
              bounds = Some((Instant.parse("2026-03-28T00:00:00Z"), Instant.parse("2026-04-01T00:00:00Z"))),
              aggregations = List("total" -> Sum("amount"))
            )
          )
        )
      )

      withClue(s"Field '$fieldName': ") {
        result.buckets("perDay").map(b => (b.key, b.docCount, b.number("total"))) shouldBe List(
          (BucketKey.Date(Instant.parse("2026-03-28T00:00:00Z")), 2, Some(3.0)),
          (BucketKey.Date(Instant.parse("2026-03-29T00:00:00Z")), 2, Some(7.5)),
          (BucketKey.Date(Instant.parse("2026-03-30T00:00:00Z")), 2, Some(7.5)),
          (BucketKey.Date(Instant.parse("2026-03-31T00:00:00Z")), 0, Some(0.0))
        )
      }
    }
  }

  it should "split a date field by a time zone's days, and say that a long field has none" in {
    def perPragueDay(fieldName: String) =
      store.aggregate(aggregations =
        List("perDay" -> DateHistogram(fieldName, DateInterval.Calendar(CalendarUnit.Day), ZoneId.of("Europe/Prague")))
      )

    // midnights of Prague: +01:00, then +02:00 after the day of 23 hours
    await(perPragueDay("at")).buckets("perDay").map(b => (b.key, b.docCount)) shouldBe List(
      (BucketKey.Date(Instant.parse("2026-03-27T23:00:00Z")), 2),
      (BucketKey.Date(Instant.parse("2026-03-28T23:00:00Z")), 2),
      (BucketKey.Date(Instant.parse("2026-03-29T22:00:00Z")), 2)
    )

    val error = await(perPragueDay("atMillis").failed)
    error shouldBe an[EdenaDataStoreException]
    error.getMessage should include("does not support custom time zones")
  }

  it should "list the missing bucket only if documents lack the value, unless empty buckets are asked for" in {
    def byAmount(minDocCount: Int) =
      await(
        store.aggregate(aggregations =
          List("byAmount" -> Terms("amount", size = 100, minDocCount = minDocCount, missingBucket = true))
        )
      ).buckets("byAmount").map(_.key)

    // every document has an amount
    byAmount(minDocCount = 1) should not contain BucketKey.Missing
    byAmount(minDocCount = 1) should have size 6
    byAmount(minDocCount = 0).last shouldBe BucketKey.Missing
  }

  it should "answer a field the index doesn't have as one without values" in {
    val result = await(
      store.aggregate(aggregations = List("sum" -> Sum("noSuchField"), "min" -> Min("noSuchField"), "terms" -> Terms("noSuchField")))
    )

    result.docCount shouldBe 6
    result.number("sum") shouldBe Some(0.0)
    result.number("min") shouldBe None
    result.buckets("terms") shouldBe empty
  }

  it should "refuse an invalid request before it reaches Elasticsearch" in {
    val error = await(store.aggregate(aggregations = List("bad-name" -> Sum("amount"))).failed)

    error shouldBe an[EdenaDataStoreException]
    error.getMessage should include("'bad-name'")
  }

  it should "name what Elasticsearch refuses: too many buckets, a field that can't be aggregated" in {
    // a bucket per second of two days, without bounds: beyond Elasticsearch's limit (65,536 by default), which it
    // reports as the error's cause only
    val tooMany = await(
      store.aggregate(aggregations =
        List("perSecond" -> DateHistogram("at", DateInterval.Fixed(java.time.Duration.ofSeconds(1))))
      ).failed
    )

    tooMany shouldBe an[EdenaDataStoreException]
    tooMany.getMessage should include("caused by: too_many_buckets_exception")

    // an error with a root cause: named once, as before
    val noSuchZone = await(
      store.aggregate(aggregations =
        List("perDay" -> DateHistogram("atMillis", DateInterval.Calendar(CalendarUnit.Day), ZoneId.of("Europe/Prague")))
      ).failed
    )

    noSuchZone.getMessage should include("root cause: illegal_argument_exception")
    noSuchZone.getMessage should not include "caused by"
  }
}
