package org.edena.store.elastic

import com.typesafe.config.Config

/**
 * Connection settings of an Elasticsearch client, see [[ElasticClientFactory]]. The defaults: `http://localhost:9200`,
 * no credentials, 10-minute timeouts.
 *
 * What isn't a setting here (e.g. an own `SSLContext`, a proxy, default headers) can be set on the HTTP client
 * itself, with [[ElasticClientFactory]]'s `customizeHttpClient`. With an API key, default headers set there replace
 * its `Authorization` header (`setDefaultHeaders` takes all the headers): include it too.
 *
 * @param username
 *   Basic authentication, together with the password
 * @param apiKey
 *   API key authentication (instead of a username and password): the encoded key, i.e. the Base64 of `id:api_key`, as
 *   Elasticsearch returns it (`encoded`)
 * @param additionalNodes
 *   The cluster's other nodes to send requests to, besides `host:port` (with the same scheme)
 */
case class ElasticClientSettings(
  host: String = "localhost",
  port: Int = 9200,
  scheme: String = "http",
  username: Option[String] = None,
  password: Option[String] = None,
  connectionRequestTimeoutMs: Int = ElasticClientSettings.DefaultTimeoutMs,
  connectionTimeoutMs: Int = ElasticClientSettings.DefaultTimeoutMs,
  socketTimeoutMs: Int = ElasticClientSettings.DefaultTimeoutMs,
  apiKey: Option[String] = None,
  additionalNodes: Seq[ElasticNode] = Nil
) {
  require(
    apiKey.isEmpty || (username.isEmpty && password.isEmpty),
    "Either an API key or a username with a password expected for Elasticsearch authentication, not both."
  )

  /**
   * All the nodes: `host:port` and the additional ones.
   */
  def nodes: Seq[ElasticNode] = ElasticNode(host, port) +: additionalNodes

  // never the password or the API key, e.g. in a log
  override def toString: String =
    s"ElasticClientSettings($scheme://${nodes.map(node => s"${node.host}:${node.port}").mkString(",")}, " +
      s"username = ${username.getOrElse("-")}, password = ${masked(password)}, API key = ${masked(apiKey)}, " +
      s"timeouts (ms): connection request = $connectionRequestTimeoutMs, connection = $connectionTimeoutMs, " +
      s"socket = $socketTimeoutMs)"

  private def masked(secret: Option[String]) = secret.map(_ => "***").getOrElse("-")
}

case class ElasticNode(
  host: String,
  port: Int = 9200
)

object ElasticClientSettings {

  val DefaultTimeoutMs = 600000

  /**
   * The settings in the config's `elastic` block: `uri` (`host:port`) or `host` and `port`; optionally `scheme`,
   * `username` and `password`, or `api_key`, `additional_nodes` (`host:port`s separated by commas),
   * `connection_request.timeout`, `connection.timeout` and `socket.timeout` (ms).
   */
  def fromConfig(config: Config): ElasticClientSettings = {
    val elasticConfig = ElasticInternalConfig(config)
    val options = elasticConfig.options

    def timeout(key: String) = options.get(key).map(_.toInt).getOrElse(DefaultTimeoutMs)

    ElasticClientSettings(
      host = elasticConfig.host,
      port = elasticConfig.port,
      scheme = options.getOrElse("scheme", "http"),
      username = options.get("username"),
      password = options.get("password"),
      connectionRequestTimeoutMs = timeout("connection_request.timeout"),
      connectionTimeoutMs = timeout("connection.timeout"),
      socketTimeoutMs = timeout("socket.timeout"),
      apiKey = options.get("api_key"),
      additionalNodes = options.get("additional_nodes").map(parseNodes).getOrElse(Nil)
    )
  }

  // "host1:9200, host2" (the default port if none)
  private def parseNodes(nodes: String): Seq[ElasticNode] =
    nodes.split(',').toSeq.map(_.trim).filter(_.nonEmpty).map { node =>
      node.split(":", -1) match {
        case Array(host)       => ElasticNode(host)
        case Array(host, port) => ElasticNode(host, port.toInt)
        case _ => throw new IllegalArgumentException(s"An Elasticsearch node as host:port expected, got '$node'.")
      }
    }
}
