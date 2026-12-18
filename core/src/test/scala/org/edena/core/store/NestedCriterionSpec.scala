package org.edena.core.store

import org.edena.core.store.Criterion._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class NestedCriterionSpec extends AnyFlatSpec with Matchers {

  "A nested criterion" should "have its conditions' field names, or its path if there are none" in {
    NestedCriterion("items", ("items.code" #== "x") AND ("items.value" #> 8)).fieldNames shouldBe Seq("items.code", "items.value")
    NestedCriterion("items", NoCriterion).fieldNames shouldBe Seq("items")
    Not(NestedCriterion("items", And())).fieldNames shouldBe Seq("items")
  }

  it should "refuse a condition outside its path, at any depth" in {
    val outside = Seq[Criterion](
      "age" #> 5,
      EqualsNullCriterion("items"),
      "itemsother.code" #== "x",
      ("items.code" #== "x") AND ("others.code" #== "x"),
      Or_("items.code" #== "x", Not("age" #> 5)),
      NestedCriterion("others", "others.code" #== "x"),
      NestedCriterion("items", "items.code" #== "x"),
      Not(NestedCriterion("others", NoCriterion))
    )

    outside.foreach { criterion =>
      withClue(criterion) {
        an[IllegalArgumentException] should be thrownBy NestedCriterion("items", criterion)
      }
    }

    NestedCriterion("items", NestedCriterion("items.parts", "items.parts.id" #== 1)).fieldNames shouldBe Seq("items.parts.id")
  }

  "The field names" should "be changed in all the criteria" in {
    val values = Seq[String => Criterion](
      _ #== 1, EqualsNullCriterion(_), _ #!= 1, NotEqualsNullCriterion(_), _ #~ "x", _ #!~ "x", _ #-> Seq(1), _ #!-> Seq(1), _ #> 1, _ #>= 1, _ #< 1, _ #<= 1,
      ContainsWordsCriterion(_, "x")
    )
    def criterion(prefix: String) = And_(
      Or(values.map(_(prefix + "a.b"))),
      NoCriterion,
      Not(NestedCriterion(prefix + "a", NestedCriterion(prefix + "a.c", prefix + "a.c.d" #== 1)))
    )

    criterion("").mapFieldNames("root." + _) shouldBe criterion("root.")
    criterion("root.").mapFieldNames(_.stripPrefix("root.")) shouldBe criterion("")
  }
}
