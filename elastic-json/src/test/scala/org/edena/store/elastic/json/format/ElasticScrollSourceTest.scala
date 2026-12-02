package org.edena.store.elastic.json.format

import akka.actor.ActorSystem
import akka.stream.scaladsl.{Keep, Sink}
import akka.stream.{KillSwitches, Materializer}
import cats.instances.future._
import com.sksamuel.elastic4s.{ElasticClient, ElasticRequest, HttpClient, HttpEntity, HttpResponse}
import org.edena.core.UUIDIdentity
import org.edena.core.store.EdenaDataStoreException
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Millis, Seconds, Span}
import play.api.libs.json.{Json, OFormat}

import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration._
import scala.concurrent.{Await, Future, Promise}
import scala.jdk.CollectionConverters._

case class ScrollItem(
  id: Option[UUID] = None,
  name: String
)

object ScrollItem {
  implicit val format: OFormat[ScrollItem] = Json.format[ScrollItem]

  implicit object ScrollItemIdentity extends UUIDIdentity[ScrollItem] {
    override val name = "id"
    override def of(entity: ScrollItem) = entity.id
    override protected def set(entity: ScrollItem, id: Option[UUID]) = entity.copy(id = id)
  }
}

/**
 * A store's scroll stream against a fake Elasticsearch that answers the search when the test lets it: a timed-out page
 * fails the stream, and the scroll is cleared once, at the end, at a failure, and also when its page arrives after
 * the stream was closed. No Elasticsearch needed.
 */
class ElasticScrollSourceTest extends AnyFlatSpec with Matchers with Eventually with BeforeAndAfterAll {

  private implicit val system: ActorSystem = ActorSystem("ElasticScrollSourceTest")
  private implicit val materializer: Materializer = Materializer(system)

  // the clearing runs in the background
  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(10, Seconds), interval = Span(20, Millis))

  private val index = "test_scroll_source"

  override def afterAll(): Unit = {
    Await.ready(system.terminate(), 30.seconds)
    super.afterAll()
  }

  private def await[T](future: Future[T]): T = Await.result(future, 30.seconds)

  private def page(
    timedOut: Boolean,
    hits: Int
  ) = {
    val hitsJson = (0 until hits).map { i =>
      s"""{"_index": "$index", "_id": "${UUID.randomUUID()}", "_score": 1.0, "_source": {"name": "item $i"}}"""
    }
    s"""{"_scroll_id": "s1", "took": 1, "timed_out": $timedOut,
       |  "_shards": {"total": 1, "successful": 1, "skipped": 0, "failed": 0},
       |  "hits": {"total": {"value": $hits, "relation": "eq"}, "max_score": 1.0, "hits": [${hitsJson.mkString(", ")}]}}""".stripMargin
  }

  // Answers the search with `firstPage` once released, a scroll's next page with no hits, and a clear with success
  private final class FakeElasticsearch(firstPage: String) extends HttpClient[Future] {
    val release: Promise[Unit] = Promise()
    private val requests = new ConcurrentLinkedQueue[ElasticRequest]()

    override def send(request: ElasticRequest): Future[HttpResponse] = {
      requests.add(request)

      (request.method, request.endpoint) match {
        case ("POST", endpoint) if endpoint == s"/$index/_search" =>
          release.future.map(_ => answer(200, firstPage))

        case ("POST", "/_search/scroll") =>
          Future.successful(answer(200, page(timedOut = false, hits = 0)))

        case ("DELETE", "/_search/scroll/") =>
          Future.successful(answer(200, """{"succeeded": true, "num_freed": 1}"""))

        case (method, endpoint) =>
          Future.successful(
            answer(400, s"""{"error": {"type": "unexpected_request", "reason": "$method $endpoint"}, "status": 400}""")
          )
      }
    }

    override def close(): Future[Unit] = Future.unit

    def searches: Int = sent("POST", s"/$index/_search").size
    def scrollPages: Int = sent("POST", "/_search/scroll").size

    def clearedScrollIds: Seq[String] =
      sent("DELETE", "/_search/scroll/").flatMap { request =>
        request.entity.collect { case HttpEntity.StringEntity(content, _) =>
          (Json.parse(content) \ "scroll_id").as[Seq[String]]
        }.getOrElse(Nil)
      }

    def unexpected: Seq[String] =
      requests.asScala.toSeq.map(r => s"${r.method} ${r.endpoint}").filterNot { request =>
        Set(s"POST /$index/_search", "POST /_search/scroll", "DELETE /_search/scroll/").contains(request)
      }

    private def sent(
      method: String,
      endpoint: String
    ): Seq[ElasticRequest] =
      requests.asScala.toSeq.filter(r => r.method == method && r.endpoint == endpoint)

    private def answer(
      status: Int,
      json: String
    ) = HttpResponse(status, Some(HttpEntity.StringEntity(json, None)), Map.empty)
  }

  private def storeOver(elastic: FakeElasticsearch) =
    ElasticFormatStores.crud[ScrollItem, UUID](ElasticClient(elastic), index)

  "A scroll stream" should "read the pages to an empty one, then clear its scroll once" in {
    val elastic = new FakeElasticsearch(page(timedOut = false, hits = 2))
    elastic.release.success(())

    val items = await(storeOver(elastic).findAsStream().flatMap(_.runWith(Sink.seq)))

    items.map(_.name) shouldBe Seq("item 0", "item 1")
    elastic.scrollPages shouldBe 1
    eventually(elastic.clearedScrollIds shouldBe Seq("s1"))
    elastic.unexpected shouldBe empty
  }

  it should "fail on a timed-out page, whose hits may be incomplete, and clear its scroll" in {
    val elastic = new FakeElasticsearch(page(timedOut = true, hits = 2))
    elastic.release.success(())

    val failure = await(storeOver(elastic).findAsStream().flatMap(_.runWith(Sink.seq)).failed)

    failure shouldBe an[EdenaDataStoreException]
    failure.getMessage should include("timed out")
    elastic.scrollPages shouldBe 0
    eventually(elastic.clearedScrollIds shouldBe Seq("s1"))
    elastic.unexpected shouldBe empty
  }

  it should "clear the scroll of a page arriving after the stream was cancelled" in {
    val elastic = new FakeElasticsearch(page(timedOut = false, hits = 2))
    val source = await(storeOver(elastic).findAsStream())

    val (killSwitch, done) = source.viaMat(KillSwitches.single)(Keep.right).toMat(Sink.seq)(Keep.both).run()

    // cancelled with the search on its way: the stream ends without waiting for it, with nothing to clear yet
    eventually(elastic.searches shouldBe 1)
    killSwitch.shutdown()
    await(done) shouldBe empty
    // `done` completes as the cancellation goes upstream, in the same run of the stream's interpreter that then closes
    // the source's scroll: a moment for it to get there, so the answer below comes after the close
    Thread.sleep(300)
    elastic.clearedScrollIds shouldBe empty

    // the search's answer arrives: its scroll is cleared, and no other page is asked for
    elastic.release.success(())
    eventually(elastic.clearedScrollIds shouldBe Seq("s1"))
    elastic.scrollPages shouldBe 0
    elastic.unexpected shouldBe empty
  }
}
