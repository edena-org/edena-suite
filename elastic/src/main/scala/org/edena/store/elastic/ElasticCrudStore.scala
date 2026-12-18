package org.edena.store.elastic

import com.sksamuel.elastic4s.{ElasticDsl, Indexes}
import com.sksamuel.elastic4s.requests.script.Script
import com.sksamuel.elastic4s.requests.update.UpdateRequest
import org.edena.core.Identity
import org.edena.core.store.CrudStore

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
abstract class ElasticCrudStore[E, ID](
  indexName: String,
  setting: ElasticSetting = ElasticSetting())(
  implicit identity: Identity[E, ID]
) extends ElasticSaveStore[E, ID](indexName, setting)
  with CrudStore[E, ID] {

  override def update(entity: E): Future[ID] = {
    val (updateDef, id) = createUpdateDefWithId(entity)

    client execute (updateDef refresh asNative(setting.updateRefresh)) map { response =>
      checkError(response, "update")
      id
    }
  }.recover(
    handleExceptions
  )

  /**
   * Atomically updates an existing document (`_update`) only if its current `_seq_no` and
   * `_primary_term` match `expected` (`if_seq_no` + `if_primary_term`). Returns
   * `Some((id, newVersion))` if updated, or `None` on HTTP 409 version conflict.
   */
  protected def updateIfMatchAux(
    entity: E,
    expected: ElasticDocVersion
  ): Future[Option[(ID, ElasticDocVersion)]] = {
    val (updateDef, id) = createUpdateDefWithId(entity)

    client execute (
      updateDef
        .copy(ifSeqNo = Some(expected.seqNo), ifPrimaryTerm = Some(expected.primaryTerm))
        .refresh(asNative(setting.updateRefresh))
    ) map { response =>
      if (response.isError && response.status == 409)
        None
      else {
        val res = getResultOrError(response, "updateIfMatch")
        Some((id, ElasticDocVersion(res.seqNo, res.primaryTerm)))
      }
    }
  }.recover(
    handleExceptions
  )

  override def update(entities: Traversable[E]): Future[Traversable[ID]] = {
    val updateDefAndIds = entities map createUpdateDefWithId

    if (updateDefAndIds.nonEmpty) {
      client execute {
        ElasticDsl.bulk {
          updateDefAndIds.toSeq map (_._1)
        } refresh asNative(setting.updateBulkRefresh)
      } map { response =>
        checkBulkError(response, "update")
        updateDefAndIds map (_._2)
      }
    } else
      Future(Nil)

  }.recover(
    handleExceptions
  )

  /**
    * Sets fields of documents by a script, which replaces each field's value as a whole (a partial "doc" update would
    * merge an object with the stored one). A document that doesn't exist is skipped.
    *
    * @param idFieldValues the ids of the documents with the values of the fields to set, as a (raw) JSON object
    */
  protected def updateFieldsAux(
    idFieldValues: Traversable[(ID, String)]
  ): Future[Unit] = {
    val updateDefs = idFieldValues.map { case (id, fieldValues) =>
      ElasticDsl.updateById(index, stringId(id)) script setFieldsScript.paramRaw("fieldValues", fieldValues) retryOnConflict 3
    }

    if (updateDefs.nonEmpty)
      client execute {
        ElasticDsl.bulk(updateDefs.toSeq) refresh asNative(setting.updateBulkRefresh)
      } map { response =>
        checkBulkError(response, "update fields", isIgnored = _.status == 404)
      }
    else
      Future(())
  }.recover(
    handleExceptions
  )

  private val setFieldsScript = Script("ctx._source.putAll(params.fieldValues)").lang("painless")

  protected def createUpdateDefWithId(entity: E): (UpdateRequest, ID) = {
    val id = identity.of(entity).getOrElse(
      throw new IllegalArgumentException(s"Elastic update method expects an entity with id but '$entity' provided.")
    )
    (createUpdateDef(entity, id), id)
  }

  protected def createUpdateDef(entity: E, id: ID): UpdateRequest

  override def delete(id: ID): Future[Unit] = {
    client execute {
      ElasticDsl.deleteById(index, stringId(id)) refresh asNative(setting.deleteRefresh)
    } map { response =>
      checkError(response, "delete")
      ()
    }
  }.recover(
    handleExceptions
  )

  /**
   * Atomically deletes a document only if its current `_seq_no` and `_primary_term` match
   * `expected` (`if_seq_no` + `if_primary_term`). Returns `true` if deleted, or `false` on
   * HTTP 409 version conflict or if the document is already absent (`not_found`).
   */
  protected def deleteIfMatchAux(
    id: ID,
    expected: ElasticDocVersion
  ): Future[Boolean] = {
    client execute {
      ElasticDsl
        .deleteById(index, stringId(id))
        .ifSeqNo(expected.seqNo)
        .ifPrimaryTerm(expected.primaryTerm) refresh asNative(setting.deleteRefresh)
    } map { response =>
      if (response.isError && response.status == 409)
        false
      else {
        val res = getResultOrError(response, "deleteIfMatch")
        res.result == "deleted"
      }
    }
  }.recover(
    handleExceptions
  )

  /**
    * Puts the current definitions (`fieldDefs`) of the given fields into the index mapping, without any re-indexing,
    * e.g. to map new fields before documents with them are saved (otherwise they would be mapped dynamically).
    */
  protected def putFieldMappingsAux(
    fieldNames: Traversable[String]
  ): Future[Unit] = {
    val fieldsToPut = fieldDefsOf(fieldNames)

    if (fieldsToPut.isEmpty)
      Future(())
    else
      adminClient execute {
        ElasticDsl.putMapping(Indexes(indexName)).properties(fieldsToPut)
      } map { response =>
        checkError(response, "putMapping (field update)")
      }
  }.recover(
    handleExceptions
  )

  private def fieldDefsOf(fieldNames: Traversable[String]) = {
    val fieldNameSet = fieldNames.toSet
    fieldDefs.filter(field => fieldNameSet.contains(field.name)).toSeq
  }

  // through the store's client (not the admin one): a deletion stays subject to the store's user's privileges
  protected def deleteIndexAux: Future[_] =
    client execute {
      ElasticDsl.deleteIndex(indexName)
    } map { response =>
      checkError(response, "delete index")
      ()
    }

  // Deletes the index (as the store's user) and creates it again (with the admin client, see adminClient)
  override def deleteAll: Future[Unit] = {
    for {
      indexExists <- existsIndex
      _ <- if (indexExists) deleteIndexAux else Future(())
      _ <- createIndex
    } yield
      ()
  }.recover(
    handleExceptions
  )
}