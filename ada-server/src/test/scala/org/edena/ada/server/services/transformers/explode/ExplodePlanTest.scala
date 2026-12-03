package org.edena.ada.server.services.transformers.explode

import org.edena.ada.server.AdaException
import org.edena.ada.server.models.Field
import org.edena.ada.server.models.datatrans.{DataSetTransformation, ExplodeJsonKey, ExplodeTransformation, ResultDataSetSpec}
import org.edena.core.field.{FieldTypeId, FieldTypeSpec}
import org.edena.store.json.{BSONObjectIDFormat, JsObjectIdentity}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import play.api.libs.json.{JsNull, JsObject, Json}
import reactivemongo.api.bson.BSONObjectID

import scala.util.Try

class ExplodePlanTest extends AnyFlatSpec with Matchers {

  // initialized first (as in the app), since it looks up the formats of all the transformations, see GroupByTransformerTest
  DataSetTransformation.dataSetMetaTransformationFormat

  private val ftf = ExplodePlan.fieldTypeFactory

  private val categoryId = BSONObjectID.generate()
  private val itemsCategoryId = BSONObjectID.generate()

  private val orderIdField = Field("ORDER_ID", Some("Order Id"))
  private val customerField = Field("CUSTOMER")
  private val tagsField = Field("tags", Some("Tags"), FieldTypeId.String, isArray = true, categoryId = Some(categoryId))
  private val codesField = Field("codes", None, FieldTypeId.Enum, isArray = true, enumValues = Map("0" -> "A", "1" -> "B"))
  private val itemsField = Field("items", None, FieldTypeId.Json, isArray = true)
  private val otherItemsField = Field("other_items", None, FieldTypeId.Json, isArray = true)
  private val quantityField = Field("quantity", None, FieldTypeId.Integer)

  private val dictionary = Seq(orderIdField, customerField, tagsField, codesField, itemsField, otherItemsField, quantityField)

  private val orderId = BSONObjectID.generate()

  private val order1 = Json.obj(
    JsObjectIdentity.name -> orderId,
    "ORDER_ID" -> "O1",
    "CUSTOMER" -> "C1",
    "tags" -> Seq("a", "b", "c"),
    "codes" -> Seq(1),
    "items" -> Json.arr(
      Json.obj("name" -> "pen", "price" -> "1.5", "size" -> Json.obj("w" -> 2, "h" -> 3)),
      Json.obj("name" -> "ink", "price" -> 4)
    )
  )

  // no arrays
  private val order2 = Json.obj("ORDER_ID" -> "O2", "tags" -> Json.arr())

  // a single value as an array of one element
  private val order3 = Json.obj("ORDER_ID" -> "O3", "tags" -> "d")

  private def spec(
    arrayFieldNames: Seq[String] = Seq("tags"),
    copyFieldNames: Seq[String] = Seq("ORDER_ID"),
    keyPrefix: Option[String] = None,
    jsonKeys: Seq[ExplodeJsonKey] = Nil,
    onlyListedKeys: Boolean = false,
    indexFieldName: Option[String] = None,
    parentIdFieldName: Option[String] = None,
    keepEmpty: Boolean = false,
    maxElements: Option[Int] = None
  ) = ExplodeTransformation(
    sourceDataSetId = "test.orders",
    arrayFieldNames = arrayFieldNames,
    copyFieldNames = copyFieldNames,
    keyPrefix = keyPrefix,
    jsonKeys = jsonKeys,
    onlyListedKeys = onlyListedKeys,
    indexFieldName = indexFieldName,
    parentIdFieldName = parentIdFieldName,
    keepEmpty = keepEmpty,
    maxElements = maxElements,
    resultDataSetSpec = ResultDataSetSpec("test.order_items", "Order Items")
  )

  private def plan(spec: ExplodeTransformation) = ExplodePlan(spec, dictionary)

  private def rows(
    spec: ExplodeTransformation,
    keyTypes: Seq[(String, FieldTypeSpec)] = Nil,
    categoryId: Option[BSONObjectID] = None
  ) =
    plan(spec).rows(keyTypes.map { case (key, typeSpec) => (key, ftf(typeSpec)) }, categoryId)

  private def explode(
    spec: ExplodeTransformation,
    keyTypes: Seq[(String, FieldTypeSpec)] = Nil
  ): Seq[JsObject] = {
    val explodeRows = rows(spec, keyTypes)
    Seq(order1, order2, order3).flatMap(explodeRows(_))
  }

  private def failure(spec: => ExplodeTransformation): String = {
    val error = Try(plan(spec)).failed.get
    error shouldBe an[AdaException]
    error.getMessage
  }

  private val itemKeyTypes = Seq(
    "name" -> FieldTypeSpec(FieldTypeId.String),
    "price" -> FieldTypeSpec(FieldTypeId.Double),
    "size_w" -> FieldTypeSpec(FieldTypeId.Integer),
    "size_h" -> FieldTypeSpec(FieldTypeId.Integer)
  )

  "Explode plan" should "give a row per element of a scalar array, with the copied fields and the index" in {
    explode(spec()) shouldBe Seq(
      Json.obj("ORDER_ID" -> "O1", "tags" -> "a", "tags_index" -> 0),
      Json.obj("ORDER_ID" -> "O1", "tags" -> "b", "tags_index" -> 1),
      Json.obj("ORDER_ID" -> "O1", "tags" -> "c", "tags_index" -> 2),
      Json.obj("ORDER_ID" -> "O3", "tags" -> "d", "tags_index" -> 0)
    )
  }

  it should "give the element field the array's name, type, label and category (not an array)" in {
    rows(spec(), categoryId = Some(itemsCategoryId)).fields shouldBe Seq(
      orderIdField,
      tagsField.copy(isArray = false),
      Field("tags_index", None, FieldTypeId.Integer, categoryId = Some(itemsCategoryId))
    )
  }

  it should "keep a row whose arrays are empty if asked, with the copied fields and the parent id" in {
    val explodeRows = rows(spec(keepEmpty = true, parentIdFieldName = Some("order_ref")))

    explodeRows(order2) shouldBe Seq(Json.obj("ORDER_ID" -> "O2"))
    explodeRows(Json.obj(JsObjectIdentity.name -> orderId, "ORDER_ID" -> "O4")) shouldBe
      Seq(Json.obj("ORDER_ID" -> "O4", "order_ref" -> orderId.stringify))
  }

  it should "explode several arrays by the same index, a shorter one without an element past its end" in {
    val explodeRows = rows(spec(Seq("tags", "codes")))

    explodeRows(order1) shouldBe Seq(
      Json.obj("ORDER_ID" -> "O1", "tags" -> "a", "codes" -> 1, "tags_index" -> 0),
      Json.obj("ORDER_ID" -> "O1", "tags" -> "b", "tags_index" -> 1),
      Json.obj("ORDER_ID" -> "O1", "tags" -> "c", "tags_index" -> 2)
    )
    explodeRows(order3)

    explodeRows.sourceRowCount.get shouldBe 2
    explodeRows.rowCount.get shouldBe 4
    // an undefined array is empty
    explodeRows.lengthsDifferCount.get shouldBe 2
    explodeRows.fields.map(_.name) shouldBe Seq("ORDER_ID", "tags", "codes", "tags_index")
  }

  it should "give the fields of a Json element's keys (nested objects flattened), prefixed, with their values converted to the types" in {
    val itemsSpec = spec(Seq("items"), keyPrefix = Some("item_"))
    val explodeRows = rows(itemsSpec, itemKeyTypes, Some(itemsCategoryId))

    explodeRows(order1) shouldBe Seq(
      Json.obj("ORDER_ID" -> "O1", "item_name" -> "pen", "item_price" -> 1.5, "item_size_w" -> 2, "item_size_h" -> 3, "items_index" -> 0),
      Json.obj("ORDER_ID" -> "O1", "item_name" -> "ink", "item_price" -> 4.0, "items_index" -> 1)
    )

    explodeRows.fields shouldBe Seq(
      orderIdField,
      Field("item_name", None, FieldTypeId.String, categoryId = Some(itemsCategoryId)),
      Field("item_price", None, FieldTypeId.Double, categoryId = Some(itemsCategoryId)),
      Field("item_size_w", None, FieldTypeId.Integer, categoryId = Some(itemsCategoryId)),
      Field("item_size_h", None, FieldTypeId.Integer, categoryId = Some(itemsCategoryId)),
      Field("items_index", None, FieldTypeId.Integer, categoryId = Some(itemsCategoryId))
    )
    explodeRows.categoryFieldNames shouldBe Seq("item_name", "item_price", "item_size_w", "item_size_h", "items_index")
  }

  it should "give a key's field its enum values and the listed label" in {
    val explodeRows = rows(
      spec(Seq("items"), jsonKeys = Seq(ExplodeJsonKey("name", label = Some("Item Name")))),
      Seq("name" -> FieldTypeSpec(FieldTypeId.Enum, enumValues = Map(0L -> "ink", 1L -> "pen")))
    )

    explodeRows.fields.find(_.name == "name") shouldBe Some(
      Field("name", Some("Item Name"), FieldTypeId.Enum, enumValues = Map("0" -> "ink", "1" -> "pen"))
    )
    explodeRows(order1).map(row => (row \ "name").as[Int]) shouldBe Seq(1, 0)
  }

  it should "explode a Json array together with a scalar array" in {
    rows(spec(Seq("tags", "items")), itemKeyTypes.take(1)).apply(order1) shouldBe Seq(
      Json.obj("ORDER_ID" -> "O1", "tags" -> "a", "name" -> "pen", "tags_index" -> 0),
      Json.obj("ORDER_ID" -> "O1", "tags" -> "b", "name" -> "ink", "tags_index" -> 1),
      Json.obj("ORDER_ID" -> "O1", "tags" -> "c", "tags_index" -> 2)
    )
  }

  it should "give the Json elements (flattened) and the keys: the listed ones, then the found ones unless only the listed are kept" in {
    val itemsPlan = plan(spec(Seq("items"), jsonKeys = Seq(ExplodeJsonKey("price", Some(FieldTypeId.String)), ExplodeJsonKey("color"))))

    itemsPlan.jsonElements(order1) shouldBe Seq(
      Json.obj("name" -> "pen", "price" -> "1.5", "size_w" -> 2, "size_h" -> 3),
      Json.obj("name" -> "ink", "price" -> 4)
    )
    itemsPlan.jsonElements(order2) shouldBe Nil
    itemsPlan.findsKeys shouldBe true
    itemsPlan.keys(Seq("name", "price", "size_w")) shouldBe Seq("price", "color", "name", "size_w")
    itemsPlan.declaredType("price").map(_.spec) shouldBe Some(FieldTypeSpec(FieldTypeId.String))
    itemsPlan.declaredType("color") shouldBe None

    val listedPlan = plan(spec(Seq("items"), jsonKeys = Seq(ExplodeJsonKey("price")), onlyListedKeys = true))
    listedPlan.findsKeys shouldBe false
    listedPlan.keys(Nil) shouldBe Seq("price")

    // no Json array
    plan(spec()).findsKeys shouldBe false
    plan(spec()).keys(Seq("name")) shouldBe Nil
  }

  it should "take only the first elements of a row, up to the max" in {
    val explodeRows = rows(spec(Seq("tags", "items"), maxElements = Some(1)), itemKeyTypes.take(1))

    explodeRows(order1) shouldBe Seq(Json.obj("ORDER_ID" -> "O1", "tags" -> "a", "name" -> "pen", "tags_index" -> 0))
    explodeRows.cutCount.get shouldBe 1
    plan(spec(Seq("items"), maxElements = Some(1))).jsonElements(order1).size shouldBe 1
  }

  it should "add the parent id and name the index as given, and read only the fields used" in {
    val parentSpec = spec(indexFieldName = Some("position"), parentIdFieldName = Some("order_ref"))

    rows(parentSpec).apply(order1).head shouldBe
      Json.obj("ORDER_ID" -> "O1", "tags" -> "a", "position" -> 0, "order_ref" -> orderId.stringify)
    rows(parentSpec).fields.map(field => (field.name, field.fieldType)).takeRight(2) shouldBe
      Seq(("position", FieldTypeId.Integer), ("order_ref", FieldTypeId.String))

    plan(parentSpec).projection shouldBe Seq("ORDER_ID", "tags", JsObjectIdentity.name)
    plan(spec(Seq("tags", "items"), copyFieldNames = Seq("CUSTOMER"))).projection shouldBe Seq("CUSTOMER", "tags", "items")
  }

  it should "fail on a Json element that isn't an object, or a value not valid for its key's type" in {
    val badElement = Json.obj("items" -> Json.arr(Json.obj("name" -> "pen"), "pencil"))
    val badValue = Json.obj("items" -> Json.arr(Json.obj("price" -> "cheap")))

    val itemsSpec = spec(Seq("items"))

    Try(plan(itemsSpec).jsonElements(badElement)).failed.get.getMessage should include("isn't an object: \"pencil\"")
    Try(rows(itemsSpec, itemKeyTypes)(badElement)).failed.get.getMessage should include("isn't an object")

    val error = Try(rows(itemsSpec, itemKeyTypes)(badValue)).failed.get
    error shouldBe an[AdaException]
    error.getMessage should include("The value \"cheap\" of the key 'price' of 'items' isn't a valid Double")
  }

  it should "give no row for an index whose elements are all null, keeping the indices" in {
    val nullsRow = Json.obj("ORDER_ID" -> "O5", "tags" -> Json.arr("a", JsNull, "c"), "codes" -> Json.arr(JsNull, JsNull, 0))

    rows(spec()).apply(nullsRow) shouldBe Seq(
      Json.obj("ORDER_ID" -> "O5", "tags" -> "a", "tags_index" -> 0),
      Json.obj("ORDER_ID" -> "O5", "tags" -> "c", "tags_index" -> 2)
    )
    rows(spec(Seq("tags", "codes"))).apply(nullsRow).map(row => (row \ "tags_index").as[Int]) shouldBe Seq(0, 2)
    rows(spec(Seq("items"), keepEmpty = true), itemKeyTypes)(Json.obj("ORDER_ID" -> "O6", "items" -> Json.arr(JsNull))) shouldBe
      Seq(Json.obj("ORDER_ID" -> "O6"))
  }

  it should "convert a number or a boolean to the label of an inferred enum" in {
    val enumRows = rows(
      spec(Seq("items")),
      Seq(
        "price" -> FieldTypeSpec(FieldTypeId.Enum, enumValues = Map(0L -> "1.5", 1L -> "4", 2L -> "cheap")),
        "gift" -> FieldTypeSpec(FieldTypeId.Enum, isArray = true, enumValues = Map(0L -> "false", 1L -> "true", 2L -> "unknown"))
      )
    )

    enumRows(Json.obj("items" -> Json.arr(
      Json.obj("price" -> 4, "gift" -> Json.arr(true, "unknown")),
      Json.obj("price" -> "1.5", "gift" -> false)
    ))) shouldBe Seq(
      Json.obj("price" -> 1, "gift" -> Json.arr(1, 2), "items_index" -> 0),
      Json.obj("price" -> 0, "gift" -> Json.arr(0), "items_index" -> 1)
    )
  }

  it should "keep a string as it is (not a null alias), except an empty one" in {
    val stringRows = rows(spec(Seq("items")), Seq("name" -> FieldTypeSpec(FieldTypeId.String)))

    stringRows(Json.obj("items" -> Json.arr(Json.obj("name" -> "Na"), Json.obj("name" -> "null"), Json.obj("name" -> "")))) shouldBe Seq(
      Json.obj("name" -> "Na", "items_index" -> 0),
      Json.obj("name" -> "null", "items_index" -> 1),
      Json.obj("items_index" -> 2)
    )
  }

  it should "keep the object of a key declared as Json whole, and fail on keys that are the same once flattened" in {
    val jsonKeySpec = spec(Seq("items"), jsonKeys = Seq(ExplodeJsonKey("size", Some(FieldTypeId.Json))))
    val jsonKeyPlan = plan(jsonKeySpec)

    jsonKeyPlan.jsonElements(order1).head shouldBe Json.obj("name" -> "pen", "price" -> "1.5", "size" -> Json.obj("w" -> 2, "h" -> 3))
    rows(jsonKeySpec, Seq("size" -> FieldTypeSpec(FieldTypeId.Json))).apply(order1).head shouldBe
      Json.obj("ORDER_ID" -> "O1", "size" -> Json.obj("w" -> 2, "h" -> 3), "items_index" -> 0)

    val error = Try(plan(spec(Seq("items"))).jsonElements(Json.obj("items" -> Json.arr(Json.obj("size" -> Json.obj("w" -> 2), "size_w" -> 3))))).failed.get
    error shouldBe an[AdaException]
    error.getMessage should include("has the key(s) size_w twice")
  }

  it should "replace the characters other than letters and digits in a key's field name, labelled by the key" in {
    val explodeRows = rows(
      spec(Seq("items"), keyPrefix = Some("item-"), jsonKeys = Seq(ExplodeJsonKey("unit price", label = Some("Unit Price")))),
      Seq("ref.low" -> FieldTypeSpec(FieldTypeId.Double), "unit price" -> FieldTypeSpec(FieldTypeId.Double), "name" -> FieldTypeSpec(FieldTypeId.String))
    )

    explodeRows.fields.map(field => (field.name, field.label)).take(4) shouldBe Seq(
      ("ORDER_ID", Some("Order Id")),
      ("item_ref_low", Some("ref.low")),
      ("item_unit_price", Some("Unit Price")),
      ("item_name", Some("name"))
    )
    explodeRows(Json.obj("items" -> Json.arr(Json.obj("ref.low" -> 3.9, "unit price" -> 2)))) shouldBe
      Seq(Json.obj("item_ref_low" -> 3.9, "item_unit_price" -> 2.0, "items_index" -> 0))

    // with no prefix, a key that is a field name has no label
    rows(spec(Seq("items")), Seq("name" -> FieldTypeSpec(FieldTypeId.String))).fields.find(_.name == "name").get.label shouldBe None
  }

  it should "check the values of the keys with a declared type" in {
    val declaredPlan = plan(spec(Seq("items"), jsonKeys = Seq(ExplodeJsonKey("price", Some(FieldTypeId.Double)), ExplodeJsonKey("name"))))

    declaredPlan.hasDeclaredTypes shouldBe true
    declaredPlan.jsonElements(order1).foreach(declaredPlan.checkDeclaredValues)

    Try(declaredPlan.checkDeclaredValues(Json.obj("price" -> "cheap"))).failed.get.getMessage should include("isn't a valid Double")
    plan(spec(Seq("items"))).hasDeclaredTypes shouldBe false
  }

  it should "refuse result fields with the same name" in {
    failure(spec(copyFieldNames = Seq("ORDER_ID", "quantity"), indexFieldName = Some("quantity"))) should include("quantity")
    failure(spec(parentIdFieldName = Some(JsObjectIdentity.name))) should include(s"'${JsObjectIdentity.name}' can't be a result field")
    // the id's name in Elasticsearch
    failure(spec(indexFieldName = Some("__id"))) should include("'__id' can't be a result field")
    failure(spec(Seq("items"), copyFieldNames = Seq("CUSTOMER"), jsonKeys = Seq(ExplodeJsonKey("CUSTOMER")))) should include("CUSTOMER")

    // a found key, known only with the types
    val error = Try(rows(spec(Seq("items"), copyFieldNames = Seq("CUSTOMER")), Seq("CUSTOMER" -> FieldTypeSpec(FieldTypeId.String)))).failed.get
    error.getMessage should include("Several result fields would have the name(s) CUSTOMER")
    error.getMessage should include("set a key prefix")

    // with a prefix, fine
    rows(spec(Seq("items"), copyFieldNames = Seq("CUSTOMER"), keyPrefix = Some("item_")), Seq("CUSTOMER" -> FieldTypeSpec(FieldTypeId.String)))
      .fields.map(_.name) shouldBe Seq("CUSTOMER", "item_CUSTOMER", "items_index")
  }

  it should "refuse an invalid spec" in {
    failure(spec(Nil)) should include("No array field")
    failure(spec(Seq("tags", "tags"))) should include("Duplicate array field(s): tags")
    failure(spec(Seq("missing"))) should include("the field 'missing' not found")
    failure(spec(Seq("quantity"))) should include("the field 'quantity' isn't an array")
    failure(spec(Seq("items", "other_items"))) should include("Only one Json array")
    failure(spec(copyFieldNames = Seq(JsObjectIdentity.name))) should include("can't be copied")
    failure(spec(copyFieldNames = Seq("tags"))) should include("the field 'tags' is an exploded array")
    failure(spec(copyFieldNames = Seq("missing"))) should include("Copy: the field 'missing' not found")
    failure(spec(jsonKeys = Seq(ExplodeJsonKey("name")))) should include("no Json array")
    failure(spec(Seq("items"), onlyListedKeys = true)) should include("none is listed")
    failure(spec(Seq("items"), jsonKeys = Seq(ExplodeJsonKey("name", Some(FieldTypeId.Enum))))) should include("the type Enum can't be declared")
    failure(spec(Seq("items"), jsonKeys = Seq(ExplodeJsonKey("name", isArray = true)))) should include("an array needs a type")
    failure(spec(Seq("items"), jsonKeys = Seq(ExplodeJsonKey("name"), ExplodeJsonKey("name")))) should include("Duplicate Json key(s): name")
    failure(spec(maxElements = Some(0))) should include("at least 1")
    failure(spec(keyPrefix = Some(" "))) should include("key prefix is empty")
    failure(spec(indexFieldName = Some(""))) should include("index field's name is empty")
  }
}
