package org.edena.store.elastic.client

import com.typesafe.config.ConfigFactory
import org.edena.store.elastic.{ElasticClientSettings, ElasticNode}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ElasticClientSettingsTest extends AnyFlatSpec with Matchers {

  "ElasticClientSettings" should "default to localhost with no credentials and 10-minute timeouts" in {
    val settings = ElasticClientSettings()

    settings.host shouldBe "localhost"
    settings.port shouldBe 9200
    settings.scheme shouldBe "http"
    settings.username shouldBe None
    settings.password shouldBe None
    Seq(settings.connectionRequestTimeoutMs, settings.connectionTimeoutMs, settings.socketTimeoutMs).distinct shouldBe
      Seq(600000)
  }

  it should "read the config's elastic block" in {
    val config = ConfigFactory.parseString(
      """elastic {
        |  host = "es.internal"
        |  port = 9243
        |  scheme = "https"
        |  username = "app"
        |  password = "secret"
        |  connection_request.timeout = 1000
        |  connection.timeout = 2000
        |  socket.timeout = 3000
        |}""".stripMargin
    )

    ElasticClientSettings.fromConfig(config) shouldBe ElasticClientSettings(
      host = "es.internal",
      port = 9243,
      scheme = "https",
      username = Some("app"),
      password = Some("secret"),
      connectionRequestTimeoutMs = 1000,
      connectionTimeoutMs = 2000,
      socketTimeoutMs = 3000
    )
  }

  it should "read a uri, with the defaults for the rest" in {
    val config = ConfigFactory.parseString("""elastic.uri = "10.0.0.5:9201"""")

    ElasticClientSettings.fromConfig(config) shouldBe ElasticClientSettings(host = "10.0.0.5", port = 9201)
  }

  it should "read an API key and additional nodes" in {
    val config = ConfigFactory.parseString(
      """elastic {
        |  host = "es1.internal"
        |  port = 9243
        |  scheme = "https"
        |  api_key = "ZW5jb2RlZA=="
        |  additional_nodes = "es2.internal:9243, es3.internal"
        |}""".stripMargin
    )

    val settings = ElasticClientSettings.fromConfig(config)

    settings shouldBe ElasticClientSettings(
      host = "es1.internal",
      port = 9243,
      scheme = "https",
      apiKey = Some("ZW5jb2RlZA=="),
      additionalNodes = Seq(ElasticNode("es2.internal", 9243), ElasticNode("es3.internal", 9200))
    )
    settings.nodes shouldBe
      Seq(ElasticNode("es1.internal", 9243), ElasticNode("es2.internal", 9243), ElasticNode("es3.internal", 9200))
  }

  it should "default to a single node and no API key" in {
    val settings = ElasticClientSettings()

    settings.apiKey shouldBe None
    settings.nodes shouldBe Seq(ElasticNode("localhost", 9200))
  }

  it should "refuse an API key together with a username or password" in {
    an[IllegalArgumentException] should be thrownBy
      ElasticClientSettings(username = Some("app"), password = Some("secret"), apiKey = Some("key"))

    an[IllegalArgumentException] should be thrownBy
      ElasticClientSettings.fromConfig(ConfigFactory.parseString("""elastic { host = "h", port = 9200, username = "app", api_key = "key" }"""))
  }

  it should "refuse a malformed additional node" in {
    an[IllegalArgumentException] should be thrownBy
      ElasticClientSettings.fromConfig(ConfigFactory.parseString("""elastic { host = "h", port = 9200, additional_nodes = "a:1:2" }"""))
  }

  it should "never show the password or the API key" in {
    val shown = ElasticClientSettings(username = Some("app"), password = Some("secret")).toString

    shown should include("app")
    shown should not include ("secret")

    val shownWithKey = ElasticClientSettings(apiKey = Some("secret-key"), additionalNodes = Seq(ElasticNode("es2"))).toString

    shownWithKey should include("localhost:9200,es2:9200")
    shownWithKey should not include ("secret-key")
  }
}
