package ai.metarank.config

import ai.metarank.config.BoosterConfig.XGBoostConfig
import ai.metarank.config.StateStoreConfig.RedisStateConfig
import ai.metarank.config.TrainConfig.FileTrainConfig
import ai.metarank.feature.NumberFeature.NumberFeatureSchema
import ai.metarank.fstore.codec.StoreFormat.JsonStoreFormat
import ai.metarank.ml.rank.LambdaMARTRanker.LambdaMARTConfig
import ai.metarank.model.ScopeType.ItemScopeType
import ai.metarank.model.FieldName
import ai.metarank.model.FieldName.EventType.*
import ai.metarank.model.Key.FeatureName
import better.files.Resource
import cats.data.NonEmptyList
import io.circe.yaml.parser.parse
import org.apache.commons.io.IOUtils
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import scala.concurrent.duration.*

class ConfigYamlTest extends AnyFlatSpec with Matchers {

  it should "parse redis config" in {
    val yaml = IOUtils.resourceToString("/config/redis.yml", StandardCharsets.UTF_8)
    val conf = parse(yaml).flatMap(_.as[Config])
    conf shouldBe Right(
      Config(
        core = CoreConfig(),
        features = List(
          NumberFeatureSchema(FeatureName("popularity"), FieldName(Item, "popularity"), ItemScopeType)
        ),
        models = Map(
          "xgboost" -> LambdaMARTConfig(
            XGBoostConfig(10, seed = 0),
            NonEmptyList.of(FeatureName("popularity")),
            Map("click" -> 1)
          )
        ),
        api = ApiConfig(Hostname("0.0.0.0"), Port(8080)),
        state = RedisStateConfig(Hostname("localhost"), Port(6379)),
        train = FileTrainConfig("/some/path", JsonStoreFormat),
        input = None
      )
    )
  }

  it should "enable explicit ranking limits and cache only named item fields" in {
    val yaml = """rank:
                 |  maxConcurrent: 32
                 |  timeout: 900ms
                 |  itemFieldCache:
                 |    fields: [item.author_id, item.content_category_l1_ids]
                 |    maxEntries: 20000
                 |    ttl: 5s
                 |""".stripMargin
    val config = parse(yaml).flatMap(_.as[ApiConfig])
    val cache = ApiConfig.ItemFieldCacheConfig(
      Set(FieldName(Item, "author_id"), FieldName(Item, "content_category_l1_ids")),
      20000,
      5.seconds
    )
    config.map(_.rank) shouldBe Right(Some(ApiConfig.RankConfig(32, 900.millis, Some(cache))))
    parse(yaml.replace("maxConcurrent: 32", "maxConcurrent: 0")).flatMap(_.as[ApiConfig]).isLeft shouldBe true
    parse(yaml.replace("item.author_id", "user.author_id")).flatMap(_.as[ApiConfig]).isLeft shouldBe true
  }

  it should "allow a positive HTTP connection limit independently of rank settings" in {
    parse("maxConnections: 4096").flatMap(_.as[ApiConfig]) shouldBe Right(ApiConfig(maxConnections = Some(4096)))
    parse("{}").flatMap(_.as[ApiConfig]).map(_.maxConnections) shouldBe Right(None)
    parse("maxConnections: 0").flatMap(_.as[ApiConfig]).isLeft shouldBe true
  }

  it should "parse ranklens config" in {
    val yaml = Resource.my.getAsString("/ranklens/config.yml")
    val conf = parse(yaml).flatMap(_.as[Config])
    conf.isRight shouldBe true
  }

  it should "parse similar-recs config" in {
    val yaml = Resource.my.getAsString("/config/similar-recs.yml")
    val conf = parse(yaml).flatMap(_.as[Config])
    conf.isRight shouldBe true
  }

  it should "parse reference config from docs" in {
    val yaml = Resource.my.getAsString("/config/sample-config.yml")
    val conf = parse(yaml).flatMap(_.as[Config])
    conf.isRight shouldBe true
  }

  it should "fail on model referencing non-existent feature" in {
    val yaml = Resource.my.getAsString("/config/wrong-ref.yml")
    val conf = parse(yaml).flatMap(_.as[Config])
    conf.isLeft shouldBe true
  }

}
