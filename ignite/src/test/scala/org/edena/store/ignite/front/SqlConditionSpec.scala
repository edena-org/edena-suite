package org.edena.store.ignite.front

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.Properties

/** The connected and negated SQL conditions, run by H2 (the SQL engine of Ignite). */
class SqlConditionSpec extends AnyFlatSpec with Matchers {

  import AbstractCacheWrappingCrudStore.{joinSql, negateSql}

  // rows 1 to 3, the last with a null
  private def ids(condition: String): Seq[Int] = {
    val connection = new org.h2.Driver().connect("jdbc:h2:mem:", new Properties())
    try {
      val statement = connection.createStatement()
      statement.execute("create table item (id int, a int, b int)")
      statement.execute("insert into item values (1, 1, 1), (2, 2, 1), (3, null, 2)")
      val rows = statement.executeQuery(s"select id from item where $condition order by id")
      Iterator.continually(rows).takeWhile(_.next()).map(_.getInt(1)).toList
    } finally connection.close()
  }

  "An or inside an and" should "keep its precedence" in {
    val or = joinSql(Seq("a = 1", "b = 2"), "or")
    ids(joinSql(Seq("id = 2", or), "and")) shouldBe Nil
    ids(joinSql(Seq(or, "id = 3"), "and")) shouldBe Seq(3)
  }

  "A single condition" should "be left as it is" in {
    joinSql(Seq("a = 1"), "and") shouldBe "a = 1"
  }

  "A negated condition" should "match also the rows with a null value" in {
    ids(negateSql("a = 1")) shouldBe Seq(2, 3)
    ids(negateSql(negateSql("a = 1"))) shouldBe Seq(1)
    ids(negateSql(joinSql(Seq("a = 1", "b = 2"), "or"))) shouldBe Seq(2)
    ids(negateSql("1 = 0")) shouldBe Seq(1, 2, 3)
  }
}
