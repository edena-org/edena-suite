package org.edena.store.elastic.json.format

import com.sksamuel.elastic4s.ElasticDsl._
import com.sksamuel.elastic4s.{ElasticClient, ElasticRequest, HttpEntity, HttpResponse}
import com.typesafe.config.Config
import org.edena.core.UUIDIdentity
import org.edena.core.store.Criterion._
import org.edena.store.elastic._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import play.api.libs.json.{Json, OFormat}

import java.util.UUID
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

case class TenantItemDetails(source: String, verified: Boolean)
case class TenantItemPart(label: String, amount: Double)
case class TenantItem(
  id: Option[UUID] = None,
  name: String,
  details: TenantItemDetails,
  parts: Seq[TenantItemPart]
)

object TenantItem {
  implicit val detailsFormat: OFormat[TenantItemDetails] = Json.format[TenantItemDetails]
  implicit val partFormat: OFormat[TenantItemPart] = Json.format[TenantItemPart]
  implicit val format: OFormat[TenantItem] = Json.format[TenantItem]

  implicit object TenantItemIdentity extends UUIDIdentity[TenantItem] {
    override val name = "id"
    override def of(entity: TenantItem) = entity.id
    override protected def set(entity: TenantItem, id: Option[UUID]) = entity.copy(id = id)
  }
}

/**
 * Format stores without subclassing: the index created on request, requests run as a user over the shared client, and
 * stores by tenant, each tenant's in its own index as its own user. Creates (and removes) two test tenants' roles and
 * users in the local Elasticsearch, through the shared client's user (with manage_security and run_as).
 */
class ElasticFormatStoresTest extends AnyFlatSpec with BeforeAndAfterAll with ElasticBaseTest {

  private lazy val client = instance[ElasticClient[Future]]
  private lazy val admin = ElasticIndexAdmin(client)

  private val tenants = Seq("a", "b")
  private def tenantUser(tenant: String) = s"edena_test_tenant_$tenant"
  private def tenantIndex(tenant: String) = s"edena-test-tenant-$tenant-items"

  private val plainIndex = "edena-test-format-store"
  private val tenantDirectIndex = "edena-test-tenant-a-direct"
  private val indexNames = Seq(plainIndex, tenantDirectIndex) ++ tenants.map(tenantIndex)

  private val fields = Seq(
    keywordField("id"),
    keywordField("name"),
    objectField("details").copy(properties = Seq(keywordField("source"), booleanField("verified"))),
    nestedField("parts").fields(keywordField("label"), doubleField("amount"))
  )

  // found by the next search
  private val setting = ElasticSetting(
    saveRefresh = RefreshPolicy.WaitFor,
    updateRefresh = RefreshPolicy.WaitFor,
    shards = 1,
    replicas = 0
  )

  private def item(name: String) =
    TenantItem(
      name = name,
      details = TenantItemDetails(source = "test", verified = true),
      parts = Seq(TenantItemPart("first", 1.5), TenantItemPart("second", 2.5))
    )

  private def await[T](future: Future[T]) = Await.result(future, 1.minute)

  // a REST request through the client's connections (for the security API, which edena doesn't cover)
  private def rest(
    restClient: ElasticClient[Future],
    method: String,
    endpoint: String,
    body: Option[String] = None
  ): HttpResponse = {
    val request = body.map(json => ElasticRequest(method, endpoint, HttpEntity(json))).getOrElse(ElasticRequest(method, endpoint))
    await(restClient.client.send(request))
  }

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    await(admin.delete(indexNames))

    // each tenant's role: all the rights on its indices, none on the cluster
    tenants.foreach { tenant =>
      val role = rest(
        client,
        "PUT",
        s"/_security/role/${tenantUser(tenant)}",
        Some(s"""{"indices": [{"names": ["edena-test-tenant-$tenant-*"], "privileges": ["all"]}]}""")
      )
      assert(role.statusCode == 200, role.entity.map(_.content))

      val user = rest(
        client,
        "PUT",
        s"/_security/user/${tenantUser(tenant)}",
        Some(s"""{"password": "${UUID.randomUUID()}", "roles": ["${tenantUser(tenant)}"]}""")
      )
      assert(user.statusCode == 200, user.entity.map(_.content))
    }
  }

  override protected def afterAll(): Unit = {
    await(admin.delete(indexNames))

    tenants.foreach { tenant =>
      rest(client, "DELETE", s"/_security/user/${tenantUser(tenant)}")
      rest(client, "DELETE", s"/_security/role/${tenantUser(tenant)}")
    }

    super.afterAll()
  }

  // the fields' mappings
  private def mappingProperties(indexName: String): Map[String, Any] =
    await(client.execute(getMapping(indexName))).result.head.mappings

  private def property(
    properties: Map[String, Any],
    name: String
  ) = properties(name).asInstanceOf[Map[String, Any]]

  "ElasticClientFactory" should "create a client from the config's settings" in {
    val settings = ElasticClientSettings.fromConfig(instance[Config])
    val ownClient = ElasticClientFactory(settings)

    try {
      await(ElasticIndexAdmin(ownClient).exists("edena-test-no-such-index")) shouldBe false
    } finally {
      await(ownClient.close())
    }
  }

  it should "send its requests to the settings' nodes" in {
    val settings = ElasticClientSettings.fromConfig(instance[Config])
    // the same node twice: two endpoints
    val ownClient = ElasticClientFactory(settings.copy(additionalNodes = Seq(ElasticNode(settings.host, settings.port))))

    try {
      (1 to 4).map(_ => await(ElasticIndexAdmin(ownClient).exists("edena-test-no-such-index"))).distinct shouldBe Seq(false)
    } finally {
      await(ownClient.close())
    }
  }

  it should "apply the HTTP client's customization, after the settings" in {
    val settings = ElasticClientSettings.fromConfig(instance[Config])

    // a default header: each request runs as the tenant's user, still authenticated by the settings' credentials
    val ownClient = ElasticClientFactory(
      settings,
      _.setDefaultHeaders(java.util.Collections.singletonList[org.apache.http.Header](
        new org.apache.http.message.BasicHeader(ElasticClientFactory.RunAsHeader, tenantUser("b"))
      ))
    )

    try {
      val response = rest(ownClient, "GET", "/_security/_authenticate")

      response.statusCode shouldBe 200
      (Json.parse(response.entity.get.content) \ "username").as[String] shouldBe tenantUser("b")
    } finally {
      await(ownClient.close())
    }
  }

  it should "authenticate with an API key" in {
    val settings = ElasticClientSettings.fromConfig(instance[Config])

    val created = rest(client, "POST", "/_security/api_key", Some("""{"name": "edena-test-api-key", "expiration": "10m"}"""))
    assert(created.statusCode == 200, created.entity.map(_.content))
    val createdJson = Json.parse(created.entity.get.content)
    val keyId = (createdJson \ "id").as[String]

    val ownClient = ElasticClientFactory(
      settings.copy(username = None, password = None, apiKey = Some((createdJson \ "encoded").as[String]))
    )

    try {
      val response = rest(ownClient, "GET", "/_security/_authenticate")

      response.statusCode shouldBe 200
      val authenticated = Json.parse(response.entity.get.content)
      (authenticated \ "authentication_type").as[String] shouldBe "api_key"
      (authenticated \ "api_key" \ "id").as[String] shouldBe keyId
    } finally {
      await(ownClient.close())
      rest(client, "DELETE", "/_security/api_key", Some(s"""{"ids": ["$keyId"]}""")).statusCode shouldBe 200
    }
  }

  it should "run a client's requests as the given user" in {
    val response = rest(ElasticClientFactory.runAs(client, tenantUser("a")), "GET", "/_security/_authenticate")

    response.statusCode shouldBe 200
    (Json.parse(response.entity.get.content) \ "username").as[String] shouldBe tenantUser("a")
  }

  "ElasticFormatStores.crud" should "create its index with the mapping when asked, and sync new fields" in {
    val store = ElasticFormatStores.crud[TenantItem, UUID](client, plainIndex, fields, setting)

    await(admin.exists(plainIndex)) shouldBe false

    await(store.ensureIndex())
    await(store.ensureIndex()) // again: nothing to do

    val properties = mappingProperties(plainIndex)
    property(properties, "parts")("type") shouldBe "nested"
    property(properties, "details")("properties").asInstanceOf[Map[String, Any]].keySet shouldBe Set("source", "verified")
    property(properties, "name")("type") shouldBe "keyword"

    // a new field: only with syncMappings
    val extendedStore =
      ElasticFormatStores.crud[TenantItem, UUID](client, plainIndex, fields :+ keywordField("extra"), setting)

    await(extendedStore.ensureIndex())
    mappingProperties(plainIndex).keySet should not contain "extra"

    await(extendedStore.ensureIndex(syncMappings = true))
    property(mappingProperties(plainIndex), "extra")("type") shouldBe "keyword"

    // and the store works
    val id = await(store.save(item("plain")))
    await(store.get(id)).map(_.name) shouldBe Some("plain")
    await(store.find("name" #== "plain")).map(_.id) shouldBe Seq(Some(id))
  }

  it should "run its requests as its user, who can't reach another tenant's index" in {
    val storeA = ElasticFormatStores.crud[TenantItem, UUID](
      client, tenantIndex("a"), fields, setting, runAsUser = Some(tenantUser("a"))
    )

    // b's index, as a's user: a routing bug
    val misroutedStore = ElasticFormatStores.crud[TenantItem, UUID](
      client, tenantIndex("b"), fields, setting, runAsUser = Some(tenantUser("a"))
    )

    await(storeA.ensureIndex())
    await(misroutedStore.ensureIndex()) // created by the shared client's user

    val id = await(storeA.save(item("a's")))
    await(storeA.get(id)).map(_.name) shouldBe Some("a's")
    await(storeA.count()) shouldBe 1

    val refused = intercept[Exception](await(misroutedStore.save(item("into b's"))))
    refused.getMessage should include("security_exception")

    intercept[Exception](await(misroutedStore.count())).getMessage should include("security_exception")
  }

  it should "not be able to manage its index as a tenant user, hence ensureIndex uses the shared client" in {
    // a store over a tenant user's client: index management as the tenant user
    val tenantClient = ElasticClientFactory.runAs(client, tenantUser("a"))
    val store = ElasticFormatStores.crud[TenantItem, UUID](tenantClient, tenantDirectIndex, fields, setting)

    // waiting for the index's health needs the cluster's monitor privilege, which a tenant's role doesn't have
    val refused = intercept[Exception](await(store.ensureIndex())).getMessage
    refused should include("waitForIndexHealth")
    refused should include("security_exception")
  }

  "ElasticFormatStores.keyed" should "route each tenant to its own index, as its own user" in {
    val items = ElasticFormatStores.keyed[String, TenantItem, UUID](
      client,
      indexName = tenantIndex,
      fields = fields,
      setting = setting,
      runAsUser = tenant => Some(tenantUser(tenant))
    )

    // concurrent first uses: one store
    val firstUses = await(Future.sequence((1 to 10).map(_ => Future(items("b")).flatten)))
    firstUses.distinct should have size 1
    firstUses.head.indexName shouldBe tenantIndex("b")

    await(items("b").flatMap(_.save(item("b's"))))
    await(items("a").flatMap(_.save(item("a's second"))))

    await(items("a").flatMap(_.find())).map(_.name).toSet shouldBe Set("a's", "a's second")
    await(items("b").flatMap(_.find())).map(_.name).toSet shouldBe Set("b's")
    items.keys shouldBe Set("a", "b")
  }

  "A run-as store's deleteAll" should "delete its items and create its index again, with the mapping" in {
    val storeA = ElasticFormatStores.crud[TenantItem, UUID](
      client, tenantIndex("a"), fields, setting, runAsUser = Some(tenantUser("a"))
    )

    await(storeA.count()) shouldBe 2

    // the index deleted as the tenant, and created (with the wait for its health) by the shared client's user
    await(storeA.deleteAll)

    await(storeA.count()) shouldBe 0
    property(mappingProperties(tenantIndex("a")), "parts")("type") shouldBe "nested"

    val id = await(storeA.save(item("a's new")))
    await(storeA.get(id)).map(_.name) shouldBe Some("a's new")
  }

  it should "be refused for another tenant's index, which keeps its items" in {
    // b's index, as a's user
    val misroutedStore = ElasticFormatStores.crud[TenantItem, UUID](
      client, tenantIndex("b"), fields, setting, runAsUser = Some(tenantUser("a"))
    )

    intercept[Exception](await(misroutedStore.deleteAll)).getMessage should include("security_exception")
    intercept[Exception](await(misroutedStore.deleteIndex)).getMessage should include("security_exception")

    val storeB = ElasticFormatStores.crud[TenantItem, UUID](client, tenantIndex("b"), fields, setting)
    await(storeB.find()).map(_.name) shouldBe Seq("b's")
    property(mappingProperties(tenantIndex("b")), "parts")("type") shouldBe "nested"
  }

  "A run-as store's putFieldMappings" should "map a new field with the shared client" in {
    val storeA = ElasticFormatStores.crud[TenantItem, UUID](
      client, tenantIndex("a"), fields :+ keywordField("note"), setting, runAsUser = Some(tenantUser("a"))
    )

    await(storeA.putFieldMappings(Seq("note")))
    property(mappingProperties(tenantIndex("a")), "note")("type") shouldBe "keyword"
  }
}
