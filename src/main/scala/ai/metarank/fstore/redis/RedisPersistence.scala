package ai.metarank.fstore.redis

import ai.metarank.config.Hostname
import ai.metarank.config.StateStoreConfig.{RedisCredentials, RedisTLS, RedisTimeouts}
import ai.metarank.config.StateStoreConfig.RedisStateConfig.{CacheConfig, DBConfig, PipelineConfig}
import ai.metarank.fstore.Persistence
import ai.metarank.fstore.Persistence.{KVStore, ModelName}
import ai.metarank.fstore.cache.CachedModelStore
import ai.metarank.fstore.codec.StoreFormat
import ai.metarank.fstore.redis.client.RedisClient
import ai.metarank.model.{FeatureKey, FeatureValue, Key, Schema}
import ai.metarank.util.Logging
import cats.effect.IO
import cats.effect.kernel.Resource
import cats.syntax.traverse.*
import com.github.blemale.scaffeine.Scaffeine
import io.lettuce.core.TrackingArgs
import io.lettuce.core.api.push.{PushListener, PushMessage}

import java.nio.ByteBuffer
import java.util
import scala.jdk.CollectionConverters.*

case class RedisPersistence(
    schema: Schema,
    stateClient: RedisClient,
    modelClient: RedisClient,
    valuesClient: RedisClient,
//    rankingsClient: RedisClient,
    cache: CacheConfig,
    format: StoreFormat,
    rankReaders: Option[RedisRankReaders] = None
) extends Persistence
    with Logging {
  import RedisPersistence.*

  stateClient.readerConn.addListener(new PushListener {
    override def onPushMessage(message: PushMessage): Unit = if (message.getType == "invalidate") {
      val content = message.getContent()
      if (content.size() >= 2) {
        val payloads = content.get(1).asInstanceOf[util.ArrayList[ByteBuffer]]
        if ((payloads != null) && !payloads.isEmpty) {
          payloads.asScala.foreach(bytes => {
            val keyRaw    = new String(bytes.array())
            val keyString = keyRaw.substring(2)
            val keyType   = keyRaw.substring(0, 1)
            invalidate(keyType, keyString)
            // logger.debug(s"cache invalidation message: key=$keyString type=$keyType")
          })
        } else {
          // logger.debug("empty invalidation message")
        }
      }

    }

    def invalidate(keyType: String, keyString: String) = keyType match {
      case Prefix.STATE  => Key.fromString(keyString).foreach(stateCache.invalidate)
      case Prefix.VALUES => // no caching
      case Prefix.MODELS => models.invalidate(ModelName(keyString))
      case Prefix.CT     => // no caching
      case _             => logger.warn(s"cannot handle invalidation of key=${keyString}")
    }

  })

  lazy val stateCache = Scaffeine()
    .ticker(ticker)
    .maximumSize(cache.maxSize)
    .softValues()
    .expireAfterAccess(cache.ttl)
    .build[Key, AnyRef]()

  override lazy val lists: Map[FeatureKey, RedisBoundedListFeature] = schema.lists.map { case (name, conf) =>
    name -> RedisBoundedListFeature(conf, stateClient, Prefix.STATE, format)
  }

  override lazy val counters: Map[FeatureKey, RedisCounterFeature] = schema.counters.map { case (name, conf) =>
    name -> RedisCounterFeature(conf, stateClient, Prefix.STATE, format)
  }
  override lazy val periodicCounters: Map[FeatureKey, RedisPeriodicCounterFeature] =
    schema.periodicCounters.map { case (name, conf) =>
      name -> RedisPeriodicCounterFeature(conf, stateClient, Prefix.STATE, format)
    }

  override lazy val freqs: Map[FeatureKey, RedisFreqEstimatorFeature] = schema.freqs.map { case (name, conf) =>
    name -> RedisFreqEstimatorFeature(conf, stateClient, Prefix.STATE, format)
  }

  override lazy val scalars: Map[FeatureKey, RedisScalarFeature] = schema.scalars.map { case (name, conf) =>
    name -> RedisScalarFeature(conf, stateClient, Prefix.STATE, format)
  }
  override lazy val stats: Map[FeatureKey, RedisStatsEstimatorFeature] = schema.stats.map { case (name, conf) =>
    name -> RedisStatsEstimatorFeature(conf, stateClient, Prefix.STATE, format)
  }

  override lazy val maps: Map[FeatureKey, RedisMapFeature] = schema.maps.map { case (name, conf) =>
    name -> RedisMapFeature(conf, stateClient, Prefix.STATE, format)
  }

  override lazy val models: CachedModelStore =
    CachedModelStore(RedisModelStore(modelClient, Prefix.MODELS)(using format.modelName, format.model))

  override lazy val values: RedisKVStore[Key, FeatureValue] = new RedisFeatureValues(valuesClient, format, schema)

  override def withRankingValues[A](read: KVStore[Key, FeatureValue] => IO[A]): IO[A] =
    rankReaders.fold(super.withRankingValues(read))(_.read(values)(read))

//  override lazy val cts: Persistence.ClickthroughStore = RedisClickthroughStore(rankingsClient, Prefix.CT, format)

  override def healthcheck(): IO[Unit] =
    stateClient.ping().void

  override def sync: IO[Unit] = for {
    start <- IO(System.currentTimeMillis())
    _     <- stateClient.doFlush { stateClient.writer.ping().toCompletableFuture }
    _     <- valuesClient.doFlush { valuesClient.writer.ping().toCompletableFuture }
    _     <- modelClient.doFlush { modelClient.writer.ping().toCompletableFuture }
  } yield {
    logger.info(s"redis pipeline flushed, took ${System.currentTimeMillis() - start}ms")
  }

  // flushes only the state pipeline: values and models are not read on the write-read boundary
  override def syncState: IO[Unit] =
    stateClient.doFlush { stateClient.writer.ping().toCompletableFuture }
}

object RedisPersistence extends Logging {
  object Prefix {
    val STATE  = "s"
    val VALUES = "v"
    val MODELS = "m"
    val CT     = "c"
  }

  def create(
      schema: Schema,
      host: String,
      port: Int,
      db: DBConfig,
      cache: CacheConfig,
      pipeline: PipelineConfig,
      format: StoreFormat,
      auth: Option[RedisCredentials],
      tls: Option[RedisTLS],
      timeout: RedisTimeouts,
      rankReadHost: Option[Hostname] = None
  ): Resource[IO, RedisPersistence] = for {
    state  <- RedisClient.create(host, port, db.state, pipeline, auth, tls, timeout)
    models <- RedisClient.create(host, port, db.models, pipeline.copy(enabled = false, maxSize = 1), auth, tls, timeout)
    values <- RedisClient.create(host, port, db.values, pipeline, auth, tls, timeout)
    rankReaders <- rankReadHost.traverse { service =>
      RedisRankReaders.create(
        service.value,
        address =>
          RedisClient.createReadConnection(service.value, address, port, db.values, auth, tls, timeout).map { conn =>
            val reader = values.copy(reader = conn.async(), readerConn = conn)
            new RedisFeatureValues(reader, format, schema)
          }
      )
    }
    _ <- Resource.eval(IO.whenA(cache.maxSize == 0)(info("Client-side caching disabled")))
    _ <- Resource.eval(
      IO.whenA((cache.maxSize > 0) && !cache.clientTracking)(
        warn("Client-side caching enabled - CLIENT TRACKING disabled")
      )
    )
    _ <- Resource.liftK(
      IO.whenA((cache.maxSize > 0) && cache.clientTracking)(
        IO.fromCompletableFuture(
          IO(
            state.reader
              .clientTracking(
                TrackingArgs.Builder
                  .enabled()
                  .bcast()
                  .noloop()
                  .prefixes(Prefix.STATE, Prefix.VALUES, Prefix.MODELS, Prefix.CT)
              )
              .toCompletableFuture
          )
        ).onError(err =>
          error(
            s"""
               |
               |*********************************
               |Error: ${err}
               |Got NOPERM error while sending CLIENT TRACKING redis command. This is a known issue
               | with GCP Memorystore Redis, which does not support client-side caching. As an option
               | you can disable caching (store.cache.maxSize=0 - can cause slower ingestion) or disable
               | client-side cache invalidation (store.cache.invalidate=false - can cause cache consistency issues)
               | ********************************
               | """.stripMargin
          )
        ).void
      )
    )
    persistence <- Resource.make(
      IO(RedisPersistence(schema, state, models, values, cache, format, rankReaders))
    )(store => IO(store.models.invalidateAll()))
  } yield persistence

}
