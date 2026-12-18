package org.edena.scripting

import scala.concurrent.duration.FiniteDuration

/**
 * How an eval ended (see [[GraalScriptPool.eval]]): its value, or why there is none. Unlike the
 * `Either[String, _]` of `evalToString`, it tells a script's own error from a time limit, a
 * cancellation or an end asked by a host function.
 */
sealed trait ScriptOutcome[+A] {

  def isSuccess: Boolean = false

  def map[B](f: A => B): ScriptOutcome[B]

  def flatMap[B](f: A => ScriptOutcome[B]): ScriptOutcome[B]
}

object ScriptOutcome {

  /** The script ran to its end; `value` is its result (the last expression). */
  final case class Succeeded[A](value: A) extends ScriptOutcome[A] {
    override def isSuccess = true
    override def map[B](f: A => B) = Succeeded(f(value))
    override def flatMap[B](f: A => ScriptOutcome[B]) = f(value)
  }

  sealed trait Unsuccessful extends ScriptOutcome[Nothing] {
    def message: String
    override def map[B](f: Nothing => B): ScriptOutcome[B] = this
    override def flatMap[B](f: Nothing => ScriptOutcome[B]): ScriptOutcome[B] = this
  }

  /**
   * The script failed: an error it raised and didn't catch, a syntax error, an exit, or a result
   * that isn't what the call expects (e.g. no JSON). `location` is where in the given code, if known.
   */
  final case class ScriptError(
    message: String,
    location: Option[ScriptLocation] = None
  ) extends Unsuccessful

  /** The eval ran out of its time limit and was stopped. */
  final case class TimedOut(limit: FiniteDuration) extends Unsuccessful {
    override def message = s"timed out after $limit"
  }

  /** The eval was cancelled from outside ([[ScriptRun.cancel]], or its pool was closed). */
  final case class Cancelled(reason: String) extends Unsuccessful {
    override def message = s"cancelled: $reason"
  }

  /** A host function the script called ended it ([[ScriptRun.end]]). */
  final case class Ended(reason: String) extends Unsuccessful {
    override def message = s"ended by the host: $reason"
  }

  /** The eval hit a resource limit of its context (e.g. a `ResourceLimits` statement limit). */
  final case class LimitExceeded(message: String) extends Unsuccessful

  /** A host function the script called threw `cause` and the script didn't catch it. */
  final case class HostError(message: String, cause: Throwable) extends Unsuccessful

  /**
   * The eval couldn't run or complete for a reason outside the script: no context could be had,
   * the pool is closed, or an internal error.
   */
  final case class Failed(message: String, cause: Option[Throwable] = None) extends Unsuccessful
}

/** A position in the code given to an eval (lines and columns from 1). */
final case class ScriptLocation(line: Int, column: Option[Int] = None)
