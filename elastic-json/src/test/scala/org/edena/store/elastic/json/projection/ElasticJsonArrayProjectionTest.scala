package org.edena.store.elastic.json.projection

import akka.actor.ActorSystem
import akka.stream.Materializer
import akka.stream.scaladsl.Sink
import com.sksamuel.elastic4s.{ElasticClient, ElasticDsl}
import org.edena.core.field.{FieldTypeId, FieldTypeSpec}
import org.edena.core.store._
import org.edena.store.elastic.ElasticBaseTest
import org.edena.store.elastic.json.ElasticJsonCrudStoreImpl
import org.edena.store.json.BSONObjectIDFormat
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AsyncFlatSpec
import play.api.libs.json.{JsObject, Json}
import reactivemongo.api.bson.BSONObjectID

import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/**
  * A stream projected to a Json array (read from `_source`, as it's mapped as nested), a scalar array, a scalar and the
  * `_id`, as the explode transformation reads its source: the arrays whole (also of one element), and the id.
  */
class ElasticJsonArrayProjectionTest extends AsyncFlatSpec with BeforeAndAfterAll with ElasticBaseTest {
  private implicit val materializer: Materializer = instance[Materializer]
  private implicit val ec: scala.concurrent.ExecutionContext = materializer.executionContext
  private implicit lazy val actorSystem: ActorSystem = instance[ActorSystem]
  private val client = instance[ElasticClient[Future]]
  private val index = "test_json_array_projection"
  private val fields = Seq(
    "REPORT_ID" -> FieldTypeSpec(FieldTypeId.String),
    "keywords" -> FieldTypeSpec(FieldTypeId.String, isArray = true),
    "measurements" -> FieldTypeSpec(FieldTypeId.Json, isArray = true)
  )

  private val ids = Seq(BSONObjectID.generate(), BSONObjectID.generate(), BSONObjectID.generate())

  private val measurements = Seq(
    Some(Json.arr(Json.obj("test" -> "glucose", "value" -> "5.2", "range" -> Json.obj("low" -> 3.9)), Json.obj("test" -> "hba1c", "value" -> 6.1))),
    Some(Json.arr(Json.obj("test" -> "glucose"))),
    None
  )

  private val keywords = Seq(Some(Seq("fasting", "repeated")), Some(Seq("fasting")), None)

  private val docs = ids.zipWithIndex.map { case (id, i) =>
    Json.obj("_id" -> Json.toJson(id)(BSONObjectIDFormat), "REPORT_ID" -> s"R$i") ++
      measurements(i).map(value => Json.obj("measurements" -> value)).getOrElse(Json.obj()) ++
      keywords(i).map(value => Json.obj("keywords" -> value)).getOrElse(Json.obj())
  }

  // the store creates its index (if missing) on construction, so it's created only after the cleanup
  private lazy val store = new ElasticJsonCrudStoreImpl(index, fields, None, false, client, config)

  private def deleteIndex() = {
    import ElasticDsl._
    client.execute(ElasticDsl.deleteIndex(index))
  }

  override def beforeAll(): Unit = {
    super.beforeAll()

    Await.result(
      for {
        _ <- deleteIndex()
        _ <- store.save(docs)
        _ <- store.refresh
      } yield (),
      1.minute
    )
  }

  override def afterAll(): Unit = {
    Await.result(deleteIndex(), 1.minute)
    super.afterAll()
  }

  private def rows(projection: Seq[String]) =
    for {
      source <- store.findAsStream(NoCriterion, Seq(AscSort("REPORT_ID")), projection)
      rows <- source.runWith(Sink.seq)
    } yield
      rows

  "A stream projected to a Json array" should "return the arrays whole, the scalar and the _id" in {
    rows(Seq("REPORT_ID", "keywords", "measurements", "_id")).map { rows =>
      rows.map(row => (row \ "_id").as[BSONObjectID](BSONObjectIDFormat)) shouldBe ids
      rows.map(row => (row \ "REPORT_ID").as[String]) shouldBe Seq("R0", "R1", "R2")
      rows.map(row => (row \ "measurements").toOption) shouldBe measurements
      rows.map(row => (row \ "keywords").asOpt[Seq[String]]) shouldBe keywords
    }
  }

  it should "return only the Json array if only it is projected" in {
    rows(Seq("measurements")).map { rows =>
      rows.map(row => (row \ "measurements").toOption) should contain theSameElementsAs measurements
      rows.flatMap(_.keys).toSet shouldBe Set("measurements")
    }
  }
}
