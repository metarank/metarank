package ai.metarank.fstore.file

import ai.metarank.config.ModelConfig
import ai.metarank.fstore.Persistence
import ai.metarank.fstore.Persistence.ModelSource
import ai.metarank.fstore.file.client.HashDB
import ai.metarank.ml.{Context, Model, Predictor}
import cats.effect.IO

case class FileModelStore(db: HashDB[Array[Byte]]) extends ModelSource {
  override def save(value: Model[?]): IO[Unit] = IO {
    value.save().foreach(bytes => db.put(value.name, bytes))
  }

  override def load[C <: ModelConfig, T <: Context, M <: Model[T]](
      key: Persistence.ModelName,
      pred: Predictor[C, T, M]
  ): IO[Option[M]] = {
    IO.defer(pred.load(db.get(key.name))).map(Option.apply)
  }
}
