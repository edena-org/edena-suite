package org.edena.scripting

import akka.actor.{ActorSystem, CoordinatedShutdown}
import org.edena.core.akka.guice.{AkkaModule, ConfigModule, GuiceContainer}
import org.edena.scripting.ScriptOutcome.{Cancelled, Failed, Succeeded}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/**
 * The Guice factories close their pools when the application stops: Play's stop and an actor system's
 * termination run Akka's CoordinatedShutdown, as this test does.
 */
class GraalPoolShutdownTest extends AnyFlatSpec with Matchers with GuiceContainer {

  override protected def modules = Seq(
    new ConfigModule(),
    new AkkaModule(includeExecutionContext = true),
    new GraalVmModule()
  )

  private implicit val ec: ExecutionContext = ExecutionContext.global

  "The pools from the Guice factories" should "be closed by the application's shutdown, cancelling the running evals" in {
    val jsDefault = instance[GraalScriptPool, JsDefault]
    val pyDefault = instance[GraalScriptPool, PyDefault]
    val js = instance[GraalPoolFactory, JsPoolFactory].apply(GraalPoolConfig(poolSize = Some(1)))
    val py = instance[GraalPoolFactory, PyPoolFactory].apply(GraalPoolConfig(poolSize = Some(1)))
    val pools = Seq(jsDefault, pyDefault, js, py)

    pools.foreach(_.eval("1") shouldBe Succeeded("1"))

    val runningJs = Future(js.eval("while (true) {}"))
    val runningPy = Future(py.eval("while True:\n    pass"))
    Thread.sleep(1000)
    pools.foreach(_.isClosed shouldBe false)

    val system = instance[ActorSystem]
    val start = System.currentTimeMillis()
    Await.result(CoordinatedShutdown(system).run(CoordinatedShutdown.UnknownReason), 60.seconds)
    val shutdownMs = System.currentTimeMillis() - start

    pools.foreach(_.isClosed shouldBe true)
    Await.result(runningJs, 30.seconds) shouldBe Cancelled("the script pool was closed")
    Await.result(runningPy, 30.seconds) shouldBe Cancelled("the script pool was closed")
    pools.foreach(_.eval("1") shouldBe a[Failed])
    info(s"shutdown took $shutdownMs ms")
    shutdownMs should be < 30000L
  }
}
