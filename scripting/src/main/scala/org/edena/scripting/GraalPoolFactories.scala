package org.edena.scripting

import akka.Done
import akka.actor.CoordinatedShutdown
import com.typesafe.config.Config
import org.edena.core.util.ConfigImplicits.ConfigExt
import org.graalvm.polyglot.{Context, Engine}

import javax.inject.Inject
import scala.concurrent.duration.{FiniteDuration, MILLISECONDS}
import scala.concurrent.{ExecutionContext, Future}

// The Guice factories of the pools (GraalVmModule): the pool defaults from the application's config
// (graalvm.<js|python>.*), and the pool's close registered with Akka's CoordinatedShutdown, which runs
// on an application's stop (Play) or the actor system's termination. The pools themselves don't use
// Akka: without Guice, create them by GraalScriptPools and close them yourself.

final private class GraalJsPoolFactoryImpl @Inject() (
  appConfig: Config,
  coordinatedShutdown: CoordinatedShutdown
)(
  implicit ec: ExecutionContext
) extends GraalPoolFactory {

  override def apply(
    config: GraalPoolConfig,
    extendEngine: Option[Engine#Builder => Unit],
    extendContextBuilder: Option[(Context#Builder, Int) => Unit],
    extendContext: Option[Context => Unit]
  ): GraalScriptPool = {
    val pool = GraalScriptPools.js(
      GraalPoolFactories.withAppDefaults(config, appConfig, "js"),
      extendEngine,
      extendContextBuilder,
      extendContext
    )
    GraalPoolFactories.closeOnShutdown(pool, coordinatedShutdown)
    pool
  }
}

final private class GraalPyPoolFactoryImpl @Inject() (
  appConfig: Config,
  coordinatedShutdown: CoordinatedShutdown
)(
  implicit ec: ExecutionContext
) extends GraalPoolFactory {

  override def apply(
    config: GraalPoolConfig,
    extendEngine: Option[Engine#Builder => Unit],
    extendContextBuilder: Option[(Context#Builder, Int) => Unit],
    extendContext: Option[Context => Unit]
  ): GraalScriptPool = {
    val pool = GraalScriptPools.python(
      GraalPoolFactories.withAppDefaults(config, appConfig, "python"),
      extendEngine,
      extendContextBuilder,
      extendContext,
      useNewReset = appConfig.optionalBoolean("graalvm.python.use_new_reset").getOrElse(true)
    )
    GraalPoolFactories.closeOnShutdown(pool, coordinatedShutdown)
    pool
  }
}

private object GraalPoolFactories {

  /** The pool config's unset options from `graalvm.<language>.*`. */
  def withAppDefaults(
    config: GraalPoolConfig,
    appConfig: Config,
    language: String
  ): GraalPoolConfig = {
    val prefix = s"graalvm.$language"
    config.copy(
      poolSize = config.poolSize.orElse(appConfig.optionalInt(s"$prefix.pool_size")),
      resetAfterEachUse = config.resetAfterEachUse.orElse(appConfig.optionalBoolean(s"$prefix.reset_after_each_use")),
      freshContextPerUse = config.freshContextPerUse ||
        appConfig.optionalBoolean(s"$prefix.fresh_context_per_use").getOrElse(false),
      evalTimeout = config.evalTimeout.orElse(
        if (appConfig.hasPath(s"$prefix.eval_timeout"))
          Some(FiniteDuration(appConfig.getDuration(s"$prefix.eval_timeout").toMillis, MILLISECONDS))
        else None
      )
    )
  }

  /** Close the pool when the application stops (before its services: running evals are cancelled). */
  def closeOnShutdown(
    pool: GraalScriptPool,
    coordinatedShutdown: CoordinatedShutdown
  )(
    implicit ec: ExecutionContext
  ): Unit =
    coordinatedShutdown.addTask(
      CoordinatedShutdown.PhaseServiceUnbind,
      s"graal-${pool.language}-pool-shutdown"
    ) { () =>
      Future {
        pool.close()
        Done
      }
    }
}
