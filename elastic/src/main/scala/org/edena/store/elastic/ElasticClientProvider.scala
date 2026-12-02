package org.edena.store.elastic

import com.sksamuel.elastic4s._
import com.typesafe.config.Config

import javax.inject.Provider
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/**
  * IOC provider of an Elastic client using the application config, which must be provided (overridden). The client
  * is created by [[ElasticClientFactory]] with the config's `elastic` settings (see
  * [[ElasticClientSettings.fromConfig]]) and closed at shutdown.
  *
  * @since 2018
  * @author Peter Banda
  */
trait ElasticClientProvider extends Provider[ElasticClient[Future]] {

  protected def config: Config

  // the client closes asynchronously: waited for, as the JVM exits once the hooks are done
  protected def shutdownHook(client: ElasticClient[Future]): Unit =
    scala.sys.addShutdownHook(Await.ready(client.close(), ElasticClientProvider.CloseTimeout))

  override def get(): ElasticClient[Future] = {
    val client = ElasticClientFactory(ElasticClientSettings.fromConfig(config))

    // add a shutdown hook to the client
    shutdownHook(client)

    client
  }
}

object ElasticClientProvider {
  private[elastic] val CloseTimeout = 30.seconds
}
