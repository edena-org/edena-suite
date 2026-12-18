package org.edena.store.elastic.json.format

import com.sksamuel.elastic4s.ElasticClient
import com.sksamuel.elastic4s.ElasticDsl._
import org.edena.core.UUIDIdentity
import org.edena.core.store.Criterion._
import org.edena.core.store._
import org.edena.store.elastic._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import play.api.libs.json._

import java.util.UUID
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}
import scala.util.Random

case class LabFlag(name: String, level: Option[Int])
case class LabItem(code: String, value: Option[Int], flags: Seq[LabFlag])
case class LabRecord(id: Option[UUID], group: String, age: Option[Int], labs: Seq[LabItem])

object LabRecord {
  implicit val flagFormat: OFormat[LabFlag] = Json.format[LabFlag]
  implicit val itemFormat: OFormat[LabItem] = Json.format[LabItem]
  implicit val format: OFormat[LabRecord] = Json.format[LabRecord]

  implicit object LabRecordIdentity extends UUIDIdentity[LabRecord] {
    override val name = "id"
    override def of(entity: LabRecord) = entity.id
    override protected def set(entity: LabRecord, id: Option[UUID]) = entity.copy(id = id)
  }
}

/** Random criteria with `Not` and `NestedCriterion` on two nested levels, compared with their evaluation in memory. */
class ElasticNestedCriterionTest extends AnyFlatSpec with BeforeAndAfterAll with ElasticBaseTest {

  private lazy val client = instance[ElasticClient[Future]]
  private lazy val admin = ElasticIndexAdmin(client)
  private val indexName = "edena-test-nested-criterion"

  private lazy val store = ElasticFormatStores.crud[LabRecord, UUID](
    client,
    indexName,
    Seq(
      keywordField("id"),
      keywordField("group"),
      intField("age"),
      nestedField("labs").fields(
        keywordField("code"),
        intField("value"),
        nestedField("flags").fields(keywordField("name"), intField("level"))
      )
    ),
    ElasticSetting(shards = 1, replicas = 0)
  )

  private val random = new Random(20261218)

  private def pick[T](values: T*): T = values(random.nextInt(values.size))
  private def optional[T](value: => T): Option[T] = if (random.nextInt(5) == 0) None else Some(value)
  private def some[T](max: Int)(value: => T): Seq[T] = List.fill(random.nextInt(max + 1))(value)

  private val records = List.fill(300)(
    LabRecord(
      Some(UUID.randomUUID()),
      pick("a", "b", "c"),
      optional(random.nextInt(6)),
      some(3)(
        LabItem(pick("x", "y", "z"), optional(random.nextInt(6)), some(2)(LabFlag(pick("f", "g"), optional(random.nextInt(4)))))
      )
    )
  )

  private def await[T](future: Future[T]): T = Await.result(future, 1.minute)

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    await(admin.delete(Seq(indexName)))
    await(store.ensureIndex())
    await(store.save(records))
    await(store.refresh)
  }

  override protected def afterAll(): Unit = {
    await(admin.delete(Seq(indexName)))
    super.afterAll()
  }

  ///////////////////////////
  // Evaluation in memory  //
  ///////////////////////////

  private val nestedPaths = Seq("labs", "labs.flags")

  // `item` is the one at `scope` ("" for the record)
  private def matches(criterion: Criterion, scope: String, item: JsObject): Boolean = {
    def conditions(criteria: Iterable[Criterion]) = criteria.filterNot(isEmpty)

    // the items at the path under the current one
    def items(path: String): Seq[JsObject] =
      nestedPaths
        .filter(nested => (nested == path || path.startsWith(nested + ".")) && (scope.isEmpty || nested.startsWith(scope + ".")))
        .foldLeft(Seq(item)) { (current, nested) =>
          current.flatMap(json => (json \ nested.split('.').last).as[Seq[JsObject]])
        }

    criterion match {
      case _ if isEmpty(criterion) => true
      case And(criteria)           => conditions(criteria).forall(matches(_, scope, item))
      case Or(criteria)            => conditions(criteria).exists(matches(_, scope, item))
      case Not(criterion)          => !matches(criterion, scope, item)
      case NestedCriterion(path, criterion) => items(path).exists(matches(criterion, path, _))
      case c: ValueCriterion[_] =>
        val name = c.fieldName.split('.').last
        val parent = c.fieldName.split('.').init.mkString(".")
        (if (parent == scope) Seq(item) else items(parent)).exists(json => matchesValue(c, (json \ name).toOption))
      case NoCriterion => true
    }
  }

  private def isEmpty(criterion: Criterion): Boolean =
    criterion match {
      case NoCriterion   => true
      case And(criteria) => criteria.forall(isEmpty)
      case Or(criteria)  => criteria.forall(isEmpty)
      case _             => false
    }

  private def matchesValue(criterion: ValueCriterion[_], value: Option[JsValue]): Boolean = {
    def json(expected: Any) = expected match {
      case x: Int => JsNumber(x)
      case x      => JsString(x.toString)
    }

    criterion match {
      case EqualsCriterion(_, expected)    => value.contains(json(expected))
      case NotEqualsCriterion(_, expected) => !value.contains(json(expected))
      case InCriterion(_, expected)        => value.exists(expected.map(json).contains)
      case EqualsNullCriterion(_)          => value.isEmpty
      case NotEqualsNullCriterion(_)       => value.isDefined
      case GreaterCriterion(_, expected)   => value.exists(_.as[Int] > expected.toString.toInt)
      case other                           => fail(s"unexpected criterion $other")
    }
  }

  ///////////////////////
  // Random criteria   //
  ///////////////////////

  private def randomCriterion(depth: Int, scope: String): Criterion = {
    def text(name: String, values: String*): Criterion =
      pick[() => Criterion](
        () => name #== pick(values: _*), () => name #!= pick(values: _*), () => name #-> Seq(pick(values: _*), pick(values: _*))
      )()
    def number(name: String): Criterion =
      pick[() => Criterion](() => name #> random.nextInt(5), () => name #== random.nextInt(5), () => EqualsNullCriterion(name), () => NotEqualsNullCriterion(name))()

    val flagLeaves = Seq(() => text("labs.flags.name", "f", "g"), () => number("labs.flags.level"))
    val labLeaves = flagLeaves ++ Seq(() => text("labs.code", "x", "y", "z"), () => number("labs.value"))
    val leaves = scope match {
      case "labs.flags" => flagLeaves
      case "labs"       => labLeaves
      case _            => labLeaves ++ Seq(() => text("group", "a", "b", "c"), () => number("age"))
    }
    val paths = nestedPaths.filter(path => scope.isEmpty || path.startsWith(scope + "."))

    def sub(scope: String = scope) = randomCriterion(depth - 1, scope)

    random.nextInt(if (depth == 0) 3 else 12) match {
      case 0 if random.nextInt(5) == 0 => NoCriterion
      case 0 | 1 | 2                   => pick(leaves: _*)()
      case 3 | 4 | 5                   => And(List.fill(2)(sub()))
      case 6 | 7                       => Or(List.fill(2)(sub()))
      case 8 | 9                       => Not(sub())
      case _ if paths.nonEmpty =>
        val path = pick(paths: _*)
        NestedCriterion(path, sub(path))
      case _ => pick(leaves: _*)()
    }
  }

  private def expectedIds(criterion: Criterion) =
    records.filter(record => matches(criterion, "", Json.toJson(record).as[JsObject])).flatMap(_.id).toSet

  "A nested criterion" should "match a single item, unlike separate conditions" in {
    val conditions = ("labs.code" #== "x") AND ("labs.value" #> 3)
    def ids(criterion: Criterion) = await(store.find(criterion)).flatMap(_.id).toSet

    val sameItem = records
      .filter(_.labs.exists(lab => lab.code == "x" && lab.value.exists(_ > 3)))
      .flatMap(_.id)
      .toSet

    ids(NestedCriterion("labs", conditions)) shouldBe sameItem
    ids(conditions).size should be > sameItem.size
    ids(Not("labs.code" #== "x")) shouldBe records.filterNot(_.labs.exists(_.code == "x")).flatMap(_.id).toSet
    ids(NestedCriterion("labs", NoCriterion)) shouldBe records.filter(_.labs.nonEmpty).flatMap(_.id).toSet
    ids(Not(NoCriterion)) shouldBe empty
  }

  "Random criteria" should "match the same records as in memory, by find, count and omni search" in {
    val results = (1 to 500).map { index =>
      val criterion = randomCriterion(4, "")
      val expected = expectedIds(criterion)

      withClue(s"$index. $criterion: ") {
        await(store.find(criterion)).flatMap(_.id).toSet shouldBe expected
        if (index % 5 == 0) {
          await(store.count(criterion)) shouldBe expected.size
          await(store.countOmni(requiredCriterion = criterion)) shouldBe expected.size
        }
      }
      expected.size
    }

    // most of them neither match everything nor nothing
    results.count(size => size > 0 && size < records.size) should be > 250
  }
}
