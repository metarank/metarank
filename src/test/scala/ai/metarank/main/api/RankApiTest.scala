package ai.metarank.main.api

import ai.metarank.api.routes.RankApi
import ai.metarank.api.routes.RankApi.RankResponse
import ai.metarank.fstore.memory.MemPersistence
import ai.metarank.ml.Ranker
import ai.metarank.util.{TestFeatureMapping, TestRankingEvent}
import cats.effect.{Deferred, IO}
import cats.effect.std.Semaphore
import scala.concurrent.duration.*
import cats.effect.unsafe.implicits.global
import org.http4s.{Entity, Method, Request, Response, Status, Uri}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import io.circe.syntax.*
import io.circe.parser.*
import scodec.bits.ByteVector

class RankApiTest extends AnyFlatSpec with Matchers {
  lazy val mapping = TestFeatureMapping()
  lazy val store   = MemPersistence(mapping.schema)
  lazy val service = RankApi(Ranker(mapping, store))

  it should "respond with the same data reranked" in {
    val response =
      service.ranker
        .rerank(TestRankingEvent(List("p1", "p2", "p3")), "random", explain = false, silent = false)
        .unsafeRunSync()
    response.items.map(_.item.value) shouldBe List("p1", "p2", "p3")
  }

  it should "accept ranking json event with explain" in {
    val response = post(
      uri = "http://localhost:8080/rank/random?explain=true",
      payload = TestRankingEvent.event(List("p1", "p2", "p3")).asJson.noSpaces
    )
    val br = 1
    response.map(_.items.size) shouldBe Right(3)
    response.map(_.state.isDefined) shouldBe Right(true)
    response.forall(_.items.forall(_.features.isEmpty)) shouldBe false
  }

  it should "accept ranking json event without explain" in {
    val response = post(
      uri = "http://localhost:8080/rank/random?explain=false",
      payload = TestRankingEvent.event(List("p1", "p2", "p3")).asJson.noSpaces
    )
    response.map(_.items.size) shouldBe Right(3)
    response.map(_.state.isDefined) shouldBe Right(false)
    response.forall(_.items.forall(_.features.isEmpty)) shouldBe true
  }

  it should "return every candidate when ranking admission is enabled" in {
    val items   = List.tabulate(500)(index => s"item-$index")
    val config  = ai.metarank.config.ApiConfig.RankConfig(2, 5.seconds)
    val rankApi = RankApi.create(Ranker(mapping, store), Some(config)).unsafeRunSync()
    val uri     = "http://localhost:8080/rank/random"
    val result  = post(uri, TestRankingEvent.event(items).asJson.noSpaces, rankApi)
    result.map(_.items.map(_.item.value)) shouldBe Right(items)
  }

  it should "reject a concurrent request and release capacity after cancellation" in {
    val statuses = (for {
      semaphore <- Semaphore[IO](1)
      admission = new RankApi.Admission(semaphore, 10.seconds)
      started <- Deferred[IO, Unit]
      active  <- admission.run(started.complete(()) *> IO.never).start
      _       <- started.get
      busy    <- admission.run(IO.pure(Response[IO](Status.Ok)))
      _       <- active.cancel
      _       <- semaphore.permit.use(_ => IO.unit).timeout(2.seconds)
      next    <- admission.run(IO.pure(Response[IO](Status.Ok)))
    } yield (busy.status, next.status)).unsafeRunSync()
    statuses shouldBe (Status.ServiceUnavailable, Status.Ok)
  }

  it should "return the deadline response while uncancelable work still owns the slot" in {
    val statuses = (for {
      semaphore <- Semaphore[IO](1)
      admission = new RankApi.Admission(semaphore, 100.millis)
      started <- Deferred[IO, Unit]
      finish  <- Deferred[IO, Unit]
      reply <- admission.run(IO.uncancelable(_ => started.complete(()) *> finish.get.as(Response[IO](Status.Ok)))).start
      _     <- started.get.timeout(2.seconds)
      during <- (for {
        timedOut <- reply.joinWithNever.timeout(2.seconds)
        busy     <- admission.run(IO.pure(Response[IO](Status.Ok)))
      } yield (timedOut.status, busy.status)).guarantee(finish.complete(()).void)
      _    <- semaphore.permit.use(_ => IO.unit).timeout(2.seconds)
      next <- admission.run(IO.pure(Response[IO](Status.Ok)))
    } yield (during._1, during._2, next.status)).unsafeRunSync()
    statuses shouldBe (Status.GatewayTimeout, Status.ServiceUnavailable, Status.Ok)
  }

  def post(uri: String, payload: String, api: RankApi = service): Either[Throwable, RankResponse] = {
    val request = Request[IO](
      method = Method.POST,
      uri = Uri.unsafeFromString(uri),
      entity = Entity.strict(ByteVector(payload.getBytes))
    )
    val response = api.routes.apply(request).value.unsafeRunSync()
    response.map(r => new String(r.entity.body.compile.toList.unsafeRunSync().toArray)) match {
      case None       => Left(new Exception("empty response"))
      case Some(json) => decode[RankResponse](json)
    }
  }

}
