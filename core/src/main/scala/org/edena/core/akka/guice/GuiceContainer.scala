package org.edena.core.akka.guice

import akka.actor.ActorSystem
import com.google.inject.{Guice, Injector, Module}
import com.typesafe.config.Config
import net.codingwell.scalaguice.InjectorExtensions._

import java.lang.annotation.Annotation
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}
import scala.reflect.ClassTag
import scala.reflect.runtime.universe.TypeTag

trait GuiceContainer {

  protected def modules: Seq[Module]

  protected lazy val injector: Injector = Guice.createInjector(modules :_*)

  protected lazy val config = instance[Config]

  // a TypeTag (not a Manifest), which carries also a higher-kinded type argument, as ElasticClient[Future]'s
  protected def instance[T: TypeTag] = injector.instance[T]

  protected def instance[T: TypeTag, A <: Annotation : ClassTag] = injector.instance[T, A]

  protected def result[T](future: Future[T]) =
    Await.result(future, 100.minutes)

  protected def terminate: Unit = {
    val system = instance[ActorSystem]
    system.terminate
    Await.result(system.whenTerminated, 1.day)
  }
}