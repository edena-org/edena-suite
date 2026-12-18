package org.edena.store.elastic.criterion

import com.sksamuel.elastic4s.ElasticClient
import com.sksamuel.elastic4s.ElasticDsl.{must, should => anyOf}
import com.sksamuel.elastic4s.requests.get.GetResponse
import com.sksamuel.elastic4s.requests.searches.SearchHit
import com.sksamuel.elastic4s.requests.searches.queries._
import com.sksamuel.elastic4s.requests.searches.queries.compound.BoolQuery
import com.sksamuel.elastic4s.requests.searches.queries.matches.{MatchAllQuery, MatchNoneQuery}
import com.sksamuel.elastic4s.requests.searches.term.TermQuery
import org.edena.core.DefaultTypes.Seq
import org.edena.core.store.Criterion._
import org.edena.core.store._
import org.edena.store.elastic._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.Future

/** The translation of criteria to queries (no Elasticsearch needed). */
class ElasticCriterionQueryTest extends AnyFlatSpec with Matchers {

  private object store
      extends ElasticReadonlyStore[Map[String, Any], String]("items", "_id", ElasticSetting())
      with ElasticReadonlyStoreExtraImpl[Map[String, Any], String] {
    override protected val client: ElasticClient[Future] = null // never called
    override protected lazy val nestedFieldNames = Set("labs", "labs.flags", "visits")

    override protected def serializeGetResult(response: GetResponse) = None
    override protected def serializeSearchHit(result: SearchHit) = Map.empty[String, Any]
    override protected def serializeProjectionFieldMap(projection: Seq[String], fieldMap: Map[String, Any]) = fieldMap
    override protected def fieldsToValueMap(fields: Map[String, Any]) = fields

    def query(criterion: Criterion): Option[Query] = toQuery(criterion)
    def fuzzyQuery(criterion: Criterion, field: String): Option[Query] =
      toQueryFuzzy(criterion, field, FuzzySearchSettings())
  }

  private val code = TermQuery("labs.code", "x")
  private val high = RangeQuery("labs.value") gt "8"
  private val flag = TermQuery("labs.flags.name", "f")

  "The criteria without a scope" should "be wrapped each in its own nested queries" in {
    store.query(NoCriterion) shouldBe None
    store.query(And()) shouldBe None
    store.query("name" #== "x") shouldBe Some(TermQuery("name", "x"))
    store.query(("labs.code" #== "x") AND ("labs.value" #> 8)) shouldBe
      Some(must(Seq(NestedQuery("labs", code), NestedQuery("labs", high))))
    store.query(("labs.flags.name" #== "f") OR EqualsNullCriterion("name")) shouldBe
      Some(anyOf(Seq(
        NestedQuery("labs", NestedQuery("labs.flags", flag)),
        BoolQuery().not(ExistsQuery("name"))
      )))
    store.query("labs.code" #!= "x") shouldBe Some(NestedQuery("labs", BoolQuery().not(code)))
  }

  "A nested criterion" should "be a single nested query, its conditions wrapped only below its path" in {
    store.query(NestedCriterion("labs", And_("labs.code" #== "x", "labs.value" #> 8, "labs.flags.name" #== "f"))) shouldBe
      Some(NestedQuery("labs", must(Seq(code, high, NestedQuery("labs.flags", flag)))))

    store.query(NestedCriterion("labs.flags", "labs.flags.name" #== "f")) shouldBe
      Some(NestedQuery("labs", NestedQuery("labs.flags", flag)))

    store.query(NestedCriterion("labs", NestedCriterion("labs.flags", "labs.flags.name" #== "f"))) shouldBe
      Some(NestedQuery("labs", NestedQuery("labs.flags", flag)))
  }

  it should "match any item if it has no condition" in {
    store.query(NestedCriterion("labs", NoCriterion)) shouldBe Some(NestedQuery("labs", MatchAllQuery()))
    store.query(NestedCriterion("labs", Or())) shouldBe Some(NestedQuery("labs", MatchAllQuery()))
  }

  it should "be refused on a path that isn't nested" in {
    val error = intercept[IllegalArgumentException](store.query(Not(NestedCriterion("address", "address.city" #== "x"))))
    error.getMessage should include("address")
  }

  "Not" should "negate where it stands: the whole nested query, or a condition of its item" in {
    store.query(Not("labs.code" #== "x")) shouldBe Some(BoolQuery().not(NestedQuery("labs", code)))
    store.query(Not(NestedCriterion("labs", "labs.code" #== "x"))) shouldBe
      Some(BoolQuery().not(NestedQuery("labs", code)))
    store.query(NestedCriterion("labs", Not("labs.code" #== "x"))) shouldBe
      Some(NestedQuery("labs", BoolQuery().not(code)))
  }

  it should "match nothing if it negates no condition" in {
    store.query(Not(NoCriterion)) shouldBe Some(MatchNoneQuery())
    store.query(Not(And_(NoCriterion, Or()))) shouldBe Some(MatchNoneQuery())
    store.query(Not(Not(NoCriterion))) shouldBe Some(BoolQuery().not(MatchNoneQuery()))
  }

  "The fuzzy query" should "keep the scope, with only the given field fuzzy" in {
    store.fuzzyQuery("name" #== "x", "name") shouldBe Some(FuzzyQuery("name", "x"))
    store.fuzzyQuery("labs.code" #== "x", "labs.code") shouldBe Some(NestedQuery("labs", FuzzyQuery("labs.code", "x")))
    store.fuzzyQuery(Not(NestedCriterion("labs", ("labs.code" #== "x") AND ("labs.value" #> 8))), "labs.code") shouldBe
      Some(BoolQuery().not(NestedQuery("labs", must(Seq(FuzzyQuery("labs.code", "x"), high)))))
  }
}
