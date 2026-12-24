package ai.metarank.fstore.redis

import ai.metarank.fstore.Persistence.KVStore
import ai.metarank.fstore.codec.{KCodec, VCodec}
import ai.metarank.fstore.redis.client.RedisClient
import ai.metarank.fstore.transfer.StateSink
import ai.metarank.fstore.transfer.StateSink.TransferResult
import ai.metarank.model.{FeatureValue, Key}
import ai.metarank.util.Logging
import ai.metarank.util.analytics.Metrics
import cats.effect.IO
import cats.implicits.*
import scala.concurrent.duration.*
import java.nio.charset.StandardCharsets.UTF_8

case class RedisKVStore[K, V](client: RedisClient, prefix: String, valueTTL: V => FiniteDuration)(implicit
    kc: KCodec[K],
    vc: VCodec[V]
) extends KVStore[K, V]
    with Logging {

  override def get(keys: List[K]): IO[Map[K, V]] = read(keys, None)

  override def getForRanking(keys: List[K], batch: String): IO[Map[K, V]] = read(keys, Some(batch))

  protected def read(keys: List[K], batch: Option[String]): IO[Map[K, V]] = {
    for {
      encoded  <- IO(keys.map(k => kc.encode(prefix, k)))
      response <- fetch(encoded, batch)
      decoded <- Metrics.timeRankRedis(batch, "decode")(
        IO.defer(response.toList.traverse { case (k, v) => decodeTuple(k, v) }.map(_.toMap))
      )
      _ <- IO.whenA(logger.isDebugEnabled)(IO(logger.debug(s"requested ${keys.size} keys: records=${decoded.size}")))
    } yield decoded
  }

  protected def fetch(encoded: List[String], batch: Option[String]): IO[Map[String, Array[Byte]]] =
    for {
      _ <- IO {
        batch.foreach { label =>
          Metrics.rankFeatureKeys.labelValues(label, "redis").inc(encoded.size.toDouble)
          val bytes = encoded.iterator.map { key =>
            if (key.chars().allMatch(_ < 128)) key.length.toLong else key.getBytes(UTF_8).length.toLong
          }.sum
          Metrics.rankRedisPayload.labelValues(label, "request").inc(bytes.toDouble)
        }
      }
      response <- client.mget(encoded, batch)
      _ <- IO(batch.foreach { label =>
        Metrics.rankRedisPayload
          .labelValues(label, "response")
          .inc(response.valuesIterator.map(_.length.toLong).sum.toDouble)
      })
    } yield response

  def decodeTuple(key: String, value: Array[Byte]): IO[(K, V)] = for {
    decodedKey   <- IO.fromEither(kc.decode(key))
    decodedValue <- IO.fromEither(vc.decode(value))
  } yield {
    decodedKey -> decodedValue
  }

  override def put(values: Map[K, V]): IO[Unit] = for {
    _ <- client.mset(values.map { case (k, v) => kc.encode(prefix, k) -> vc.encode(v) })
    _ <- values.toList.traverse(kv =>
      for {
        encoded <- IO(kc.encode(prefix, kv._1))
        _       <- client.expire(encoded, valueTTL(kv._2))
      } yield {}
    )

  } yield {}
}

object RedisKVStore {
  given valueSink: StateSink[FeatureValue, RedisKVStore[Key, FeatureValue]] =
    new StateSink[FeatureValue, RedisKVStore[Key, FeatureValue]] {
      override def sink(f: RedisKVStore[Key, FeatureValue], state: fs2.Stream[IO, FeatureValue]): IO[TransferResult] =
        state
          .groupWithin(128, 1.second)
          .evalMap(fvs => f.put(fvs.toList.map(fv => fv.key -> fv).toMap).map(_ => fvs.size))
          .compile
          .fold(0)(_ + _)
          .map(TransferResult.apply)

    }
}
