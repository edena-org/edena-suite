package org.edena.scripting

import com.typesafe.config.{ConfigFactory, ConfigParseOptions}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration._

/** The time limit the Guice factories give a pool, from the module's config or an app's. */
class GraalPoolDefaultsTest extends AnyFlatSpec with Matchers {

  private val moduleConfig = ConfigFactory.parseResources("application.conf", ConfigParseOptions.defaults())

  private def timeouts(appConfig: String, poolConfig: GraalPoolConfig = GraalPoolConfig()) = {
    val config = ConfigFactory.parseString(appConfig).withFallback(moduleConfig)
    Seq("js", "python").map(GraalPoolFactories.withAppDefaults(poolConfig, config, _).evalTimeout)
  }

  "The time limit" should "be an hour by default" in {
    timeouts("") shouldBe Seq(Some(1.hour), Some(1.hour))
  }

  it should "be changed or removed by the app's config" in {
    timeouts("graalvm.js.eval_timeout = 30s, graalvm.python.eval_timeout = null") shouldBe Seq(Some(30.seconds), None)
  }

  it should "be the pool's own if it has one" in {
    timeouts("", GraalPoolConfig(evalTimeout = Some(5.seconds))) shouldBe Seq.fill(2)(Some(5.seconds))
  }
}
