package org.edena.store.elastic

import com.sksamuel.elastic4s.{ElasticClient, Response}
import com.sksamuel.elastic4s.ElasticDsl._
import org.edena.core.store.EdenaDataStoreException

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.util.Try

/**
 * Administration of Elasticsearch indices by their exact names. Only a valid index name is accepted: one with a
 * wildcard (`*`, `?`), a list (`,`), `_all`, an exclusion (`-name`), date math (`<...>`) or a character with a meaning
 * in a URL (`/`, `#`, `%`) is refused before any request, whatever the cluster's `action.destructive_requires_name`,
 * so a call never reaches other indices than the named ones.
 */
final class ElasticIndexAdmin(client: ElasticClient[Future]) {

  def exists(indexName: String): Future[Boolean] =
    exactNames(Seq(indexName)).flatMap { _ =>
      client.execute(indexExists(indexName)).map { response =>
        checkError(response, s"check whether the index '$indexName' exists")
        response.result.isExists
      }
    }

  /**
   * Deletes the indices, each on its own, a few at a time; a missing one is skipped, so a repeated call succeeds.
   */
  def delete(indexNames: Seq[String]): Future[Unit] =
    exactNames(indexNames).flatMap { names =>
      names.distinct.grouped(ElasticIndexAdmin.ParallelDeletes).foldLeft(Future.unit) { (previous, group) =>
        previous.flatMap(_ => Future.traverse(group)(deleteOne).map(_ => ()))
      }
    }

  private def deleteOne(indexName: String): Future[Unit] =
    client.execute(deleteIndex(indexName)).map { response =>
      val missing = response.isError && response.error.`type` == "index_not_found_exception"
      if (!missing) checkError(response, s"delete the index '$indexName'")
    }

  private def exactNames(indexNames: Seq[String]): Future[Seq[String]] =
    Future.fromTry(Try {
      indexNames.foreach { name =>
        require(
          ElasticIndexAdmin.isExactName(name),
          s"An exact index name expected (no wildcards, lists, _all or exclusions), got '$name'."
        )
      }
      indexNames
    })

  private def checkError(
    response: Response[_],
    operation: String
  ): Unit =
    if (response.isError)
      throw new EdenaDataStoreException(
        s"Elasticsearch failed to $operation: ${response.error.`type`}: ${response.error.reason}"
      )
}

object ElasticIndexAdmin {

  def apply(client: ElasticClient[Future]): ElasticIndexAdmin = new ElasticIndexAdmin(client)

  // index deletions running at once: each changes the cluster state, which the master applies one change at a time
  private val ParallelDeletes = 8

  // The characters Elasticsearch doesn't allow in an index name, plus '%'. Among them those with a meaning in a
  // request: a wildcard (* ?), a list (,), date math (< >) and the URL's own (/ # % ?). A delete request's path isn't
  // URL-encoded, so e.g. "a#b" would delete "a", "a%2Cb" both "a" and "b", and "a/_doc/1" a document.
  private val ForbiddenChars = "\\/*?\"<>|,#:%"

  // a valid index name, hence one that names just that index: none of the forbidden characters, no whitespace or
  // control character, no leading '-' (an exclusion), '_' (e.g. _all) or '+', and not "." or ".."
  private[elastic] def isExactName(indexName: String): Boolean =
    indexName.nonEmpty &&
      !indexName.exists(char => ForbiddenChars.contains(char) || char.isWhitespace || char.isControl) &&
      !"-_+".contains(indexName.head) &&
      indexName != "." && indexName != ".."
}
