package org.edena.store.elastic

import com.sksamuel.elastic4s.ElasticClient
import com.sksamuel.elastic4s.ElasticDsl._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

class ElasticIndexAdminTest extends AnyFlatSpec with BeforeAndAfterAll with ElasticBaseTest {

  private lazy val client = instance[ElasticClient[Future]]
  private lazy val admin = ElasticIndexAdmin(client)

  private val indexNames = Seq("edena-test-admin-1", "edena-test-admin-2")

  private def await[T](future: Future[T]) = Await.result(future, 1.minute)

  private def create(indexName: String) =
    await(client.execute(createIndex(indexName).shards(1).replicas(0)).map(_.isError shouldBe false))

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    await(admin.delete(indexNames))
  }

  override protected def afterAll(): Unit = {
    await(admin.delete(indexNames))
    super.afterAll()
  }

  "ElasticIndexAdmin" should "tell whether an index exists" in {
    create(indexNames.head)

    await(admin.exists(indexNames.head)) shouldBe true
    await(admin.exists(indexNames(1))) shouldBe false
  }

  it should "delete the named indices, skipping the missing ones" in {
    create(indexNames(1))

    await(admin.delete(indexNames :+ "edena-test-admin-missing"))
    indexNames.map(name => await(admin.exists(name))) shouldBe Seq(false, false)

    // again: all missing
    await(admin.delete(indexNames))
  }

  it should "refuse names that aren't exact, deleting nothing" in {
    create(indexNames.head)
    create(indexNames(1))

    val inexactNames = Seq(
      // wildcards, lists, all, exclusions
      "edena-test-admin-*", "edena-test-admin-?", "edena-test-admin-1,edena-test-admin-2", "_all", "-edena-test-admin-2",
      // a URL fragment, path or encoding: sent as they are, these would reach the first index, a document, both indices
      "edena-test-admin-1#x", "edena-test-admin-1/_doc/1", "edena-test-admin-1%2Cedena-test-admin-2", "edena-test-admin-%2A",
      "%5Fall", "edena-test-admin-1?ignore_unavailable=true",
      // date math and the other characters an index name can't have
      "<edena-test-admin-{now/d}>", "edena-test:admin", "edena-test|admin", "edena-test\\admin", "edena-test\"admin",
      "edena test", "edena-test\n", "+edena-test", ".", "..", ""
    )

    inexactNames.foreach { name =>
      withClue(s"'$name': ") {
        ElasticIndexAdmin.isExactName(name) shouldBe false
        an[IllegalArgumentException] should be thrownBy await(admin.delete(Seq(name)))
        an[IllegalArgumentException] should be thrownBy await(admin.delete(Seq(indexNames(1), name)))
        an[IllegalArgumentException] should be thrownBy await(admin.exists(name))
      }
    }

    indexNames.map(name => await(admin.exists(name))) shouldBe Seq(true, true)
  }

  it should "accept valid index names" in {
    Seq("edena-test-admin-1", "data-ml.some_set_v7", ".hidden-index", "docs_0b7e9c1e-6f0a-4c3b-9d55-8a2f4e1c7b10", "a")
      .foreach(name => withClue(s"'$name': ")(ElasticIndexAdmin.isExactName(name) shouldBe true))
  }
}
