package org.edena.store.elastic

import org.edena.core.store.CrudStore

import scala.concurrent.Future

trait ElasticCrudStoreExtra[E, ID] extends ElasticReadonlyStoreExtra[E, ID] {
  def deleteIndex: Future[_]

  /**
    * Puts the current definitions of the given fields into the index mapping without re-indexing, e.g. to map new
    * fields before any document with them is saved (otherwise Elasticsearch would map them dynamically).
    */
  def putFieldMappings(fieldNames: Traversable[String]): Future[Unit]

  def refresh: Future[Unit]

  /**
   * Atomically creates a document only if no document with its id currently exists
   * (`op_type=create`). Returns `Some((id, version))` if created, or `None` on HTTP 409
   * conflict.
   */
  def saveIfAbsent(entity: E): Future[Option[(ID, ElasticDocVersion)]] =
    Future.failed(new UnsupportedOperationException("saveIfAbsent is not implemented"))

  /**
   * Atomically replaces an existing document (`_doc`) only if its `_seq_no` and
   * `_primary_term` match `expected`. Returns `Some((id, newVersion))` if replaced, or `None`
   * on HTTP 409 conflict.
   */
  def saveIfMatch(
    entity: E,
    expected: ElasticDocVersion
  ): Future[Option[(ID, ElasticDocVersion)]] =
    Future.failed(new UnsupportedOperationException("saveIfMatch is not implemented"))

  /**
   * Atomically updates an existing document (`_update`) only if its `_seq_no` and
   * `_primary_term` match `expected`. Returns `Some((id, newVersion))` if updated, or `None`
   * on HTTP 409 conflict.
   */
  def updateIfMatch(
    entity: E,
    expected: ElasticDocVersion
  ): Future[Option[(ID, ElasticDocVersion)]] =
    Future.failed(new UnsupportedOperationException("updateIfMatch is not implemented"))

  /**
   * Atomically deletes a document only if its `_seq_no` and `_primary_term` match `expected`.
   * Returns `true` if deleted, or `false` on HTTP 409 conflict or if already absent.
   */
  def deleteIfMatch(
    id: ID,
    expected: ElasticDocVersion
  ): Future[Boolean] =
    Future.failed(new UnsupportedOperationException("deleteIfMatch is not implemented"))
}

trait ElasticCrudStoreExtraImpl[E, ID] extends ElasticReadonlyStoreExtraImpl[E, ID] with ElasticCrudStoreExtra[E, ID] {

  this: ElasticCrudStore[E, ID] =>

  override def deleteIndex = this.deleteIndexAux

  override def putFieldMappings(fieldNames: Traversable[String]) =
    this.putFieldMappingsAux(fieldNames)

  override def refresh = this.refreshAux

  override def saveIfAbsent(entity: E) = this.saveIfAbsentAux(entity)

  override def saveIfMatch(entity: E, expected: ElasticDocVersion) =
    this.saveIfMatchAux(entity, expected)

  override def updateIfMatch(entity: E, expected: ElasticDocVersion) =
    this.updateIfMatchAux(entity, expected)

  override def deleteIfMatch(id: ID, expected: ElasticDocVersion) =
    this.deleteIfMatchAux(id, expected)
}

trait ElasticCrudExtraStore[E, ID] extends CrudStore[E, ID] with ElasticCrudStoreExtra[E, ID]

/**
  * A CRUD store over one index, with the Elasticsearch extras, which creates its index when asked rather than in its
  * constructor (see e.g. `ElasticFormatStores` in edena-store-elastic-json).
  */
trait ElasticIndexStore[E, ID] extends ElasticCrudExtraStore[E, ID] {

  def indexName: String

  /**
    * Creates the index with the store's mapping if it doesn't exist; otherwise, with `syncMappings`, puts the mapping
    * into it (adds new fields; a changed field type fails). An index created meanwhile, e.g. by another process,
    * counts as an existing one.
    */
  def ensureIndex(syncMappings: Boolean = false): Future[Unit]
}
