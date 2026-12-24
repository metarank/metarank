package ai.metarank.ml

import ai.metarank.FeatureMapping
import ai.metarank.api.routes.RankApi.RankResponse.ItemScoreValues
import ai.metarank.api.routes.RankApi.{ModelError, RankResponse}
import ai.metarank.config.ModelConfig
import ai.metarank.fstore.Persistence
import ai.metarank.fstore.Persistence.ModelName
import ai.metarank.ml.Model.RecommendModel
import ai.metarank.ml.Predictor.{RankPredictor, RecommendPredictor}
import ai.metarank.ml.recommend.RecommendRequest
import ai.metarank.util.Logging
import cats.effect.{IO, Resource}

case class Recommender(mapping: FeatureMapping, store: Persistence) extends Logging {
  def recommend(request: RecommendRequest, modelName: String): IO[RankResponse] = for {
    start <- IO(System.currentTimeMillis())
    predictor <- mapping.models.get(modelName) match {
      case Some(existing: RecommendPredictor[?, ?]) => IO.pure(existing)
      case Some(_: RankPredictor[?, ?]) =>
        val otherRecommenderModels = mapping.models.values.collect { case predictor: RecommendPredictor[?, ?] =>
          predictor.name
        }
        IO.raiseError(
          ModelError(
            s"""Received a 'recommend' request for a model $modelName, which is a ranking (not a recommender model).
               |Have you tried other recommender models like $otherRecommenderModels?""".stripMargin
          )
        )
      case None => IO.raiseError(ModelError(s"model $modelName is not configured"))
    }

    scores <- loadModel(predictor, modelName).use(_.predict(request))
    total  <- IO(System.currentTimeMillis() - start)
    _      <- info(s"response: items=${scores.items.toList.map(_.item.value)} total=${total}ms")
  } yield {
    RankResponse(
      state = None,
      items = scores.items.toList.sortBy(-_.score).map(is => ItemScoreValues(is.item, is.score, features = None)),
      took = total
    )
  }

  private def loadModel(
      pred: RecommendPredictor[? <: ModelConfig, ? <: RecommendModel],
      name: String
  ): Resource[IO, RecommendModel] =
    store.models.get(ModelName(name), pred).flatMap {
      case Some(s) => Resource.pure(s)
      case None    => Resource.eval(IO.raiseError(ModelError(s"model scorer $name is not yet trained")))
    }
}
