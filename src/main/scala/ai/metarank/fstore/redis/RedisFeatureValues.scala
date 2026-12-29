package ai.metarank.fstore.redis

import ai.metarank.fstore.codec.StoreFormat
import ai.metarank.fstore.redis.client.RedisClient
import ai.metarank.model.{FeatureKey, FeatureValue, Key, Schema, Scope, Timestamp}
import ai.metarank.model.FeatureValue.ScalarValue
import ai.metarank.model.Key.FeatureName
import ai.metarank.model.ScopeType.ItemScopeType
import ai.metarank.util.analytics.Metrics
import cats.effect.IO
import com.github.luben.zstd.{Zstd, ZstdDecompressCtx}
import io.lettuce.core.SetArgs
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.async.RedisAsyncCommands

import java.io.{ByteArrayOutputStream, DataOutputStream}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.CompletableFuture
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

private[redis] final class RedisFeatureValues(
    redis: RedisClient,
    format: StoreFormat,
    schema: Schema
) extends RedisKVStore[Key, FeatureValue](redis, RedisPersistence.Prefix.VALUES, _.expire)(using
      format.key,
      format.featureValue
    ) {
  private val fields = schema.scalars.keys.collect { case FeatureKey(ItemScopeType, name) => name }.toSet

  private def packed(key: Key): Boolean       = key.scope.getType == ItemScopeType && fields.contains(key.feature)
  private def itemKey(scope: Scope): String   = s"vi1/${scope.asString}"
  private def standaloneKey(key: Key): String = format.key.encode(prefix, key)

  override protected def read(keys: List[Key], batch: Option[String]): IO[Map[Key, FeatureValue]] = IO.defer {
    val (items, other) = keys.partition(packed)
    if (items.isEmpty) super.read(other, batch)
    else {
      val groups  = items.groupBy(_.scope)
      val encoded = groups.keysIterator.map(itemKey).toList ::: other.map(standaloneKey)
      for {
        raw <- fetch(encoded, batch)
        values <- Metrics.timeRankRedis(batch, "decode")(IO {
          val now    = System.currentTimeMillis()
          val result = Map.newBuilder[Key, FeatureValue]
          other.foreach { key =>
            raw
              .get(standaloneKey(key))
              .foreach(bytes => result += key -> format.featureValue.decode(bytes).fold(throw _, identity))
          }
          Using.resource(new RedisFeatureValues.Decoder) { decoder =>
            groups.foreach { case (scope, requested) =>
              raw.get(itemKey(scope)).foreach { bytes =>
                foreachField(decoder.unpack(bytes), now) { (name, _, body) =>
                  requested.find(_.feature == name).foreach { key =>
                    val ts   = Timestamp(body.getLong())
                    val ttl  = body.getLong().millis
                    val data = new Array[Byte](body.remaining())
                    body.get(data)
                    result += key -> ScalarValue(key, ts, format.scalar.decode(data).fold(throw _, identity), ttl)
                  }
                }
              }
            }
          }
          result.result()
        })
      } yield values
    }
  }

  // vi1 frames: name length, body length, expiration in ms, UTF-8 name, timestamp, TTL, encoded scalar.
  private def foreachField(bytes: Array[Byte], now: Long)(visit: (FeatureName, Long, ByteBuffer) => Unit): Unit = {
    val in = ByteBuffer.wrap(bytes)
    while (in.hasRemaining) {
      val nameSize = in.getInt()
      val size     = in.getInt()
      val deadline = in.getLong()
      require(
        nameSize >= 0 && nameSize <= in.remaining() && size >= 16 && size <= in.remaining() - nameSize,
        "Invalid packed item field"
      )
      val start = in.position() + nameSize
      if (deadline > now) {
        val name = FeatureName(new String(bytes, in.position(), nameSize, UTF_8))
        visit(name, deadline, in.slice(start, size))
      }
      in.position(start + size)
    }
  }

  private type Fields = Map[FeatureName, ScalarValue]

  private def write(
      redis: RedisAsyncCommands[String, Array[Byte]],
      key: String,
      updates: Fields,
      previous: Option[Array[Byte]]
  ): CompletableFuture[?] = {
    val now    = System.currentTimeMillis()
    val bytes  = new ByteArrayOutputStream()
    val out    = new DataOutputStream(bytes)
    var latest = now
    def header(name: FeatureName, size: Int, deadline: Long): Unit = {
      val key = name.value.getBytes(UTF_8)
      out.writeInt(key.length)
      out.writeInt(size)
      out.writeLong(deadline)
      out.write(key)
      latest = math.max(latest, deadline)
    }
    updates.foreach { case (name, value) =>
      if (value.expire.toSeconds > 0) {
        val data = format.scalar.encode(value.value)
        header(name, 16 + data.length, now + value.expire.toSeconds * 1000)
        out.writeLong(value.ts.ts)
        out.writeLong(value.expire.toMillis)
        out.write(data)
      }
    }
    previous.foreach { old =>
      val unpacked = Using.resource(new RedisFeatureValues.Decoder)(_.unpack(old))
      foreachField(unpacked, now) { (name, deadline, body) =>
        if (!updates.contains(name)) {
          header(name, body.remaining(), deadline)
          out.write(unpacked, body.arrayOffset(), body.remaining())
        }
      }
    }
    if (latest > now) {
      val raw     = bytes.toByteArray
      val payload = RedisFeatureValues.compress(raw)
      redis.set(key, payload, SetArgs.Builder.px(latest - now)).toCompletableFuture
    } else redis.del(key).toCompletableFuture
  }

  override def put(values: Map[Key, FeatureValue]): IO[Unit] = IO.defer {
    val (items, other) = values.partition(kv => packed(kv._1))
    val grouped = items.groupBy(_._1.scope).map { case (scope, updates) =>
      itemKey(scope) -> updates.map {
        case (key, value: ScalarValue) => key.feature -> value
        case (key, _)                  => throw new IllegalArgumentException(s"Expected scalar for $key")
      }
    }
    val (complete, partial) = grouped.partition(_._2.size == fields.size)
    super.put(other) *> IO.whenA(complete.nonEmpty) {
      IO {
        val writes = complete.iterator.map { case (key, updates) =>
          write(client.writer, key, updates, None)
        }.toList
        CompletableFuture.allOf(writes*)
      }.flatMap(done => client.doFlush(() => done))
    } *> IO.whenA(partial.nonEmpty)(IO.blocking(mergePartial(partial)))
  }

  // WATCH/MULTI state is connection-local. Never run transactions on a shared reader or pipelined writer.
  // Lettuce closes this connection on client shutdown. Drop it on failure to discard any pending transaction.
  private var transaction: Option[StatefulRedisConnection[String, Array[Byte]]] = None

  private def mergePartial(partial: Map[String, Fields]): Unit = synchronized {
    val conn = transaction.filter(_.isOpen).getOrElse {
      transaction.foreach(_.close())
      val connection = client.openTransactionConnection()
      transaction = Some(connection)
      connection
    }
    val redis = conn.sync()
    val keys  = partial.keys.toList
    try {
      var attempts  = 0
      var committed = false
      while (!committed && attempts < 5) {
        attempts += 1
        redis.watch(keys*)
        val current = redis.mget(keys*).asScala
        redis.multi()
        current.foreach { entry =>
          val key = entry.getKey
          write(conn.async(), key, partial(key), entry.optional().toScala)
        }
        val result = redis.exec()
        committed = !result.wasDiscarded()
        result.asScala.foreach {
          case error: Throwable => throw error
          case _                => ()
        }
      }
      if (!committed) throw new IllegalStateException("Concurrent updates prevented packed item write")
    } catch {
      case NonFatal(error) =>
        transaction = None
        conn.close()
        throw error
    }
  }
}

private object RedisFeatureValues {
  // The Zstd magic cannot be a legacy field-name length within Redis's 512 MiB string limit.
  private val ZstdMagic               = 0x28b52ffd
  private val MaxCompressedRecordSize = 4 * 1024 * 1024

  def compress(raw: Array[Byte]): Array[Byte] = {
    if (raw.length < 64 || raw.length > MaxCompressedRecordSize) raw
    else {
      val compressed = Zstd.compress(raw, 1)
      if (compressed.length < raw.length) compressed else raw
    }
  }

  final class Decoder extends AutoCloseable {
    private var context: ZstdDecompressCtx = null

    def unpack(bytes: Array[Byte]): Array[Byte] = {
      if (bytes.length >= 4 && ByteBuffer.wrap(bytes).getInt() == ZstdMagic) {
        val size = Zstd.getFrameContentSize(bytes)
        require(size > 0 && size <= MaxCompressedRecordSize, s"Invalid packed Zstd record size $size")
        if (context == null) context = new ZstdDecompressCtx()
        context.decompress(bytes, size.toInt)
      } else bytes
    }

    override def close(): Unit = if (context != null) context.close()
  }
}
