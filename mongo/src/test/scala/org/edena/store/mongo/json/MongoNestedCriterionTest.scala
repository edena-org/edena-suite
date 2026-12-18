package org.edena.store.mongo.json

import com.google.inject.Key
import com.google.inject.name.Names
import org.edena.core.store.Criterion._
import org.edena.core.store._
import org.edena.store.mongo.{MongoBaseTest, MongoJsonCrudStoreFactory, MongoJsonModule}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import play.api.libs.json.{JsObject, Json}

import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/** `Not` and `NestedCriterion` in Mongo. */
class MongoNestedCriterionTest extends AnyFlatSpec with BeforeAndAfterAll with MongoBaseTest {

  override protected val modules = super.modules ++ Seq(new MongoJsonModule())

  private lazy val store = injector.getInstance(
    Key.get(classOf[MongoJsonCrudStoreFactory], Names.named("MongoJsonCrudStoreFactory"))
  )("test_nested_criterion", Nil, false)

  private def lab(code: String, value: Int, flags: String*) =
    Json.obj("code" -> code, "value" -> value, "flags" -> flags.map(flag => Json.obj("name" -> flag)))

  private val docs = Seq(
    Json.obj("name" -> "same", "labs" -> Seq(lab("x", 9, "f"), lab("y", 1))),
    Json.obj("name" -> "different", "labs" -> Seq(lab("x", 1, "g"), lab("y", 9, "f"))),
    Json.obj("name" -> "other", "labs" -> Seq(lab("y", 9))),
    Json.obj("name" -> "empty", "labs" -> Json.arr()),
    Json.obj("name" -> "missing")
  )

  private def await[T](future: Future[T]): T = Await.result(future, 1.minute)

  override def beforeAll(): Unit = {
    super.beforeAll()
    await(store.deleteAll)
    await(store.save(docs))
  }

  override def afterAll(): Unit = {
    await(store.deleteAll)
    super.afterAll()
  }

  private def names(criterion: Criterion): Set[String] = {
    val found = await(store.find(criterion)).map((json: JsObject) => (json \ "name").as[String]).toSet
    await(store.count(criterion)) shouldBe found.size
    found
  }

  private val conditions = ("labs.code" #== "x") AND ("labs.value" #> 8)

  "A nested criterion" should "match a single item" in {
    names(conditions) shouldBe Set("same", "different")
    names(NestedCriterion("labs", conditions)) shouldBe Set("same")
    names(NestedCriterion("labs", ("labs.code" #== "x") AND Not("labs.value" #> 8))) shouldBe Set("different")
    names(NestedCriterion("labs", ("labs.code" #== "x") AND NestedCriterion("labs.flags", "labs.flags.name" #== "f"))) shouldBe
      Set("same")
    names(NestedCriterion("labs.flags", "labs.flags.name" #== "g")) shouldBe Set("different")
  }

  it should "match any item if it has no condition" in {
    names(NestedCriterion("labs", NoCriterion)) shouldBe Set("same", "different", "other")
    names(NestedCriterion("labs", Not(NoCriterion))) shouldBe empty
  }

  "Not" should "match the documents its criterion doesn't, incl. those without the field" in {
    names(Not("labs.code" #== "x")) shouldBe Set("other", "empty", "missing")
    names(Not(NestedCriterion("labs", conditions))) shouldBe Set("different", "other", "empty", "missing")
    names(Not(("name" #== "same") OR ("name" #== "other"))) shouldBe Set("different", "empty", "missing")
    names(Not(Not("name" #== "same"))) shouldBe Set("same")
    names(Not(NoCriterion)) shouldBe empty
  }
}
