package org.edena.ada.server.services.transformers

import java.lang.reflect.{InvocationHandler, Method, Proxy}

import scala.reflect.{ClassTag, classTag}

private object ServiceStubs {

  // a stub of the interface, delegating to `handle` (by method name and args)
  def stub[T: ClassTag](handle: PartialFunction[(String, Seq[AnyRef]), AnyRef]): T =
    Proxy.newProxyInstance(
      getClass.getClassLoader,
      Array(classTag[T].runtimeClass),
      new InvocationHandler {
        override def invoke(proxy: AnyRef, method: Method, args: Array[AnyRef]) = {
          val nameAndArgs = (method.getName, Option(args).map(_.toSeq).getOrElse(Nil))
          nameAndArgs match {
            case ("toString", Nil) => "stub"
            case ("hashCode", Nil) => Int.box(System.identityHashCode(proxy))
            case ("equals", Seq(other)) => Boolean.box(proxy eq other)
            case _ if handle.isDefinedAt(nameAndArgs) => handle(nameAndArgs)
            // a default argument, as the trait defines it
            case _ if method.isDefault && method.getName.contains("$default$") =>
              InvocationHandler.invokeDefault(proxy, method, Option(args).getOrElse(Array.empty[AnyRef]): _*)
            case _ => throw new UnsupportedOperationException(s"Stub method '${method.getName}' not supported.")
          }
        }
      }
    ).asInstanceOf[T]
}
