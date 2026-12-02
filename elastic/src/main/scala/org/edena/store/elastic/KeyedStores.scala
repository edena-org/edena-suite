package org.edena.store.elastic

import scala.collection.concurrent.TrieMap
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.{Future, Promise}
import scala.util.{Failure, Success}

/**
 * Stores by key, e.g. a tenant's stores of one kind, each over its own index: a key's store is created on its first use
 * (`create`, which may also create its index) and then kept.
 *
 * Concurrent first uses of a key create its store once. A failed creation isn't kept: the next use tries again.
 *
 * @tparam K
 *   The key, e.g. a tenant id
 * @tparam S
 *   The store
 */
final class KeyedStores[K, S] private (create: K => Future[S]) {

  private val stores = TrieMap.empty[K, Future[S]]

  /**
   * The key's store, created by the first call for the key.
   */
  def apply(key: K): Future[S] =
    stores.getOrElse(key, {
      val promise = Promise[S]()

      stores.putIfAbsent(key, promise.future) match {
        case Some(existing) =>
          existing

        case None =>
          // a create that throws fails the future too; a failed one is forgotten before anybody sees the failure, so
          // a use after it tries again
          Future.delegate(create(key)).onComplete {
            case Success(store) =>
              promise.success(store)

            case Failure(error) =>
              stores.remove(key, promise.future)
              promise.failure(error)
          }
          promise.future
      }
    })

  /**
   * Forgets the key's store, e.g. after its index was deleted: the next use creates it again.
   */
  def evict(key: K): Unit =
    stores.remove(key)

  /**
   * The keys whose stores have been created.
   */
  def keys: Set[K] =
    stores.collect { case (key, store) if store.value.exists(_.isSuccess) => key }.toSet
}

object KeyedStores {

  def apply[K, S](create: K => Future[S]): KeyedStores[K, S] =
    new KeyedStores[K, S](create)
}
