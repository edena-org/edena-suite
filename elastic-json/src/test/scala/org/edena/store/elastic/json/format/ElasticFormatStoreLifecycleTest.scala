package org.edena.store.elastic.json.format

import com.sksamuel.elastic4s.{ElasticClient, Indexes}
import com.sksamuel.elastic4s.ElasticDsl.{UpdateSettingsHandler, keywordField, updateSettings}
import org.edena.core.store.Criterion._
import org.edena.store.elastic.{ElasticBaseTest, ElasticIndexAdmin, ElasticSetting, RefreshPolicy}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec

import java.util.UUID
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/**
 * A format store's delete refresh (`ElasticSetting.deleteRefresh`) and `flushOps` (which refreshes), and the keyed
 * stores' lifecycle: a deleted index
 * forgets its key's store, and a key whose index name isn't exact gets no store.
 */
class ElasticFormatStoreLifecycleTest extends AnyFlatSpec with BeforeAndAfterAll with ElasticBaseTest {

  private val client = instance[ElasticClient[Future]]
  private val admin = ElasticIndexAdmin(client)

  private val deleteIndexName = "test_format_delete_refresh"
  private val flushIndexName = "test_format_flush_refresh"
  private def keyedIndexName(key: String) = s"test_format_keyed_$key"
  private val indexNames = Seq(deleteIndexName, flushIndexName, keyedIndexName("a"))

  private val fields = Seq(keywordField("name"))

  private def await[T](future: Future[T]): T = Await.result(future, 1.minute)

  override def beforeAll(): Unit = {
    super.beforeAll()
    await(admin.delete(indexNames))
  }

  override def afterAll(): Unit = {
    await(admin.delete(indexNames))
    super.afterAll()
  }

  "A format store with deleteRefresh" should "not find an item right after deleting it" in {
    val store = ElasticFormatStores.crud[ScrollItem, UUID](
      client,
      deleteIndexName,
      fields,
      ElasticSetting(
        saveBulkRefresh = RefreshPolicy.WaitFor,
        deleteRefresh = RefreshPolicy.WaitFor,
        shards = 1,
        replicas = 0
      )
    )
    await(store.ensureIndex(false))

    val ids = await(store.save(Seq(ScrollItem(name = "kept"), ScrollItem(name = "deleted")))).toSeq
    await(store.count()) shouldBe 2

    await(store.delete(ids(1)))

    // no refresh of our own: the delete waited for it
    await(store.find()).map(_.name).toSeq shouldBe Seq("kept")
    await(store.count("name" #== "deleted")) shouldBe 0
  }

  "A format store's flushOps" should "make the items saved before it searchable" in {
    val store = ElasticFormatStores.crud[ScrollItem, UUID](
      client,
      flushIndexName,
      fields,
      ElasticSetting(shards = 1, replicas = 0) // no refresh by the saves
    )
    await(store.ensureIndex(false))

    // no periodic refresh either, so only an explicit one makes the items searchable
    val noRefresh = updateSettings(Indexes(flushIndexName)).add("index.refresh_interval", "-1")
    await(client.execute(noRefresh)).isError shouldBe false

    await(store.save(Seq(ScrollItem(name = "first"), ScrollItem(name = "second"))))
    await(store.count()) shouldBe 0

    await(store.flushOps)
    await(store.count()) shouldBe 2
  }

  "Keyed format stores" should "forget a key's store once its index is deleted, so the next use creates it again" in {
    val stores = ElasticFormatStores.keyed[String, ScrollItem, UUID](
      client,
      indexName = keyedIndexName,
      fields = fields,
      setting = ElasticSetting(saveRefresh = RefreshPolicy.WaitFor, shards = 1, replicas = 0)
    )

    val store = await(stores("a"))
    await(store.save(ScrollItem(name = "first")))
    stores.keys shouldBe Set("a")

    await(store.deleteIndex)
    stores.keys shouldBe empty
    await(admin.exists(keyedIndexName("a"))) shouldBe false

    // created again, with the mapping (not by a save into a missing index, with dynamic mappings)
    val recreated = await(stores("a"))
    recreated should not be theSameInstanceAs(store)
    await(admin.exists(keyedIndexName("a"))) shouldBe true
    // by index, then by field
    val nameMapping = await(recreated.getMappings)(keyedIndexName("a"))("name").asInstanceOf[Map[String, Any]]
    nameMapping("type") shouldBe "keyword"
    await(recreated.count()) shouldBe 0
  }

  it should "give a key whose index name isn't exact a failed store, and keep nothing for it" in {
    val stores = ElasticFormatStores.keyed[String, ScrollItem, UUID](
      client,
      indexName = key => s"test_format_keyed_$key",
      fields = fields
    )

    // a wildcard, a list, a URL fragment, a path
    Seq("*", "a,b", "a#b", "a/b").foreach { key =>
      withClue(s"key '$key': ") {
        val failure = intercept[IllegalArgumentException](await(stores(key)))
        failure.getMessage should include("exact index name")
      }
    }
    stores.keys shouldBe empty
  }
}
