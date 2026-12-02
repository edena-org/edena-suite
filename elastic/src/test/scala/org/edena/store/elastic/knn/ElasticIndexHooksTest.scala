package org.edena.store.elastic.knn

import com.sksamuel.elastic4s.ElasticClient
import org.edena.core.store.EdenaDataStoreException
import org.edena.store.elastic.{ElasticBaseTest, ElasticIndexAlreadyExistsException}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}
import scala.jdk.CollectionConverters._

/**
 * A store's index is created and mapped through its overridable hooks (`existsIndex`, `createIndex`, `syncMapping`),
 * also from `createIndexIfNeeded` in a constructor, as stores that customize them rely on.
 */
class ElasticIndexHooksTest extends AnyFlatSpec with BeforeAndAfterAll with ElasticBaseTest {

  private val indexName = "test_articles_index_hooks"

  private lazy val client = instance[ElasticClient[Future]]

  // The hook calls are recorded in a constructor parameter: the super constructor already calls the hooks
  private class HookedStore(
    client: ElasticClient[Future],
    calls: ConcurrentLinkedQueue[String],
    indexSeemsMissing: Boolean = false
  ) extends ElasticArticleStore(client, indexName) {

    override protected def existsIndex: Future[Boolean] = {
      calls.add("existsIndex")
      if (indexSeemsMissing) Future.successful(false) else super.existsIndex
    }

    override protected def createIndex: Future[_] = {
      calls.add("createIndex")
      super.createIndex
    }

    override protected def syncMapping: Future[Unit] = {
      calls.add("syncMapping")
      Future.unit // e.g. an additive-only sync instead of the full one
    }

    def create: Future[_] = createIndex

    def delete: Future[_] = deleteIndexAux
  }

  // as downstream stores do: once more in its own constructor, with the mapping's sync
  private class SyncingHookedStore(
    client: ElasticClient[Future],
    calls: ConcurrentLinkedQueue[String],
    indexSeemsMissing: Boolean = false
  ) extends HookedStore(client, calls, indexSeemsMissing) {
    createIndexIfNeeded(syncMappings = true)
  }

  private def await[T](future: Future[T]) = Await.result(future, 1.minute)

  private def newCalls = new ConcurrentLinkedQueue[String]()

  private def deleteIndexIfExists(): Unit = {
    val store = new HookedStore(client, newCalls)
    await(store.delete)
  }

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    deleteIndexIfExists()
  }

  override protected def afterAll(): Unit = {
    deleteIndexIfExists()
    super.afterAll()
  }

  "createIndexIfNeeded" should "create a missing index through the store's createIndex" in {
    val calls = newCalls
    new HookedStore(client, calls)

    calls.asScala.toSeq shouldBe Seq("existsIndex", "createIndex")
  }

  it should "leave an existing index alone, and sync its mapping through the store's syncMapping when asked" in {
    val calls = newCalls
    new HookedStore(client, calls)
    calls.asScala.toSeq shouldBe Seq("existsIndex")

    val syncCalls = newCalls
    new SyncingHookedStore(client, syncCalls)
    // the super constructor's (no sync), then its own
    syncCalls.asScala.toSeq shouldBe Seq("existsIndex", "existsIndex", "syncMapping")
  }

  it should "take an index created meanwhile as an existing one" in {
    // the index exists, but the check says it doesn't: as if created by another process right after the check
    val calls = newCalls
    new HookedStore(client, calls, indexSeemsMissing = true)
    calls.asScala.toSeq shouldBe Seq("existsIndex", "createIndex")

    val syncCalls = newCalls
    new SyncingHookedStore(client, syncCalls, indexSeemsMissing = true)
    syncCalls.asScala.toSeq shouldBe Seq("existsIndex", "createIndex", "existsIndex", "createIndex", "syncMapping")
  }

  "createIndex" should "fail for an existing index, as a data store exception of its own type" in {
    val store = new HookedStore(client, newCalls)

    val failure = intercept[ElasticIndexAlreadyExistsException](await(store.create))

    failure shouldBe an[EdenaDataStoreException]
    failure.getMessage should include("'createIndex'")
    failure.getMessage should include("resource_already_exists_exception")
  }
}
