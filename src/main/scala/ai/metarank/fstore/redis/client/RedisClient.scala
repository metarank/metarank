package ai.metarank.fstore.redis.client

import ai.metarank.config.StateStoreConfig.{RedisCredentials, RedisTLS, RedisTimeouts}
import ai.metarank.config.StateStoreConfig.RedisStateConfig.PipelineConfig
import ai.metarank.fstore.redis.client.RedisClient.ScanCursor
import ai.metarank.util.Logging
import ai.metarank.util.analytics.Metrics
import cats.effect.{IO, Ref}
import cats.effect.kernel.Resource
import io.lettuce.core
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.{
  ClientOptions,
  CredentialsProvider,
  RedisCommandTimeoutException,
  RedisConnectionException,
  RedisURI,
  ScanArgs,
  SetArgs,
  SocketOptions,
  SslOptions,
  SslVerifyMode,
  TimeoutOptions,
  RedisClient as LettuceClient,
  ScanCursor as LettuceCursor
}
import io.lettuce.core.api.async.RedisAsyncCommands
import io.lettuce.core.codec.{ByteArrayCodec, RedisCodec, StringCodec}
import io.lettuce.core.resource.{ClientResources, DefaultClientResources, SocketAddressResolver}

import java.io.FileInputStream
import java.net.{InetAddress, UnknownHostException}
import java.security.KeyStore
import java.security.cert.{CertificateFactory, X509Certificate}
import java.util.concurrent.CompletableFuture
import javax.naming.ldap.LdapName
import javax.net.ssl.{SSLHandshakeException, TrustManagerFactory}
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import scala.concurrent.duration.*

case class RedisClient(
    lettuce: LettuceClient,
    reader: RedisAsyncCommands[String, Array[Byte]],
    readerConn: StatefulRedisConnection[String, Array[Byte]],
    writer: RedisAsyncCommands[String, Array[Byte]],
    writerConn: StatefulRedisConnection[String, Array[Byte]],
    bufferSize: Ref[IO, Int],
    conf: PipelineConfig
) extends Logging {
  // reads
  def lrange(key: String, start: Int, end: Int): IO[List[Array[Byte]]] =
    IO.fromCompletableFuture(IO(reader.lrange(key, start, end).toCompletableFuture))
      .map(_.asScala.toList)

  def get(key: String): IO[Option[Array[Byte]]] =
    IO.fromCompletableFuture(IO(reader.get(key).toCompletableFuture)).map(Option.apply)

  def mget(keys: List[String], rankBatch: Option[String] = None): IO[Map[String, Array[Byte]]] = keys match {
    case Nil => IO.pure(Map.empty)
    case _ =>
      Metrics
        .timeRankRedis(rankBatch, "lettuce")(IO.fromCompletableFuture(IO(reader.mget(keys*).toCompletableFuture)))
        .map(_.asScala.toList.flatMap(kv => kv.optional().toScala.map(v => kv.getKey -> v)).toMap)
  }

  def hgetAll(key: String): IO[Map[String, Array[Byte]]] =
    IO.fromCompletableFuture(IO(reader.hgetall(key).toCompletableFuture)).map(_.asScala.toMap)

  def ping(): IO[String] =
    IO.fromCompletableFuture(IO(reader.ping().toCompletableFuture))

  def scan(cursor: String, count: Int, pattern: String): IO[ScanCursor] =
    IO.fromCompletableFuture(
      IO(reader.scan(LettuceCursor.of(cursor), ScanArgs.Builder.limit(count).`match`(pattern)).toCompletableFuture)
    ).map(sc => ScanCursor(sc.getKeys.asScala.toList, sc.getCursor))

  // writes

  // Lettuce snapshots options when opening a connection. A reconnect would lose WATCH
  // and could let a transaction commit a stale read on a different connection.
  private[redis] def openTransactionConnection(): StatefulRedisConnection[String, Array[Byte]] = lettuce.synchronized {
    val options = lettuce.getOptions
    try {
      lettuce.setOptions(options.mutate().autoReconnect(false).build())
      lettuce.connect(RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE))
    } finally lettuce.setOptions(options)
  }

  def mset(values: Map[String, Array[Byte]]): IO[Unit] = {
    if (values.nonEmpty) {
      IO(writer.mset(values.asJava).toCompletableFuture).flatMap(x => maybeFlush(() => x))
    } else {
      IO.unit
    }
  }

  def set(key: String, value: Array[Byte], ex: FiniteDuration): IO[Unit] = {
    val opts = SetArgs.Builder.ex(ex.toSeconds.toInt)
    IO(writer.set(key, value, opts).toCompletableFuture).flatMap(x => maybeFlush(() => x))
  }

  def hset(key: String, values: Map[String, Array[Byte]]): IO[Unit] =
    IO(writer.hset(key, values.asJava).toCompletableFuture).flatMap(x => maybeFlush(() => x))

  def hdel(key: String, keys: List[String]): IO[Unit] =
    IO(writer.hdel(key, keys*).toCompletableFuture).flatMap(x => maybeFlush(() => x))

  def hincrby(key: String, subkey: String, by: Int): IO[Unit] =
    IO(writer.hincrby(key, subkey, by).toCompletableFuture).flatMap(x => maybeFlush(() => x))

  def incrBy(key: String, by: Int): IO[Unit] =
    IO(writer.incrby(key, by).toCompletableFuture).flatMap(x => maybeFlush(() => x))

  def lpush(key: String, value: Array[Byte]): IO[Unit] =
    IO(writer.lpush(key, value).toCompletableFuture).flatMap(x => maybeFlush(() => x))

  def lpush(key: String, values: List[Array[Byte]]): IO[Unit] =
    IO(writer.lpush(key, values*).toCompletableFuture).flatMap(x => maybeFlush(() => x))

  def ltrim(key: String, start: Int, end: Int): IO[Unit] =
    IO(writer.ltrim(key, start, end).toCompletableFuture).flatMap(x => maybeFlush(() => x))

  def expire(key: String, expire: FiniteDuration): IO[Unit] =
    IO(writer.expire(key, expire.toSeconds.toInt).toCompletableFuture).flatMap(x => maybeFlush(() => x))

  def append(key: String, value: Array[Byte]): IO[Unit] =
    IO(writer.append(key, value).toCompletableFuture).flatMap(x => maybeFlush(() => x))

  def maybeFlush[T](lastWrite: () => CompletableFuture[T]): IO[Unit] =
    bufferSize.updateAndGet(_ + 1).flatMap {
      case cnt if cnt >= conf.maxSize =>
        IO.whenA(conf.enabled)(debug(s"overflow pipeline flush of $cnt writes")) *> doFlush(lastWrite)
      case _ => IO.unit
    }

  def doFlush[T](last: () => CompletableFuture[T]): IO[Unit] = {
    // the last command's response is awaited even with pipelining disabled: reads go over a separate connection and
    // can otherwise reach redis before a submitted-but-unacknowledged write
    for {
      _ <- bufferSize.set(0)
      _ <- IO
        .fromCompletableFuture(IO {
          if (conf.enabled) writerConn.flushCommands()
          last()
        })
        .void
    } yield {}

  }

  private def tick(): IO[Unit] = for {
    _ <- IO.sleep(conf.flushPeriod)
    _ <- bufferSize.getAndSet(0).flatMap {
      case 0 => IO.unit
      case cnt =>
        for {
          _ <- debug(s"scheduled pipeline flush of $cnt writes")
          _ <- IO { writerConn.flushCommands() }
        } yield {}
    }
    _ <- tick()
  } yield {}

}

object RedisClient extends Logging {
  case class ScanCursor(keys: List[String], cursor: String)

  private[redis] def createReadConnection(
      host: String,
      address: InetAddress,
      port: Int,
      db: Int,
      auth: Option[RedisCredentials],
      tls: Option[RedisTLS],
      timeout: RedisTimeouts
  ): Resource[IO, StatefulRedisConnection[String, Array[Byte]]] = for {
    resources <- Resource.make(IO {
      DefaultClientResources
        .builder()
        .socketAddressResolver(SocketAddressResolver.create(_ => Array(address)))
        .build()
    })(resources => IO.blocking(resources.shutdown().sync()).void)
    lettuce <- Resource.make(createLettuceClient(host, port, db, tls, auth, timeout, Some(resources)))(lettuce =>
      IO.fromCompletableFuture(IO(lettuce.shutdownAsync())).void
    )
    _ <- Resource.eval(
      IO(
        lettuce.setOptions(
          lettuce.getOptions
            .mutate()
            .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
            .build()
        )
      )
    )
    conn <- Resource.eval(IO.interruptible {
      lettuce.connect(RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE))
    })
  } yield conn
  def create(
      host: String,
      port: Int,
      db: Int,
      cache: PipelineConfig,
      auth: Option[RedisCredentials],
      tls: Option[RedisTLS],
      timeout: RedisTimeouts
  ): Resource[IO, RedisClient] = {
    Resource
      .make(for {
        buffer <- Ref.of[IO, Int](0)
        client <- createIO(host, port, db, cache, buffer, auth, tls, timeout)
        tickCancel <-
          if ((cache.flushPeriod != 0.millis) && cache.enabled) {
            info(s"started flush timer every ${cache.flushPeriod}") *> client.tick().background.allocated.map(_._2)
          } else {
            info("periodic flushing disabled") *> IO.pure(IO.unit)
          }
      } yield {
        client -> tickCancel
      })(client => info("closing redis connection") *> client._2 *> IO(client._1.lettuce.close()))
      .map(_._1)
  }

  def createIO(
      host: String,
      port: Int,
      db: Int,
      conf: PipelineConfig,
      buffer: Ref[IO, Int],
      auth: Option[RedisCredentials],
      tls: Option[RedisTLS],
      timeouts: RedisTimeouts
  ): IO[RedisClient] = for {
    lettuce <- createLettuceClient(host, port, db, tls, auth, timeouts)
    read <- IO(lettuce.connect[String, Array[Byte]](RedisCodec.of(new StringCodec(), new ByteArrayCodec())))
      .handleErrorWith {
        case re: RedisConnectionException =>
          re.getCause match {
            case _: UnknownHostException =>
              warn(s"Cannot DNS resolve hostname '$host'") *> IO.raiseError(re)
            case _: SSLHandshakeException =>
              warn("Cannot setup TLS. Check the cert and try to set redis.tls.verify=off for debugging") *> IO
                .raiseError(re)
            case _: RedisCommandTimeoutException =>
              warn("Connected to Redis, but got command timeout. Maybe you're using TLS?") *> IO.raiseError(re)
            case _ => IO.raiseError(re)
          }
        case ex: Throwable => IO.raiseError(ex)
      }
    _     <- IO(read.sync().select(db))
    write <- IO(lettuce.connect[String, Array[Byte]](RedisCodec.of(new StringCodec(), new ByteArrayCodec())))
    _     <- IO(write.sync().select(db))
    _     <- IO.whenA(conf.enabled)(info("Enabled redis pipelining") *> IO(write.setAutoFlushCommands(false)))
    _ <- info(
      s"opened read+write connection redis://$host:$port, db=$db (pipeline size: ${conf.maxSize} period: ${conf.flushPeriod})"
    )
  } yield {
    new RedisClient(
      lettuce,
      read.async(),
      read,
      write.async(),
      write,
      buffer,
      conf
    )
  }

  def createLettuceClient(
      host: String,
      port: Int,
      db: Int,
      tls: Option[RedisTLS],
      auth: Option[RedisCredentials],
      timeouts: RedisTimeouts,
      resources: Option[ClientResources] = None
  ): IO[io.lettuce.core.RedisClient] =
    IO {
      val commandTimeout = java.time.Duration.ofNanos(timeouts.command.toNanos)
      val socketTimeout  = java.time.Duration.ofNanos(timeouts.socket.toNanos)
      val connectTimeout = java.time.Duration.ofNanos(timeouts.connect.toNanos)
      val uri            = RedisURI.builder().withHost(host).withPort(port).withDatabase(db).withTimeout(connectTimeout)
      val socket         = SocketOptions.builder().connectTimeout(socketTimeout)
      val timeout        = TimeoutOptions.builder().fixedTimeout(commandTimeout).timeoutCommands()
      val clientOptions  = ClientOptions.builder().socketOptions(socket.build()).timeoutOptions(timeout.build())
      auth match {
        case None => logger.info("auth is not enabled")
        case Some(RedisCredentials(user, password)) =>
          logger.info(s"auth enabled: user=${user.map(_ => "xxxxxx")} password=xxxxxx")
          uri.withAuthentication(CredentialsProvider.from(() => core.RedisCredentials.just(user.orNull, password)))
      }
      tls match {
        case Some(RedisTLS(true, ca, verify)) =>
          logger.info(s"TLS enabled")
          uri.withSsl(true)
          verify match {
            case SslVerifyMode.NONE => logger.info("Skipping TLS cert verification")
            case SslVerifyMode.CA   => logger.info("Skipping hostname TLS verification (cert verification enabled)")
            case SslVerifyMode.FULL => logger.info("Cert+host TLS verification enabled")
          }
          uri.withVerifyPeer(verify)
          ca match {
            case None => logger.info("using system CA store for cert verification")
            case Some(certFile) =>
              logger.info("using ONLY custom CA cert for hostname verification")
              val stream = new FileInputStream(certFile)
              val cert   = CertificateFactory.getInstance("X.509").generateCertificate(stream)
              cert match {
                case x509: X509Certificate =>
                  val ldap = new LdapName(x509.getSubjectX500Principal.getName)
                  ldap.getRdns.asScala.find(_.getType == "CN").map(_.getValue.toString) match {
                    case Some(cn) if cn != host =>
                      logger.error(s"custom certificate CN=$cn, but redis hostname is '$host'")
                      logger.error("If you have verify=full option set, it's going to break due to hostname mismatch")
                      logger.error(
                        "Either set verify=ca to ignore the issue, or use a valid CA cert used to sign the redis TLS cert"
                      )
                    case Some(cn) =>
                      logger.info(s"using custom cert for CN=$cn, redis host=$host")
                    case None =>
                      logger.info("CN is not defined in cert")
                  }
                case _ =>
                  logger.warn("Not expected to see the non-X509 certificate here, hopefully you know what you're doing")
              }
              stream.close()
              val keystore = KeyStore.getInstance(KeyStore.getDefaultType)
              keystore.load(null, null)
              keystore.setCertificateEntry("redis", cert)
              val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
              tmf.init(keystore)
              val ssl = SslOptions
                .builder()
                .jdkSslProvider()
                .trustManager(tmf)
              clientOptions.sslOptions(ssl.build())
          }
        case _ => logger.info("TLS disabled")
      }
      val redisUri = uri.build()
      val client = resources match {
        case Some(shared) => LettuceClient.create(shared, redisUri)
        case None         => LettuceClient.create(redisUri)
      }
      client.setOptions(clientOptions.build())
      client
    }
}
