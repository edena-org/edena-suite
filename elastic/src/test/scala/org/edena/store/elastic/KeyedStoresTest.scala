package org.edena.store.elastic

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

class KeyedStoresTest extends AnyFlatSpec with Matchers {

  private def await[T](future: Future[T]) = Await.result(future, 10.seconds)

  // a "store" per key: its name and the creation's number
  private case class TestStore(key: String, creation: Int)

  "KeyedStores" should "create a key's store once, also for concurrent first uses" in {
    val creations = new AtomicInteger()

    val stores = KeyedStores[String, TestStore] { key =>
      val creation = creations.incrementAndGet()
      Future { Thread.sleep(100); TestStore(key, creation) }
    }

    val firstUses = await(Future.sequence((1 to 20).map(_ => Future(stores("a")).flatten)))

    firstUses.distinct should have size 1
    creations.get shouldBe 1

    await(stores("a")) shouldBe firstUses.head
    await(stores("b")).key shouldBe "b"
    creations.get shouldBe 2
    stores.keys shouldBe Set("a", "b")
  }

  it should "not keep a failed creation" in {
    val creations = new AtomicInteger()

    val stores = KeyedStores[String, TestStore] { key =>
      creations.incrementAndGet() match {
        case 1 => Future.failed(new IllegalStateException("index not created"))
        case 2 => throw new IllegalStateException("thrown")
        case n => Future.successful(TestStore(key, n))
      }
    }

    an[IllegalStateException] should be thrownBy await(stores("a"))
    // a create that throws fails the future (rather than the call)
    val thrown = stores("a")
    an[IllegalStateException] should be thrownBy await(thrown)
    stores.keys shouldBe empty

    await(stores("a")) shouldBe TestStore("a", 3)
    stores.keys shouldBe Set("a")
  }

  it should "create an evicted key's store again" in {
    val creations = new AtomicInteger()
    val stores = KeyedStores[String, TestStore](key => Future.successful(TestStore(key, creations.incrementAndGet())))

    await(stores("a")).creation shouldBe 1
    stores.evict("a")
    await(stores("a")).creation shouldBe 2
  }
}
