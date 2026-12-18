package org.edena.scripting

import org.edena.core.util.LoggingSupport
import org.edena.scripting.ScriptOutcome.{Cancelled, Ended, TimedOut, Unsuccessful}
import org.graalvm.polyglot.Context

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.FiniteDuration

/**
 * The handle of one eval, to stop it: [[cancel]] from any thread, [[end]] from a host function the
 * script calls. Pass it in [[EvalOptions.run]]; one run serves one eval.
 *
 * Stopping closes the eval's context, so a script can't catch it (a guest `try`/`catch` or
 * `except BaseException` doesn't see it), and the pool replaces a pooled context afterwards.
 */
final class ScriptRun extends LoggingSupport {

  import ScriptRun._

  private val state = new AtomicReference[State](NotStarted)
  private val stopHooks = new ConcurrentLinkedQueue[() => Unit]()
  @volatile private var closer: Thread = null

  /**
   * Cancel the eval (from any thread): one not started yet won't run, a running one is stopped, and
   * its outcome is [[ScriptOutcome.Cancelled]]. Returns false if the eval already finished or stopped.
   */
  def cancel(reason: String = "cancelled"): Boolean =
    stop(Cancelled(reason), insideHostCall = false)

  /**
   * End the eval from inside a host function the script called (on the eval's thread): the script
   * doesn't resume after the call, and the outcome is [[ScriptOutcome.Ended]] with the reason.
   * Returns normally; the host function should return right after it (its value is never seen).
   */
  def end(reason: String): Unit = {
    state.get() match {
      case Running(_) => stop(Ended(reason), insideHostCall = true)
      case NotStarted => throw new IllegalStateException("ScriptRun.end called before the eval started.")
      case _          => () // finished or stopped already
    }
    ()
  }

  /** Why the eval was stopped, if it was. */
  def stopReason: Option[Unsuccessful] =
    state.get() match {
      case Stopped(reason) => Some(reason)
      case _               => None
    }

  // ---- used by the pool ----------------------------------------------------------------------

  /** Attach the eval's context; false if the run was cancelled before it started. */
  private[scripting] def start(ctx: Context): Boolean =
    state.get() match {
      case NotStarted =>
        if (state.compareAndSet(NotStarted, Running(ctx))) true
        else start(ctx)
      case Stopped(_) => false
      case _          => throw new IllegalStateException("A ScriptRun serves one eval only.")
    }

  /** The eval returned: stops after this are no-ops. Returns the stop reason if it stopped first. */
  private[scripting] def finish(): Option[Unsuccessful] =
    state.get() match {
      case s @ Running(_) =>
        if (state.compareAndSet(s, Finished)) None
        else finish()
      case Stopped(reason) => Some(reason)
      case _               => None
    }

  private[scripting] def timeOut(limit: FiniteDuration): Boolean =
    stop(TimedOut(limit), insideHostCall = false)

  /** Whether stopping the run closed its eval's context (not if it was cancelled before it started). */
  private[scripting] def closedItsContext: Boolean = closer != null

  /**
   * Wait (bounded) until the stopped eval's context is closed: its close interrupts the eval's
   * thread, which must not happen once the pool goes on with that thread.
   */
  private[scripting] def awaitContextClosed(timeoutMs: Long): Boolean = {
    val thread = closer
    if (thread != null) thread.join(timeoutMs)
    thread == null || !thread.isAlive
  }

  /** Run `hook` when the run stops (at once if it stopped already), e.g. to wake a waiting thread. */
  private[scripting] def onStop(hook: () => Unit): Unit = {
    stopHooks.add(hook)
    if (stopReason.isDefined) runHooks()
  }

  private def stop(reason: Unsuccessful, insideHostCall: Boolean): Boolean = {
    val current = state.get()
    current match {
      case NotStarted =>
        if (state.compareAndSet(NotStarted, Stopped(reason))) true
        else stop(reason, insideHostCall)

      case Running(ctx) =>
        if (state.compareAndSet(current, Stopped(reason))) {
          closeContext(ctx, insideHostCall)
          runHooks()
          true
        } else stop(reason, insideHostCall)

      case _ => false
    }
  }

  private def runHooks(): Unit = {
    var hook = stopHooks.poll()
    while (hook != null) {
      try hook()
      catch { case e: Throwable => logger.warn(s"A script stop hook failed: ${e.getMessage}") }
      hook = stopHooks.poll()
    }
  }

  /**
   * Close the context with `cancelIfExecuting`, always on a thread of its own: a close from the eval's
   * own thread, inside a host call that then returns, threw an IllegalMonitorStateException on GraalPy
   * 24.2 (closing and then throwing from the host call works), and one from a watchdog must not block
   * it. Inside a host call, wait (bounded) until the closer is blocked waiting for the eval's thread,
   * i.e. the cancellation is posted, so the script can't run further statements after the call.
   */
  private def closeContext(ctx: Context, insideHostCall: Boolean): Unit = {
    val closer = new Thread(
      () =>
        try ctx.close(true)
        catch { case e: Throwable => logger.debug(s"Closing a stopped script's context: ${e.getMessage}") },
      "graal-script-stopper"
    )
    closer.setDaemon(true)
    this.closer = closer
    closer.start()

    if (insideHostCall) {
      // the cancellation interrupts this (the eval's) thread, or leaves the closer waiting for it
      val deadline = System.nanoTime() + CancelPostTimeoutMs * 1000000L
      def posted = closer.getState match {
        case Thread.State.WAITING | Thread.State.TIMED_WAITING | Thread.State.TERMINATED => true
        case _ => false
      }
      try while (!posted && System.nanoTime() < deadline) Thread.sleep(1)
      catch { case _: InterruptedException => () }
    }
  }
}

object ScriptRun {

  private val CancelPostTimeoutMs = 5000L

  private sealed trait State
  private case object NotStarted extends State
  private final case class Running(ctx: Context) extends State
  private case object Finished extends State
  private final case class Stopped(reason: Unsuccessful) extends State
}

/**
 * Options of one eval.
 *
 * @param isolated
 *   run in a fresh context created for this eval and closed afterwards (see [[GraalScriptPool]]);
 *   false uses the pool's mode.
 * @param timeout
 *   the eval's time limit, from its start in a context (not counting the wait for a free context);
 *   None takes the pool's [[GraalPoolConfig.evalTimeout]].
 * @param run
 *   a handle to cancel the eval from another thread, or to end it from a host function; one per eval.
 */
final case class EvalOptions(
  isolated: Boolean = false,
  timeout: Option[FiniteDuration] = None,
  run: Option[ScriptRun] = None
)
