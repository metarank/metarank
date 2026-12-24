package ai.metarank.config

import ai.metarank.config.StateStoreConfig.FileStateConfig.RocksDBBackend
import ai.metarank.config.StateStoreConfig.RedisStateConfig.{CacheConfig, DBConfig, PipelineConfig}
import ai.metarank.config.StateStoreConfig.{FileStateConfig, MemoryStateConfig, RedisStateConfig}
import io.circe.yaml.parser.parse
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

class StateStoreConfigTest extends AnyFlatSpec with Matchers {
  it should "decode redis" in {
    val yaml =
      s"""
         |type: redis
         |host: localhost
         |port: 1234""".stripMargin
    val conf = parse(yaml).flatMap(_.as[StateStoreConfig])
    conf shouldBe Right(RedisStateConfig(Hostname("localhost"), Port(1234)))
  }

  it should "accept Redis configs that still contain the former itemValues option" in {
    val yaml = "type: redis\nhost: localhost\nport: 6379\nitemValues: packed-zstd"
    parse(yaml).flatMap(_.as[StateStoreConfig]) shouldBe Right(RedisStateConfig(Hostname("localhost"), Port(6379)))
  }

  it should "decode a DNS name for rank reads and keep the training store on the primary" in {
    val yaml =
      "type: redis\nhost: keydb-primary\nport: 6379\nrankReadHost: keydb-headless"
    val conf = parse(yaml).flatMap(_.as[RedisStateConfig])
    conf shouldBe Right(
      RedisStateConfig(
        Hostname("keydb-primary"),
        Port(6379),
        rankReadHost = Some(Hostname("keydb-headless"))
      )
    )
    conf.map(TrainConfig.fromState) shouldBe Right(
      TrainConfig.fromState(RedisStateConfig(Hostname("keydb-primary"), Port(6379)))
    )
  }

  it should "decode redis with cache and dboptions" in {
    val yaml =
      s"""
         |type: redis
         |host: localhost
         |port: 1234
         |db:
         |  state: 3
         |  values: 2
         |  rankings: 1
         |  models: 0
         |cache:
         |  ttl: 24h
         |  maxSize: 1024
         |pipeline:
         |  maxSize: 123
         |  flushPeriod: 1h
         |""".stripMargin
    val conf = parse(yaml).flatMap(_.as[StateStoreConfig])
    conf shouldBe Right(
      RedisStateConfig(
        Hostname("localhost"),
        Port(1234),
        DBConfig(3, 2, 1, 0),
        CacheConfig(1024, 24.hours),
        PipelineConfig(123, 1.hour)
      )
    )
  }

  it should "decode memory" in {
    val yaml =
      s"""type: memory""".stripMargin
    val conf = parse(yaml).flatMap(_.as[StateStoreConfig])
    conf shouldBe Right(MemoryStateConfig())
  }

  it should "decode partial redis cache config" in {
    val conf = parse("ttl: 77h").flatMap(_.as[CacheConfig])
    conf shouldBe Right(CacheConfig(ttl = 77.hour))
  }

  it should "decode partial redis pipeline config" in {
    val conf = parse("flushPeriod: 77h").flatMap(_.as[PipelineConfig])
    conf shouldBe Right(PipelineConfig(flushPeriod = 77.hour))
  }

  it should "decode file with simple backend" in {
    val yaml =
      """
        |type: file
        |path: /tmp
        |format: binary
        |backend: rocksdb""".stripMargin
    val conf = parse(yaml).flatMap(_.as[StateStoreConfig])
    conf shouldBe Right(FileStateConfig("/tmp", backend = RocksDBBackend()))
  }

  it should "decode file with backend and options" in {
    val yaml =
      """
        |type: file
        |path: /tmp
        |format: binary
        |backend:
        |  type: rocksdb
        |  lruCacheSize: 1
        |  blockSize: 1""".stripMargin
    val conf = parse(yaml).flatMap(_.as[StateStoreConfig])
    conf shouldBe Right(FileStateConfig("/tmp", backend = RocksDBBackend(1, 1)))
  }

}
