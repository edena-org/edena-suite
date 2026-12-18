package org.edena.store.elastic

import com.sksamuel.elastic4s.{ElasticDsl, Response}
import com.sksamuel.elastic4s.requests.indexes.IndexRequest
import org.edena.core.Identity
import org.edena.core.store._

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

/**
  * Abstract CRUD (create, ready, update, delete) repo for handling storage and retrieval of documents in Elastic Search.
  *
  * @param indexName
  * @param typeName
  * @param client
  * @param setting
  * @param identity
  * @tparam E
  * @tparam ID
  *
  * @since 2018
  * @author Peter Banda
  */
abstract class ElasticSaveStore[E, ID](
    indexName: String,
    setting: ElasticSetting)(
    implicit identity: Identity[E, ID]
  ) extends ElasticReadonlyStore[E, ID](indexName, identity.name, setting) with SaveStore[E, ID] {

  override def save(entity: E): Future[ID] = {
    val (saveDef, id) = createSaveDefWithId(entity)

    client execute (saveDef refresh asNative(setting.saveRefresh)) map { response =>
      checkError(response, "save")
      id
    }
  }.recover(
    handleExceptions
  )

  /**
   * Atomically creates a document only if no document with its id currently exists
   * (`op_type=create`). Returns `Some((id, version))` if created, or `None` on HTTP 409
   * conflict.
   */
  protected def saveIfAbsentAux(entity: E): Future[Option[(ID, ElasticDocVersion)]] = {
    val (saveDef, id) = createSaveDefWithId(entity)

    client execute (saveDef.createOnly(true) refresh asNative(setting.saveRefresh)) map {
      response =>
        if (response.isError && response.status == 409)
          None
        else {
          val res = getResultOrError(response, "saveIfAbsent")
          Some((id, ElasticDocVersion(res.seqNo, res.primaryTerm)))
        }
    }
  }.recover(
    handleExceptions
  )

  /**
   * Atomically replaces an existing document only if its current `_seq_no` and `_primary_term`
   * match `expected` (`if_seq_no` + `if_primary_term`). Returns `Some((id, newVersion))` if
   * updated, or `None` on HTTP 409 version conflict.
   */
  protected def saveIfMatchAux(
    entity: E,
    expected: ElasticDocVersion
  ): Future[Option[(ID, ElasticDocVersion)]] = {
    val (saveDef, id) = createSaveDefWithId(entity)

    client execute (
      saveDef
        .ifSeqNo(expected.seqNo)
        .ifPrimaryTerm(expected.primaryTerm) refresh asNative(setting.saveRefresh)
    ) map { response =>
      if (response.isError && response.status == 409)
        None
      else {
        val res = getResultOrError(response, "saveIfMatch")
        Some((id, ElasticDocVersion(res.seqNo, res.primaryTerm)))
      }
    }
  }.recover(
    handleExceptions
  )

  override def save(entities: Traversable[E]): Future[Traversable[ID]] = {
    val saveDefAndIds = entities map createSaveDefWithId

    if (saveDefAndIds.nonEmpty) {
      client execute {
        ElasticDsl.bulk {
          saveDefAndIds.toSeq map (_._1)
        } refresh asNative(setting.saveBulkRefresh)
      } map { response =>
        checkBulkError(response, "save")
        saveDefAndIds map (_._2)
      }
    } else
      Future(Nil)
  }.recover(
    handleExceptions
  )

  protected def createSaveDefWithId(entity: E): (IndexRequest, ID) = {
    val (id, entityWithId) = getIdWithEntity(entity)
    (createSaveDef(entityWithId, id), id)
  }

  protected def createSaveDef(entity: E, id: ID): IndexRequest

  protected def getIdWithEntity(entity: E): (ID, E) =
    identity.of(entity) match {
      case Some(givenId) => (givenId, entity)
      case None =>
        val id = identity.next
        (id, identity.set(entity, id))
    }

  // a flush commits the index but doesn't make the documents searchable (Elasticsearch refreshes only its internal
  // reader): the refresh does, so that a find or count right after sees every document written before
  override def flushOps =
    for {
      _ <- flushAux
      _ <- refreshAux
    } yield
      ()

  private def flushAux = {
    client execute ElasticDsl.flushIndex(indexName) map (checkUnlessNoIndex(_, "flush"))
  }.recover(
    handleExceptions
  )

  protected def refreshAux = {
    client execute ElasticDsl.refreshIndex(indexName) map (checkUnlessNoIndex(_, "refresh"))
  }.recover(
    handleExceptions
  )

  // Elasticsearch answers an error (e.g. no privilege for the index) with a successful response: fails on it, except a
  // missing index, which has nothing to flush or refresh
  private def checkUnlessNoIndex(
    response: Response[_],
    operationName: String
  ): Unit =
    if (response.isError && response.error.`type` != "index_not_found_exception")
      checkError(response, operationName)
}