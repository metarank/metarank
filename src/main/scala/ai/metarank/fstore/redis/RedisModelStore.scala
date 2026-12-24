package ai.metarank.fstore.redis

import ai.metarank.config.ModelConfig
import ai.metarank.fstore.Persistence.{ModelName, ModelSource}
import ai.metarank.fstore.codec.{KCodec, VCodec}
import ai.metarank.fstore.redis.client.RedisClient
import ai.metarank.ml.{Context, Model, Predictor}
import ai.metarank.util.Logging
import cats.effect.IO
import scala.concurrent.duration.*

case class RedisModelStore(client: RedisClient, prefix: String)(using kc: KCodec[ModelName], vc: VCodec[Array[Byte]])
    extends ModelSource
    with Logging {
  override def save(value: Model[?]): IO[Unit] = for {
    bytesOption <- IO(value.save())
    _           <- info(s"serialized model ${value.name}, size=${bytesOption.map(_.length)}")
    _ <- bytesOption match {
      case None        => IO.unit
      case Some(bytes) => client.set(kc.encode(prefix, ModelName(value.name)), vc.encode(bytes), 9999.days)
    }
  } yield {}

  override def load[C <: ModelConfig, T <: Context, M <: Model[T]](
      key: ModelName,
      pred: Predictor[C, T, M]
  ): IO[Option[M]] = for {
    bytesOption <- client.get(kc.encode(prefix, key))
    model <- bytesOption match {
      case None =>
        pred.load(None).map(Some.apply)
      case Some(bytes) =>
        vc.decode(bytes) match {
          case Left(err)           => IO.raiseError(err)
          case Right(decodedBytes) => pred.load(Some(decodedBytes)).map(Some.apply)
        }
    }
  } yield {
    model
  }
}
