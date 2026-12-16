package ai.metarank.ml

import ai.metarank.config.ModelConfig
import ai.metarank.ml.Model.{RankModel, RecommendModel}
import ai.metarank.ml.rank.QueryRequest
import ai.metarank.ml.recommend.RecommendRequest
import ai.metarank.model.TrainValues
import cats.effect.IO

sealed trait Predictor[C <: ModelConfig, T <: Context, M <: Model[T]] {
  // What the predictor keeps from the train store between reading it and training on it
  type TrainData
  def config: C
  def name: String
  // Consumes the train data once. Several predictors can prepare from the same pass over the store.
  def prepare(data: fs2.Stream[IO, TrainValues]): IO[TrainData]
  def train(data: TrainData): IO[M]
  def load(bytes: Option[Array[Byte]]): IO[M]

  final def fit(data: fs2.Stream[IO, TrainValues]): IO[M] = prepare(data).flatMap(train)
}

object Predictor {
  trait RecommendPredictor[C <: ModelConfig, M <: RecommendModel] extends Predictor[C, RecommendRequest, M]
  trait RankPredictor[C <: ModelConfig, M <: RankModel]           extends Predictor[C, QueryRequest, M]

  case class EmptyDatasetException(msg: String) extends Exception(msg)
}
