package ai.metarank.config

import ai.metarank.config.ApiConfig.RankConfig
import ai.metarank.model.FieldName
import ai.metarank.model.FieldName.EventType.Item
import ai.metarank.util.{DurationJson, Logging}
import io.circe.Decoder
import scala.concurrent.duration.*

case class ApiConfig(
    host: Hostname = Hostname("0.0.0.0"),
    port: Port = Port(8080),
    timeout: FiniteDuration = 5.minutes,
    rank: Option[RankConfig] = None,
    maxConnections: Option[Int] = None
)

object ApiConfig extends Logging {
  import ai.metarank.util.DurationJson.given
  case class RankConfig(
      maxConcurrent: Int,
      timeout: FiniteDuration,
      itemFieldCache: Option[ItemFieldCacheConfig] = None
  )
  case class ItemFieldCacheConfig(fields: Set[FieldName], maxEntries: Int, ttl: FiniteDuration)

  given Decoder[ItemFieldCacheConfig] = Decoder.instance { c =>
    for {
      fields <- c
        .downField("fields")
        .as[Set[FieldName]](using
          Decoder[Set[FieldName]].ensure(
            fields => fields.nonEmpty && fields.forall(_.event == Item),
            "api.rank.itemFieldCache.fields must contain item fields"
          )
        )
      maxEntries <- c.get[Int]("maxEntries")(using
        Decoder[Int].ensure(_ > 0, "api.rank.itemFieldCache.maxEntries must be positive")
      )
      ttl <- c.get[FiniteDuration]("ttl")(using
        DurationJson.durationWithMillis.ensure(_ > Duration.Zero, "api.rank.itemFieldCache.ttl must be positive")
      )
    } yield ItemFieldCacheConfig(fields, maxEntries, ttl)
  }

  given Decoder[RankConfig] = Decoder.instance { c =>
    for {
      maxConcurrent <- c.get[Int]("maxConcurrent")(using
        Decoder[Int].ensure(_ > 0, "api.rank.maxConcurrent must be positive")
      )
      timeout <- c.get[FiniteDuration]("timeout")(using
        DurationJson.durationWithMillis.ensure(_ > Duration.Zero, "api.rank.timeout must be positive")
      )
      cache <- c.get[Option[ItemFieldCacheConfig]]("itemFieldCache")
    } yield RankConfig(maxConcurrent, timeout, cache)
  }

  given apiConfigDecoder: Decoder[ApiConfig] = Decoder.instance(c =>
    for {
      host <- c.downField("host").as[Option[Hostname]].map {
        case Some(value) => value
        case None =>
          logger.info("api.host is not set, binding to 0.0.0.0 as default")
          Hostname("0.0.0.0")
      }
      port <- c.downField("port").as[Option[Port]].map {
        case Some(value) => value
        case None =>
          logger.info("api.port is not set, using 8080 as default")
          Port(8080)
      }
      timeout <- c.downField("timeout").as[Option[FiniteDuration]].map {
        case Some(value) => value
        case None =>
          logger.info("api.timeout is not set, using 5 minutes as default")
          5.minutes
      }
      rank <- c.get[Option[RankConfig]]("rank")
      maxConnections <- c.get[Option[Int]]("maxConnections")(using
        Decoder.decodeOption(using Decoder[Int].ensure(_ > 0, "api.maxConnections must be positive"))
      )
    } yield {
      ApiConfig(host, port, timeout, rank, maxConnections)
    }
  )
}
