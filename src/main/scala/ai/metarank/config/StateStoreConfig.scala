package ai.metarank.config

import ai.metarank.config.StateStoreConfig.FileStateConfig.FileBackend
import ai.metarank.config.StateStoreConfig.RedisStateConfig.{CacheConfig, DBConfig, PipelineConfig}
import ai.metarank.fstore.codec.StoreFormat
import ai.metarank.fstore.codec.StoreFormat.BinaryStoreFormat
import ai.metarank.util.Logging
import io.circe.{Decoder, DecodingFailure}
import io.lettuce.core.SslVerifyMode

import java.io.File
import scala.concurrent.duration.*
import scala.util.{Failure, Success}

sealed trait StateStoreConfig

object StateStoreConfig extends Logging {
  import io.circe.generic.semiauto.*

  case class RedisStateConfig(
      host: Hostname,
      port: Port,
      db: DBConfig = DBConfig(),
      cache: CacheConfig = CacheConfig(),
      pipeline: PipelineConfig = PipelineConfig(),
      format: StoreFormat = BinaryStoreFormat,
      auth: Option[RedisCredentials] = None,
      tls: Option[RedisTLS] = None,
      timeout: RedisTimeouts = RedisTimeouts(),
      rankReadHost: Option[Hostname] = None
  ) extends StateStoreConfig

  object RedisStateConfig {
    import ai.metarank.util.DurationJson.given
    case class DBConfig(state: Int = 0, values: Int = 1, rankings: Int = 2, models: Int = 3)
    given dbDecoder: Decoder[DBConfig] = deriveDecoder[DBConfig]

    case class PipelineConfig(maxSize: Int = 128, flushPeriod: FiniteDuration = 1.second, enabled: Boolean = true)
    given pipelineConfigDecoder: Decoder[PipelineConfig] = Decoder.instance(c =>
      for {
        enabled     <- c.downField("enabled").as[Option[Boolean]]
        maxSize     <- c.downField("maxSize").as[Option[Int]]
        flushPeriod <- c.downField("flushPeriod").as[Option[FiniteDuration]]
      } yield {
        PipelineConfig(
          enabled = enabled.getOrElse(true),
          maxSize = maxSize.getOrElse(PipelineConfig().maxSize),
          flushPeriod = flushPeriod.getOrElse(PipelineConfig().flushPeriod)
        )
      }
    )

    case class CacheConfig(maxSize: Int = 4096, ttl: FiniteDuration = 1.hour, clientTracking: Boolean = true)

    given cacheConfigDecoder: Decoder[CacheConfig] = Decoder.instance(c =>
      for {
        maxSize    <- c.downField("maxSize").as[Option[Int]]
        ttl        <- c.downField("ttl").as[Option[FiniteDuration]]
        invalidate <- c.downField("clientTracking").as[Option[Boolean]]
      } yield {
        CacheConfig(
          maxSize = maxSize.getOrElse(CacheConfig().maxSize),
          ttl = ttl.getOrElse(CacheConfig().ttl),
          clientTracking = invalidate.getOrElse(true)
        )
      }
    )
  }

  case class RedisCredentials(user: Option[String] = None, password: String)
  given redisCredentialsDecoder: Decoder[RedisCredentials] = deriveDecoder[RedisCredentials]

  import ai.metarank.util.DurationJson.given
  case class RedisTimeouts(
      socket: FiniteDuration = 1.second,
      connect: FiniteDuration = 1.second,
      command: FiniteDuration = 1.second
  )
  given timeoutDecoder: Decoder[RedisTimeouts] = Decoder.instance(c => {
    val default = RedisTimeouts()
    for {
      socket  <- c.downField("socket").as[Option[FiniteDuration]].map(_.getOrElse(default.socket))
      connect <- c.downField("connect").as[Option[FiniteDuration]].map(_.getOrElse(default.connect))
      command <- c.downField("command").as[Option[FiniteDuration]].map(_.getOrElse(default.command))
    } yield {
      RedisTimeouts(socket, connect, command)
    }
  })

  case class RedisTLS(enabled: Boolean, ca: Option[File] = None, verify: SslVerifyMode = SslVerifyMode.FULL)
  given fileDecoder: Decoder[File] = Decoder.decodeString.emapTry(path => {
    val file = new File(path)
    if (file.exists()) Success(file) else Failure(new Exception(s"path $path does not exist"))
  })
  given redisTLSDecoder: Decoder[RedisTLS] = Decoder.instance(c =>
    for {
      ca     <- c.downField("ca").as[Option[File]]
      verify <- c.downField("verify").as[Option[String]]
      verifyMode <- verify match {
        case None         => Right(SslVerifyMode.FULL)
        case Some("off")  => Right(SslVerifyMode.NONE)
        case Some("ca")   => Right(SslVerifyMode.CA)
        case Some("full") => Right(SslVerifyMode.FULL)
        case Some(other)  => Left(DecodingFailure(s"verify mode '$other' is not supported", c.history))
      }
      enabled <- c.downField("enabled").as[Option[Boolean]]
    } yield {
      RedisTLS(enabled.getOrElse(false), ca, verifyMode)
    }
  )

  case class MemoryStateConfig() extends StateStoreConfig
  case class FileStateConfig(
      path: String,
      format: StoreFormat = BinaryStoreFormat,
      backend: FileBackend = MapDBBackend()
  ) extends StateStoreConfig
  object FileStateConfig {
    sealed trait FileBackend
    case class RocksDBBackend(lruCacheSize: Long = 1024 * 1024 * 1024L, blockSize: Int = 8 * 1024) extends FileBackend
    case class MapDBBackend(mmap: Boolean = true, maxNodeSize: Int = 16)                           extends FileBackend

    given fileBackendDecoder: Decoder[FileBackend] = Decoder.instance(c =>
      c.as[String] match {
        case Right("mapdb")   => Right(MapDBBackend())
        case Right("rocksdb") => Right(RocksDBBackend())
        case Right(other)     => Left(DecodingFailure(s"backend type $other not supported", c.history))
        case Left(_) =>
          c.downField("type").as[String] match {
            case Right("mapdb")   => mapDBBackendDecoder.tryDecode(c)
            case Right("rocksdb") => rocksDbBackendDecoder.tryDecode(c)
            case Right(other)     => Left(DecodingFailure(s"backend type $other not supported", c.history))
            case Left(err)        => Left(err)
          }
      }
    )

    given rocksDbBackendDecoder: Decoder[RocksDBBackend] = Decoder.instance(c =>
      for {
        lruCacheSize <- c.downField("lruCacheSize").as[Option[Long]].map(_.getOrElse(1024 * 1024 * 1024L))
        blockSize    <- c.downField("blockSize").as[Option[Int]].map(_.getOrElse(8 * 1024))
      } yield {
        RocksDBBackend(lruCacheSize, blockSize)
      }
    )

    given mapDBBackendDecoder: Decoder[MapDBBackend] = Decoder.instance(c =>
      for {
        mmap        <- c.downField("mmap").as[Option[Boolean]].map(_.getOrElse(true))
        maxNodeSize <- c.downField("maxNodeSize").as[Option[Int]].map(_.getOrElse(16))
      } yield {
        MapDBBackend(mmap, maxNodeSize)
      }
    )

    given fileStateDecoder: Decoder[FileStateConfig] = Decoder.instance(c =>
      for {
        path   <- c.downField("path").as[String]
        format <- c.downField("format").as[Option[StoreFormat]].map(_.getOrElse(BinaryStoreFormat))
        back   <- c.downField("backend").as[Option[FileBackend]].map(_.getOrElse(RocksDBBackend()))
      } yield {
        FileStateConfig(path, format, back)
      }
    )
  }

  given redisConfigDecoder: Decoder[RedisStateConfig] = Decoder.instance(c =>
    for {
      host         <- c.downField("host").as[Hostname]
      port         <- c.downField("port").as[Port]
      db           <- c.downField("db").as[Option[DBConfig]]
      cache        <- c.downField("cache").as[Option[CacheConfig]]
      pipe         <- c.downField("pipeline").as[Option[PipelineConfig]]
      format       <- c.downField("format").as[Option[StoreFormat]]
      auth         <- c.downField("auth").as[Option[RedisCredentials]]
      tls          <- c.downField("tls").as[Option[RedisTLS]]
      timeout      <- c.downField("timeout").as[Option[RedisTimeouts]]
      rankReadHost <- c.downField("rankReadHost").as[Option[Hostname]]
    } yield {
      RedisStateConfig(
        host = host,
        port = port,
        db = db.getOrElse(DBConfig()),
        cache = cache.getOrElse(CacheConfig()),
        pipeline = pipe.getOrElse(PipelineConfig()),
        format = format.getOrElse(BinaryStoreFormat),
        auth = auth,
        tls = tls,
        timeout = timeout.getOrElse(RedisTimeouts()),
        rankReadHost = rankReadHost
      )
    }
  )

  given memConfigDecoder: Decoder[MemoryStateConfig] = Decoder.instance(c => Right(MemoryStateConfig()))

  given stateStoreConfigDecoder: Decoder[StateStoreConfig] = Decoder.instance(c =>
    c.downField("type").as[String].flatMap {
      case "redis"  => redisConfigDecoder(c)
      case "memory" => memConfigDecoder(c)
      case "file"   => FileStateConfig.fileStateDecoder(c)
      case other    => Left(DecodingFailure(s"state store type '$other' is not supported", c.history))
    }
  )
}
