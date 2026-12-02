package org.edena.store.elastic

import com.sksamuel.elastic4s.http.JavaClient
import com.sksamuel.elastic4s.{ElasticClient, ElasticNodeEndpoint, ElasticProperties, ElasticRequest, HttpClient, HttpResponse}
import cats.instances.future._
import org.apache.http.Header
import org.apache.http.auth.{AuthScope, UsernamePasswordCredentials}
import org.apache.http.client.config.RequestConfig
import org.apache.http.impl.client.BasicCredentialsProvider
import org.apache.http.impl.nio.client.HttpAsyncClientBuilder
import org.apache.http.message.BasicHeader
import org.edena.core.util.LoggingSupport
import org.elasticsearch.client.RestClientBuilder.HttpClientConfigCallback

import java.util.Collections
import scala.concurrent.{ExecutionContext, Future}

/**
 * Creates Elasticsearch clients, with no dependency injection. The caller owns a created client and closes it (unlike
 * [[ElasticClientProvider]]'s, which closes it at the JVM's or actor system's shutdown).
 */
object ElasticClientFactory extends LoggingSupport {

  // Elasticsearch runs a request with this header as the named user (the client's user needs the run_as privilege)
  val RunAsHeader = "es-security-runas-user"

  // the client's responses are completed on this context (cheap work: the HTTP I/O has its own threads)
  private implicit val ec: ExecutionContext = ExecutionContext.global

  def apply(settings: ElasticClientSettings = ElasticClientSettings()): ElasticClient[Future] =
    apply(settings, identity[HttpAsyncClientBuilder] _)

  /**
   * @param customizeHttpClient
   *   Sets what the settings don't cover on the (Apache) HTTP client, e.g. an own `SSLContext` for a cluster whose
   *   certificate isn't in the JVM's trust store (`_.setSSLContext(sslContext)`) or a proxy (`_.setProxy(proxy)`).
   *   Applied last, so it can also replace what the settings set (the credentials, the API key's default header).
   */
  def apply(
    settings: ElasticClientSettings,
    customizeHttpClient: HttpAsyncClientBuilder => HttpAsyncClientBuilder
  ): ElasticClient[Future] =
    ElasticClient(javaClient(settings, customizeHttpClient))

  /**
   * A client whose requests run as the given user: over the given client's connections, adding the run-as header to
   * each request. Elasticsearch authenticates the client's user, which needs the `run_as` privilege for the user, and
   * applies the user's roles. Closing it does nothing; the given client stays the owner of the connections.
   */
  def runAs(
    client: ElasticClient[Future],
    user: String
  ): ElasticClient[Future] = {
    require(user.trim.nonEmpty, "A run-as user expected.")

    // over the connections, not another run-as client
    val connections = client.client match {
      case runAsClient: RunAsHttpClient => runAsClient.underlying
      case httpClient                   => httpClient
    }

    ElasticClient(new RunAsHttpClient(connections, user))
  }

  private def javaClient(
    settings: ElasticClientSettings,
    customize: HttpAsyncClientBuilder => HttpAsyncClientBuilder
  ): HttpClient[Future] = {
    val credentials = settings.username.zip(settings.password).map { case (username, password) =>
      logger.info(s"Using username '$username' with password for Elasticsearch authentication")

      val provider = new BasicCredentialsProvider()
      provider.setCredentials(AuthScope.ANY, new UsernamePasswordCredentials(username, password))
      provider
    }

    val apiKeyHeader = settings.apiKey.map { apiKey =>
      logger.info("Using an API key for Elasticsearch authentication")
      new BasicHeader("Authorization", s"ApiKey $apiKey")
    }

    val httpClientConfigCallback = new HttpClientConfigCallback {
      override def customizeHttpClient(httpClientBuilder: HttpAsyncClientBuilder): HttpAsyncClientBuilder = {
        credentials.foreach(httpClientBuilder.setDefaultCredentialsProvider)
        apiKeyHeader.foreach(header => httpClientBuilder.setDefaultHeaders(Collections.singletonList[Header](header)))
        customize(httpClientBuilder)
      }
    }

    val endpoints = settings.nodes.map(node => ElasticNodeEndpoint(settings.scheme, node.host, node.port, None))

    JavaClient(
      props = ElasticProperties(endpoints),
      requestConfigCallback = (requestConfigBuilder: RequestConfig.Builder) =>
        requestConfigBuilder
          .setConnectionRequestTimeout(settings.connectionRequestTimeoutMs)
          .setConnectTimeout(settings.connectionTimeoutMs)
          .setSocketTimeout(settings.socketTimeoutMs),
      httpClientConfigCallback = httpClientConfigCallback
    )
  }

}

// Adds the run-as header to each request; never closes the connections it sends them over (their client does)
private[elastic] final class RunAsHttpClient(
  val underlying: HttpClient[Future],
  val user: String
) extends HttpClient[Future] {

  override def send(request: ElasticRequest): Future[HttpResponse] =
    underlying.send(request.addHeader(ElasticClientFactory.RunAsHeader, user))

  override def close(): Future[Unit] = Future.unit
}
