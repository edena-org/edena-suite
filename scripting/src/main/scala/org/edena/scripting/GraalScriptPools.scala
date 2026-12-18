package org.edena.scripting

import org.graalvm.polyglot.{Context, Engine}

/**
 * Creates script pools without Guice (and without Akka): the caller closes them (`close()`), e.g.
 * at its application's shutdown. The Guice factories ([[GraalVmModule]]) add the application config's
 * defaults and close the pools at the application's stop.
 */
object GraalScriptPools {

  /** A JavaScript pool. */
  def js(
    config: GraalPoolConfig,
    extendEngine: Option[Engine#Builder => Unit] = None,
    extendContextBuilder: Option[(Context#Builder, Int) => Unit] = None,
    extendContext: Option[Context => Unit] = None
  ): GraalScriptPool =
    new GraalJsPool(config, extendEngine, extendContextBuilder, extendContext)

  /**
   * A Python (GraalPy) pool. `useNewReset` restores the context's state from a snapshot after each
   * use; false takes the former reset (deleting globals).
   */
  def python(
    config: GraalPoolConfig,
    extendEngine: Option[Engine#Builder => Unit] = None,
    extendContextBuilder: Option[(Context#Builder, Int) => Unit] = None,
    extendContext: Option[Context => Unit] = None,
    useNewReset: Boolean = true
  ): GraalScriptPool =
    new GraalPyPool(config, extendEngine, extendContextBuilder, extendContext, useNewReset)
}
