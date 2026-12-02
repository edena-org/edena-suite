package org.edena.store.elastic.json.format

import com.sksamuel.elastic4s.ElasticClient
import com.sksamuel.elastic4s.fields.ElasticField
import org.edena.core.Identity
import org.edena.store.elastic.{ElasticClientFactory, ElasticCrudStoreExtraImpl, ElasticIndexAdmin, ElasticIndexStore, ElasticSetting, KeyedStores}
import play.api.libs.json.Format

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

/**
 * Stores of JSON-formatted items (a Play JSON `Format`), each over one index, without subclassing a store.
 */
object ElasticFormatStores {

  /**
   * A store over the index. It doesn't create the index: call `ensureIndex` first.
   *
   * @param indexName
   *   An exact index name: one with a wildcard, a list, `_all`, an exclusion or a character with a meaning in a URL is
   *   refused (an `IllegalArgumentException`), as [[ElasticIndexAdmin]] refuses it, since the store's requests (e.g.
   *   `deleteIndex`) would reach other indices
   *
   * @param client
   *   The (shared) client
   * @param fields
   *   The index's mapping (elastic4s fields, e.g. `keywordField("id")`, `nestedField("items").fields(...)`)
   * @param runAsUser
   *   The Elasticsearch user the store's requests run as, over the client's connections (see
   *   [[ElasticClientFactory.runAs]]): its documents, and its index's deletion (`deleteIndex`, the first step of
   *   `deleteAll`), so these are refused outside the user's privileges. The index is created and mapped
   *   (`ensureIndex`, `putFieldMappings`, the second step of `deleteAll`) by the client's user: waiting for a new
   *   index's health needs the cluster's `monitor` privilege.
   */
  def crud[E: Format, ID](
    client: ElasticClient[Future],
    indexName: String,
    fields: Seq[ElasticField] = Nil,
    setting: ElasticSetting = ElasticSetting(),
    runAsUser: Option[String] = None
  )(
    implicit identity: Identity[E, ID]
  ): ElasticIndexStore[E, ID] =
    indexStore[E, ID](client, indexName, fields, setting, runAsUser, onIndexDeleted = () => ())

  private def indexStore[E: Format, ID](
    client: ElasticClient[Future],
    indexName: String,
    fields: Seq[ElasticField],
    setting: ElasticSetting,
    runAsUser: Option[String],
    onIndexDeleted: () => Unit
  )(
    implicit identity: Identity[E, ID]
  ): ElasticFormatIndexStore[E, ID] = {
    require(
      ElasticIndexAdmin.isExactName(indexName),
      s"An exact index name expected (no wildcards, lists, _all or exclusions), got '$indexName'."
    )
    val storeClient = runAsUser.map(ElasticClientFactory.runAs(client, _)).getOrElse(client)

    new ElasticFormatIndexStore[E, ID](storeClient, client, indexName, setting, fields, onIndexDeleted)
  }

  /**
   * Stores by key, e.g. by tenant, each over the key's own index: a key's store is created, and its index created (or
   * mapped, see `syncMappings`), on its first use, then kept. E.g.
   * {{{
   * val results = ElasticFormatStores.keyed[TenantId, ExtractionResult, UUID](
   *   client,
   *   indexName = tenant => s"app-$tenant-extraction-results",
   *   fields = resultFields,
   *   runAsUser = tenant => Some(s"app_tenant_$tenant")
   * )
   *
   * results(tenant).flatMap(_.save(result))
   * }}}
   *
   * A key whose index name isn't exact (see [[crud]]) gets a failed store. A store's `deleteIndex` forgets the key's
   * store once it completes, so the next use creates the index again (rather than saving to a missing index, which
   * Elasticsearch would create with dynamic mappings).
   *
   * @param syncMappings
   *   Whether an existing index gets the mapping's new fields on the key's first use
   */
  def keyed[K, E: Format, ID](
    client: ElasticClient[Future],
    indexName: K => String,
    fields: Seq[ElasticField] = Nil,
    setting: ElasticSetting = ElasticSetting(),
    runAsUser: K => Option[String] = (_: K) => None,
    syncMappings: Boolean = false
  )(
    implicit identity: Identity[E, ID]
  ): KeyedStores[K, ElasticIndexStore[E, ID]] = {
    lazy val stores: KeyedStores[K, ElasticIndexStore[E, ID]] = KeyedStores { key: K =>
      val store = indexStore[E, ID](
        client,
        indexName(key),
        fields,
        setting,
        runAsUser(key),
        onIndexDeleted = () => stores.evict(key)
      )
      store.ensureIndex(syncMappings).map(_ => store)
    }
    stores
  }
}

// the documents (and the index's deletion) through the store's client, e.g. a run-as one; the index's creation and
// mapping through the admin client. `onIndexDeleted` runs once a deleteIndex completes (also a failed one, after which
// the index may be gone or not)
private[format] final class ElasticFormatIndexStore[E: Format, ID](
  protected val client: ElasticClient[Future],
  override protected val adminClient: ElasticClient[Future],
  indexName: String,
  setting: ElasticSetting,
  fields: Seq[ElasticField],
  onIndexDeleted: () => Unit
)(
  implicit identity: Identity[E, ID]
) extends ElasticFormatCrudStore[E, ID](indexName, setting)
    with ElasticCrudStoreExtraImpl[E, ID]
    with ElasticIndexStore[E, ID] {

  override protected def fieldDefs: Iterable[ElasticField] = fields

  override def ensureIndex(syncMappings: Boolean): Future[Unit] =
    ensureIndexAux(syncMappings)

  override def deleteIndex: Future[_] =
    deleteIndexAux.andThen { case _ => onIndexDeleted() }
}
