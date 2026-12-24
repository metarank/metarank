package ai.metarank.api.routes

import ai.metarank.api.JsonChunk
import ai.metarank.config.ApiConfig.RankConfig
import ai.metarank.api.routes.RankApi.RankResponse.{ItemScoreValues, StateValues}
import ai.metarank.model.Event.RankingEvent
import ai.metarank.model.Field
import ai.metarank.ml.Ranker
import ai.metarank.util.Logging
import cats.effect.*
import cats.effect.std.Semaphore
import scala.concurrent.duration.FiniteDuration
import io.circe.parser.*
import org.http4s.*
import org.http4s.dsl.io.*
import org.http4s.headers.`Content-Type`
import ai.metarank.model.Identifier.*
import ai.metarank.model.ScopeType.{GlobalScopeType, ItemScopeType, SessionScopeType, UserScopeType}
import ai.metarank.model.{FeatureValue, MValue}
import ai.metarank.util.analytics.Metrics
import io.circe.Codec
import io.circe.generic.semiauto.deriveCodec

case class RankApi(ranker: Ranker, admission: Option[RankApi.Admission] = None) extends Logging {
  import RankApi.*
  import ai.metarank.model.Event.EventCodecs.given

  val routes = HttpRoutes.of[IO] { case post @ POST -> Root / "rank" / model :? ExplainParamDecoder(explain) =>
    val rank = for {
      start       <- IO(Metrics.requestLatency.labelValues(model).startTimer())
      requestJson <- post.as[String]
      request     <- IO.fromEither(decode[RankingEvent](requestJson))
      _           <- IO { logRequest(model, request) }
      response    <- ranker.rerank(request, model, explain.getOrElse(false), silent = false)
      _           <- IO(start.observeDuration())
    } yield {
      Response[IO](
        Status.Ok,
        headers = Headers(`Content-Type`(MediaType.application.json)),
        entity = Entity.strict(JsonChunk(response))
      )
    }
    IO(Metrics.requests.labelValues(model).inc()) *> admission.fold(rank)(_.run(rank))
  }

  private def logRequest(model: String, r: RankingEvent): Unit = if (logger.isDebugEnabled) {
    val items = r.items.map(_.id.value).toList.mkString("[", ",", "]")
    logger.debug(
      s"request: /rank/$model user=${r.user.getOrElse("")} session=${r.session.map(_.value)} items=$items fields=${Field
          .toString(r.fields)}"
    )
  }

}

object RankApi {
  def create(ranker: Ranker, config: Option[RankConfig]): IO[RankApi] = config match {
    case Some(value) =>
      Semaphore[IO](value.maxConcurrent.toLong).map(s => RankApi(ranker, Some(Admission(s, value.timeout))))
    case None => IO.pure(RankApi(ranker))
  }

  final class Admission(semaphore: Semaphore[IO], timeout: FiniteDuration) {
    def run(rank: IO[Response[IO]]): IO[Response[IO]] = {
      val work = Resource.make(semaphore.tryAcquire)(acquired => IO.whenA(acquired)(semaphore.release)).use {
        case true  => rank
        case false => IO(Metrics.rankRejections.labelValues("concurrency").inc()) *> ServiceUnavailable()
      }
      IO.uncancelable { poll =>
        work.start.flatMap { worker =>
          // The worker retains its slot until cancellation completes, even after the response times out.
          val cancel   = worker.cancel.start.void
          val timedOut = cancel *> IO(Metrics.rankRejections.labelValues("timeout").inc()) *> GatewayTimeout()
          poll(worker.joinWithNever.timeoutTo(timeout, timedOut)).onCancel(cancel)
        }
      }
    }
  }

  object ExplainParamDecoder         extends OptionalQueryParamDecoderMatcher[Boolean]("explain")
  case class ModelError(msg: String) extends Exception(msg)

  case class RankResponse(state: Option[StateValues], items: List[ItemScoreValues], took: Long)

  object RankResponse {
    case class StateValues(
        session: List[FeatureValue],
        user: List[FeatureValue],
        global: List[FeatureValue],
        item: List[FeatureValue]
    )

    object StateValues {
      def apply(values: List[FeatureValue]) = {
        new StateValues(
          session = values.filter(_.key.scope.getType == SessionScopeType),
          user = values.filter(_.key.scope.getType == UserScopeType),
          global = values.filter(_.key.scope.getType == GlobalScopeType),
          item = values.filter(_.key.scope.getType == ItemScopeType)
        )
      }
    }

    case class ItemScoreValues(item: ItemId, score: Double, features: Option[List[MValue]])

    given itemScoreCodec: Codec[ItemScoreValues] = deriveCodec
    given stateValuesCodec: Codec[StateValues]   = deriveCodec
    given rankResponseCodec: Codec[RankResponse] = deriveCodec
  }

}
