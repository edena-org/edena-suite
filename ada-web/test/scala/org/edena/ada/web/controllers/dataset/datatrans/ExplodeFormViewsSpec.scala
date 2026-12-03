package org.edena.ada.web.controllers.dataset.datatrans

import org.edena.ada.server.models.StorageType
import org.edena.ada.server.models.datatrans.ExplodeJsonKey
import org.edena.core.field.FieldTypeId
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ExplodeFormViewsSpec extends AnyFlatSpec with Matchers {

  private val form = ExplodeFormViews.form

  private val required = Map(
    "sourceDataSetId" -> "lab.reports",
    "arrayFieldNames" -> "measurements",
    "resultDataSetSpec.id" -> "lab.measurements",
    "resultDataSetSpec.name" -> "Measurements",
    "resultDataSetSpec.storageType" -> StorageType.ElasticSearch.toString,
    "scheduled" -> "false"
  )

  "The explode form" should "bind the arrays, with no copied fields, keys or options by default" in {
    val bound = form.bind(required)

    bound.errors shouldBe Nil
    val spec = bound.get
    spec.sourceDataSetId shouldBe "lab.reports"
    spec.arrayFieldNames shouldBe Seq("measurements")
    spec.copyFieldNames shouldBe Nil
    spec.jsonKeys shouldBe Nil
    spec.keyPrefix shouldBe None
    spec.onlyListedKeys shouldBe false
    spec.indexFieldName shouldBe None
    spec.parentIdFieldName shouldBe None
    spec.keepEmpty shouldBe false
    spec.maxElements shouldBe None
    spec.maxEnumValuesCount shouldBe None
  }

  it should "bind several arrays, the copied fields (comma-separated), the Json keys (JSON) and the options" in {
    val bound = form.bind(required ++ Map(
      "arrayFieldNames" -> "keywords, measurements",
      "copyFieldNames" -> "REPORT_ID, SUBJECT_ID",
      "jsonKeys" -> """[{"key": "code", "fieldType": "String", "label": "Code"}, {"key": "value"}]""",
      "keyPrefix" -> "lab_",
      "onlyListedKeys" -> "true",
      "parentIdFieldName" -> "report_ref",
      "keepEmpty" -> "true",
      "maxElements" -> "50",
      "categoryName" -> "Labs",
      "maxEnumValuesCount" -> "0",
      "minTextLength" -> "100"
    ))

    bound.errors shouldBe Nil
    val spec = bound.get
    spec.arrayFieldNames shouldBe Seq("keywords", "measurements")
    spec.copyFieldNames shouldBe Seq("REPORT_ID", "SUBJECT_ID")
    spec.jsonKeys shouldBe Seq(ExplodeJsonKey("code", Some(FieldTypeId.String), label = Some("Code")), ExplodeJsonKey("value"))
    spec.keyPrefix shouldBe Some("lab_")
    spec.onlyListedKeys shouldBe true
    spec.parentIdFieldName shouldBe Some("report_ref")
    spec.keepEmpty shouldBe true
    spec.maxElements shouldBe Some(50)
    spec.categoryName shouldBe Some("Labs")
    spec.maxEnumValuesCount shouldBe Some(0)
    spec.minTextLength shouldBe Some(100)
  }

  it should "report an invalid JSON with its paths, and no array" in {
    def errors(data: Map[String, String]) = form.bind(data).errors.map(error => (error.key, error.message))

    val Seq((key, message)) = errors(required + ("jsonKeys" -> """[{"key": "code", "fieldType": "Number"}]"""))
    key shouldBe "jsonKeys"
    message should include("(0)/fieldType")

    errors(required + ("jsonKeys" -> "[{")).map(_._1) shouldBe Seq("jsonKeys")
    errors(required + ("arrayFieldNames" -> " ")) shouldBe Seq(("arrayFieldNames", "At least one array field required."))
  }

  it should "fill back an existing transformation (for the edit page)" in {
    val spec = form.bind(required ++ Map(
      "copyFieldNames" -> "REPORT_ID",
      "jsonKeys" -> """[{"key": "code", "fieldType": "String"}]"""
    )).get
    val refilled = form.fill(spec)

    refilled("arrayFieldNames").value shouldBe Some("measurements")
    refilled("copyFieldNames").value shouldBe Some("REPORT_ID")
    refilled("jsonKeys").value.get should include("\"code\"")
    form.bind(refilled.data).get shouldBe spec.copy(timeCreated = form.bind(refilled.data).get.timeCreated)
  }
}
