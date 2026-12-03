package org.edena.ada.server.services.transformers

import java.util.concurrent.ConcurrentLinkedQueue

import akka.actor.ActorSystem
import akka.stream.Materializer
import akka.stream.scaladsl.{Sink, Source}
import org.edena.ada.server.AdaException
import org.edena.ada.server.dataaccess.StoreTypes.MessageStore
import org.edena.ada.server.dataaccess.dataset.{DataSetAccessor, DataSetAccessorFactory}
import org.edena.ada.server.models.datatrans.DataSetTransformation._
import org.edena.ada.server.models.datatrans._
import org.edena.ada.server.models.{Category, Field, Message, StorageType}
import org.edena.ada.server.services.DataSetService
import org.edena.ada.server.services.transformers.ServiceStubs.stub
import org.edena.core.field.FieldTypeId
import org.edena.store.json.{BSONObjectIDFormat, JsObjectIdentity}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import play.api.libs.json.{JsObject, Json}
import reactivemongo.api.bson.BSONObjectID

import scala.concurrent.duration._
import scala.concurrent.{Await, Future}
import scala.jdk.CollectionConverters._
import scala.util.Try

// runs of an explode transformation with in-memory stores, and stubs (dynamic proxies) of the other services
class ExplodeTransformerTest extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private implicit val system: ActorSystem = ActorSystem("ExplodeTransformerTest")
  private implicit val materializer: Materializer = Materializer(system)
  import system.dispatcher

  override def afterAll(): Unit = {
    Await.result(system.terminate(), 30.seconds)
    super.afterAll()
  }

  // initialized first (as in the app), see GroupByTransformerTest
  dataSetMetaTransformationFormat

  private val sourceId = "test.reports"
  private val resultId = "test.measurements"

  private val labsCategory = Category(Some(BSONObjectID.generate()), "Labs")

  private val reportIdField = Field("REPORT_ID", Some("Report Id"))
  private val subjectIdField = Field("SUBJECT_ID")
  private val keywordsField = Field("keywords", Some("Keywords"), FieldTypeId.String, isArray = true, categoryId = labsCategory._id)
  private val measurementsField = Field("measurements", None, FieldTypeId.Json, isArray = true)

  private val reportId = BSONObjectID.generate()

  private val rows = Seq(
    Json.obj(
      JsObjectIdentity.name -> reportId,
      "REPORT_ID" -> "R1", "SUBJECT_ID" -> "S1",
      "keywords" -> Seq("fasting"),
      "measurements" -> Json.arr(
        Json.obj("test" -> "glucose", "value" -> "5.2", "unit" -> "mmol/L", "range" -> Json.obj("low" -> 3.9, "high" -> 5.6)),
        Json.obj("test" -> "hba1c", "value" -> 6.1, "unit" -> "%")
      )
    ),
    Json.obj(
      JsObjectIdentity.name -> BSONObjectID.generate(),
      "REPORT_ID" -> "R2", "SUBJECT_ID" -> "S2",
      "measurements" -> Json.arr(Json.obj("test" -> "glucose", "value" -> 4, "unit" -> "mmol/L", "note" -> "repeated"))
    ),
    Json.obj(JsObjectIdentity.name -> BSONObjectID.generate(), "REPORT_ID" -> "R3", "SUBJECT_ID" -> "S3")
  )

  private def spec(
    arrayFieldNames: Seq[String] = Seq("measurements"),
    jsonKeys: Seq[ExplodeJsonKey] = Seq(ExplodeJsonKey("test", Some(FieldTypeId.String), label = Some("Test"))),
    onlyListedKeys: Boolean = false,
    categoryName: Option[String] = Some("Measurements"),
    resultDataSetSpec: ResultDataSetSpec = ResultDataSetSpec(resultId, "Measurements")
  ) = ExplodeTransformation(
    sourceDataSetId = sourceId,
    arrayFieldNames = arrayFieldNames,
    copyFieldNames = Seq("REPORT_ID"),
    jsonKeys = jsonKeys,
    onlyListedKeys = onlyListedKeys,
    parentIdFieldName = Some("report_ref"),
    categoryName = categoryName,
    resultDataSetSpec = resultDataSetSpec
  )

  private def result[T](future: Future[T]) = Await.result(future, 30.seconds)

  private class Fixture(sourceRows: Seq[JsObject] = rows) {
    val dataSetStore = new SortingJsonStore(sourceRows)

    private val sourceDsa = stub[DataSetAccessor] {
      case ("dataSetId", Nil) => sourceId
      case ("fieldStore", Nil) => new InMemoryStore[Field, String](Seq(reportIdField, subjectIdField, keywordsField, measurementsField), _.name)
      case ("categoryStore", Nil) => new CategoryStore(Seq(labsCategory))
      case ("dataSetStore", Nil) => dataSetStore
    }

    // the result data set, as saved by the data set service
    val resultFieldStore = new InMemoryStore[Field, String](Nil, _.name)
    val resultCategoryStore = new CategoryStore(Nil)
    val resultRows = new ConcurrentLinkedQueue[JsObject]()
    val saveCalls = new ConcurrentLinkedQueue[Seq[AnyRef]]()

    private val resultDsa = stub[DataSetAccessor] {
      case ("fieldStore", Nil) => resultFieldStore
      case ("categoryStore", Nil) => resultCategoryStore
    }

    private val dsaf = stub[DataSetAccessorFactory] {
      case ("getOrError", Seq(`sourceId`)) => Future(sourceDsa)
      case ("getOrError", Seq(`resultId`)) => Future(resultDsa)
    }

    private val dataSetService = stub[DataSetService] {
      case ("saveDerivedDataSet", args @ Seq(_, _, source: Source[_, _], fields: Traversable[_], _, _, _)) =>
        saveCalls.add(args)
        source.asInstanceOf[Source[JsObject, _]].runWith(Sink.seq).flatMap { savedRows =>
          resultRows.addAll(savedRows.asJava)
          resultFieldStore.save(fields.map(_.asInstanceOf[Field]))
        }.map(_ => ())
    }

    val messages = new ConcurrentLinkedQueue[String]()

    private val messageStore = stub[MessageStore] {
      case ("save", Seq(message: Message)) =>
        messages.add(message.content)
        Future(BSONObjectID.generate())
    }

    val transformer = new ExplodeTransformer
    transformer.messageRepo = messageStore
    transformer.dsaf = dsaf
    transformer.dataSetService = dataSetService
    transformer.actorSystem = system
    transformer.materializer = materializer

    def run(spec: ExplodeTransformation): Unit = result(transformer.runAsFuture(spec))

    def runFailure(spec: ExplodeTransformation): Throwable = Try(run(spec)).failed.get

    def savedFields: Seq[Field] = saveCalls.asScala.head(3).asInstanceOf[Traversable[Field]].toSeq

    def savedRows: Seq[JsObject] = resultRows.asScala.toSeq.map(_ - JsObjectIdentity.name)
  }

  "Explode transformation" should "save a row per Json element, with the keys found and their types inferred unless declared" in {
    val fixture = new Fixture

    fixture.run(spec())

    fixture.savedRows shouldBe Seq(
      Json.obj(
        "REPORT_ID" -> "R1", "test" -> "glucose", "value" -> 5.2, "unit" -> 1, "range_low" -> 3.9, "range_high" -> 5.6,
        "measurements_index" -> 0, "report_ref" -> reportId.stringify
      ),
      Json.obj("REPORT_ID" -> "R1", "test" -> "hba1c", "value" -> 6.1, "unit" -> 0, "measurements_index" -> 1, "report_ref" -> reportId.stringify),
      Json.obj(
        "REPORT_ID" -> "R2", "test" -> "glucose", "value" -> 4.0, "unit" -> 1, "note" -> "repeated",
        "measurements_index" -> 0, "report_ref" -> JsObjectIdentity.of(rows(1)).get.stringify
      )
    )
    // each with a new id
    fixture.resultRows.asScala.flatMap(JsObjectIdentity.of(_)).toSet.size shouldBe 3

    fixture.messages.asScala.toSeq shouldBe Seq(s"Exploded 3 rows of '$sourceId' into 3 rows of '$resultId'.")
  }

  it should "save the copied fields, the keys' fields (the declared and the inferred types), the index and the parent id, without the source views and filters" in {
    val fixture = new Fixture

    fixture.run(spec())

    val Seq(_, resultSpec, _, _, _, saveViewsAndFilters, onlyReferencedCategories) = fixture.saveCalls.asScala.head
    resultSpec shouldBe ResultDataSetSpec(resultId, "Measurements")
    saveViewsAndFilters shouldBe false
    onlyReferencedCategories shouldBe true

    fixture.savedFields shouldBe Seq(
      reportIdField,
      Field("test", Some("Test"), FieldTypeId.String),
      Field("value", None, FieldTypeId.Double),
      // a few distinct values, inferred as an enum (numbered in their order)
      Field("unit", None, FieldTypeId.Enum, enumValues = Map("0" -> "%", "1" -> "mmol/L")),
      Field("range_low", None, FieldTypeId.Double),
      Field("range_high", None, FieldTypeId.Double),
      Field("note", None, FieldTypeId.String),
      Field("measurements_index", None, FieldTypeId.Integer),
      Field("report_ref", None, FieldTypeId.String)
    )
  }

  it should "read the keys and their values (only the Json array), then the rows (only the fields used)" in {
    val fixture = new Fixture

    fixture.run(spec())

    fixture.dataSetStore.projections.asScala.toSeq shouldBe Seq(
      Seq("measurements"),
      Seq("measurements"),
      Seq("REPORT_ID", "measurements", JsObjectIdentity.name)
    )
  }

  it should "read the Json array only to check the values if the kept keys are listed with their types" in {
    val fixture = new Fixture

    fixture.run(spec(Seq("keywords", "measurements"), jsonKeys = Seq(ExplodeJsonKey("value", Some(FieldTypeId.String))), onlyListedKeys = true))

    fixture.dataSetStore.projections.asScala.toSeq shouldBe Seq(Seq("measurements"), Seq("REPORT_ID", "keywords", "measurements", JsObjectIdentity.name))
    fixture.savedRows.map(row => ((row \ "keywords").asOpt[String], (row \ "value").as[String])) shouldBe
      Seq((Some("fasting"), "5.2"), (None, "6.1"), (None, "4"))
    fixture.savedFields.map(_.name) shouldBe Seq("REPORT_ID", "keywords", "value", "keywords_index", "report_ref")
  }

  it should "infer numbers 0 and 1 as integers, and a key with a string such as NA as a string" in {
    val fixture = new Fixture(Seq(
      Json.obj(
        JsObjectIdentity.name -> BSONObjectID.generate(), "REPORT_ID" -> "R1",
        "measurements" -> Json.arr(Json.obj("count" -> 1, "value" -> 5), Json.obj("count" -> 0, "value" -> "NA"), Json.obj("count" -> 1, "value" -> 7))
      )
    ))

    fixture.run(spec(jsonKeys = Nil, categoryName = None))

    fixture.savedFields.map(field => (field.name, field.fieldType)) should contain allOf (("count", FieldTypeId.Integer), ("value", FieldTypeId.String))
    fixture.savedRows.map(row => ((row \ "count").as[Int], (row \ "value").as[String])) shouldBe Seq((1, "5"), (0, "NA"), (1, "7"))
  }

  it should "fail on a value not valid for its key's declared type before saving anything" in {
    val fixture = new Fixture

    val error = fixture.runFailure(spec(jsonKeys = Seq(ExplodeJsonKey("unit", Some(FieldTypeId.Double))), onlyListedKeys = true))

    error shouldBe an[AdaException]
    error.getMessage should include("The value \"mmol/L\" of the key 'unit' of 'measurements' isn't a valid Double")
    fixture.dataSetStore.projections.asScala.toSeq shouldBe Seq(Seq("measurements"))
    fixture.saveCalls shouldBe empty
  }

  it should "create the category of the added fields if the source has none with its name, otherwise use the source's" in {
    val fixture = new Fixture

    fixture.run(spec())

    val Seq(category) = fixture.resultCategoryStore.items
    category.name shouldBe "Measurements"
    // (saved in parallel, in any order)
    fixture.resultFieldStore.items.filter(_.categoryId == category._id).map(_.name) should contain theSameElementsAs
      Seq("test", "value", "unit", "range_low", "range_high", "note", "measurements_index", "report_ref")

    val sourceCategoryFixture = new Fixture
    sourceCategoryFixture.run(spec(categoryName = Some("Labs")))

    sourceCategoryFixture.resultCategoryStore.items shouldBe Nil
    sourceCategoryFixture.savedFields.filter(_.categoryId == labsCategory._id).map(_.name) shouldBe
      Seq("test", "value", "unit", "range_low", "range_high", "note", "measurements_index", "report_ref")
  }

  it should "refuse to save the result to the source data set" in {
    val fixture = new Fixture

    val error = fixture.runFailure(spec(resultDataSetSpec = ResultDataSetSpec(sourceId, "Reports")))

    error shouldBe an[AdaException]
    error.getMessage should include("must be a new one")
    fixture.saveCalls shouldBe empty
  }

  it should "refuse an invalid spec before reading the rows" in {
    val fixture = new Fixture

    val error = fixture.runFailure(spec(Seq("SUBJECT_ID")))

    error.getMessage should include("the field 'SUBJECT_ID' isn't an array")
    fixture.dataSetStore.projections shouldBe empty
    fixture.saveCalls shouldBe empty
  }

  "Explode transformation JSON" should "round-trip, with the defaults if missing" in {
    val transformation = spec()
    val json = Json.toJson(transformation: DataSetMetaTransformation)

    json.as[DataSetMetaTransformation] shouldBe transformation

    val minimalJson = Json.obj(
      "concreteClass" -> classOf[ExplodeTransformation].getName,
      "sourceDataSetId" -> sourceId,
      "arrayFieldNames" -> Seq("measurements"),
      "jsonKeys" -> Json.arr(Json.obj("key" -> "test", "fieldType" -> "String")),
      "resultDataSetSpec" -> Json.obj("id" -> resultId, "name" -> "Measurements", "storageType" -> StorageType.ElasticSearch.toString)
    )

    val minimal = minimalJson.as[DataSetMetaTransformation].asInstanceOf[ExplodeTransformation]
    minimal.jsonKeys shouldBe Seq(ExplodeJsonKey("test", Some(FieldTypeId.String)))
    minimal.copyFieldNames shouldBe Nil
    minimal.keepEmpty shouldBe false
    minimal.scheduled shouldBe false
  }
}
