package org.edena.store.elastic.json.format

import com.sksamuel.elastic4s.ElasticClient
import com.sksamuel.elastic4s.ElasticDsl._
import org.edena.store.elastic._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.UUID
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/**
 * Verifies Elasticsearch optimistic concurrency (`saveIfAbsent`, `getWithVersion`, `saveIfMatch`,
 * `deleteIfMatch`) via `op_type=create` and `if_seq_no` / `if_primary_term`.
 */
class ElasticOptimisticConcurrencyTest
    extends AnyFlatSpec
    with Matchers
    with BeforeAndAfterAll
    with ElasticBaseTest {

  private lazy val client = instance[ElasticClient[Future]]
  private lazy val admin = ElasticIndexAdmin(client)
  private val indexName = "edena-test-optimistic-concurrency"

  private val fields = Seq(
    keywordField("id"),
    keywordField("name"),
    objectField("details").copy(properties = Seq(keywordField("source"), booleanField("verified"))),
    nestedField("parts").fields(keywordField("label"), doubleField("amount"))
  )

  private val setting = ElasticSetting(
    saveRefresh = RefreshPolicy.Immediate,
    updateRefresh = RefreshPolicy.Immediate,
    deleteRefresh = RefreshPolicy.Immediate,
    shards = 1,
    replicas = 0
  )

  private lazy val store: ElasticIndexStore[TenantItem, UUID] =
    ElasticFormatStores.crud[TenantItem, UUID](client, indexName, fields, setting)

  private def await[T](future: Future[T]): T = Await.result(future, 1.minute)

  private def item(id: UUID, name: String): TenantItem =
    TenantItem(
      id = Some(id),
      name = name,
      details = TenantItemDetails(source = "test", verified = true),
      parts = Seq(TenantItemPart("p1", 1.0))
    )

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    await(admin.delete(Seq(indexName)))
    await(store.ensureIndex(syncMappings = false))
  }

  override protected def afterAll(): Unit = {
    await(admin.delete(Seq(indexName)))
    super.afterAll()
  }

  "ElasticIndexStore optimistic concurrency" should "create atomically with saveIfAbsent, update with saveIfMatch, and delete with deleteIfMatch" in {
    val id = UUID.randomUUID()
    val first = await(store.saveIfAbsent(item(id, "v1")))
    first shouldBe defined
    val (createdId, v1) = first.get
    createdId shouldBe id

    // Second saveIfAbsent on same id MUST lose with None (HTTP 409)
    await(store.saveIfAbsent(item(id, "v1-dup"))) shouldBe None

    // Concurrent race on a fresh id: exactly 1 winner out of 8 racers
    val raceId = UUID.randomUUID()
    val winners = await(
      Future.sequence((1 to 8).map(i => store.saveIfAbsent(item(raceId, s"racer-$i"))))
    ).flatten
    winners.size shouldBe 1

    // getWithVersion returns the exact coordinates (with and without SourceFilter)
    val loaded = await(store.getWithVersion(id))
    loaded shouldBe Some(ElasticVersionedDoc(item(id, "v1"), v1))

    val loadedFiltered = await(store.getWithVersion(id, SourceFilter(includes = Set("id", "name", "details", "parts"))))
    loadedFiltered.map(_.version) shouldBe Some(v1)

    // saveIfMatch succeeds with v1 and returns newer v2
    val updated = await(store.saveIfMatch(item(id, "v2"), v1))
    updated shouldBe defined
    val (_, v2) = updated.get
    v2.seqNo should be > v1.seqNo

    // Stale v1 saveIfMatch MUST fail with None (HTTP 409)
    await(store.saveIfMatch(item(id, "v3-stale"), v1)) shouldBe None

    // updateIfMatch succeeds with v2 and returns newer v3; stale v2 fails with None
    val updatedViaUpdate = await(store.updateIfMatch(item(id, "v3"), v2))
    updatedViaUpdate shouldBe defined
    val (_, v3) = updatedViaUpdate.get
    v3.seqNo should be > v2.seqNo
    await(store.updateIfMatch(item(id, "v4-stale"), v2)) shouldBe None

    // Stale v2 delete MUST fail with false (HTTP 409)
    await(store.deleteIfMatch(id, v2)) shouldBe false

    // Matching v3 delete succeeds with true; repeating returns false (not_found)
    await(store.deleteIfMatch(id, v3)) shouldBe true
    await(store.deleteIfMatch(id, v3)) shouldBe false
    await(store.getWithVersion(id)) shouldBe None
  }
}
