package ai.metarank.fstore.redis

import ai.metarank.feature.BaseFeature.ValueMode
import ai.metarank.feature.InteractedWithFeature
import ai.metarank.feature.InteractedWithFeature.InteractedWithSchema
import ai.metarank.fstore.codec.StoreFormat.{BinaryStoreFormat, JsonStoreFormat}
import ai.metarank.model.{FeatureValue, FieldName, Key, Schema, Timestamp}
import ai.metarank.model.Dimension.VectorDim
import ai.metarank.model.FeatureValue.BoundedListValue
import ai.metarank.model.FeatureValue.BoundedListValue.TimeValue
import ai.metarank.model.FieldName.EventType.Item
import ai.metarank.model.MValue.VectorValue
import ai.metarank.model.Feature.ScalarFeature.ScalarConfig
import ai.metarank.model.FeatureValue.{CounterValue, ScalarValue}
import ai.metarank.model.Identifier.{ItemId, UserId}
import ai.metarank.model.Key.FeatureName
import ai.metarank.model.Scalar.{SString, SStringList}
import ai.metarank.model.Scope.{ItemScope, UserScope}
import ai.metarank.model.ScopeType.{ItemScopeType, UserScopeType}
import ai.metarank.util.TestRankingEvent
import ai.metarank.util.analytics.Metrics
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.implicits.*
import com.github.luben.zstd.Zstd
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.ByteBuffer
import scala.concurrent.duration.*

class RedisFeatureValuesTest extends AnyFlatSpec with Matchers with RedisTest {
  private val names  = List("author", "категория") ++ (3 to 8).map(i => s"field_$i")
  private val schema = Schema(names.map(name => ScalarConfig(ItemScopeType, FeatureName(name))))
  private val ts     = Timestamp(1700000000000L)
  private lazy val store =
    RedisPersistence(schema, client, client, client, cache, BinaryStoreFormat).values

  private def item(id: String, name: String) = Key(ItemScope(ItemId(id)), FeatureName(name))

  it should "read existing uncompressed packed values and compress new writes" in {
    val id           = "mixed-encoding"
    val redisKey     = s"vi1/item=$id"
    val author       = item(id, names.head)
    val category     = item(id, names(1))
    val authorValue  = ScalarValue(author, ts, SString("Alice"), 90.days)
    val categoryData = ScalarValue(category, ts, SStringList(List.fill(40)("music")), 180.days)
    store.put(Map(author -> authorValue, category -> categoryData)).unsafeRunSync()
    val initial = client.get(redisKey).unsafeRunSync().get
    ByteBuffer.wrap(initial).getInt() shouldBe 0x28b52ffd
    val rawSize = Zstd.getFrameContentSize(initial).toInt
    client.set(redisKey, Zstd.decompress(initial, rawSize), 180.days).unsafeRunSync()
    store.get(List(author, category)).unsafeRunSync() shouldBe Map(author -> authorValue, category -> categoryData)

    val changed = authorValue.copy(value = SString("Bobby"), expire = 2.hours)
    store.put(Map(author -> changed)).unsafeRunSync()
    val encoded = client.get(redisKey).unsafeRunSync().get
    ByteBuffer.wrap(encoded).getInt() shouldBe 0x28b52ffd
    encoded.length should be < rawSize
    store.get(List(author, category)).unsafeRunSync() shouldBe Map(author -> changed, category -> categoryData)

    store.put(Map(author -> changed.copy(expire = Duration.Zero))).unsafeRunSync()
    store.get(List(author, category)).unsafeRunSync() shouldBe Map(category -> categoryData)
    store.put(Map(author -> authorValue)).unsafeRunSync()
    store.get(List(author, category)).unsafeRunSync() shouldBe Map(author -> authorValue, category -> categoryData)
  }

  it should "disable reconnect only for the connection holding WATCH" in {
    val connection = client.openTransactionConnection()
    try {
      connection.getOptions.isAutoReconnect shouldBe false
      client.readerConn.getOptions.isAutoReconnect shouldBe true
      client.writerConn.getOptions.isAutoReconnect shouldBe true
      client.lettuce.getOptions.isAutoReconnect shouldBe true
    } finally connection.close()
  }

  it should "preserve interacted_with scores for candidates and previously viewed content after an author update" in {
    val conf = InteractedWithSchema(
      FeatureName("viewed"),
      "view",
      List(FieldName(Item, "author_id"), FieldName(Item, "category")),
      UserScopeType,
      Some(10),
      Some(24.hours)
    )
    val feature = InteractedWithFeature(conf)
    val user    = UserId("reader")
    val ranking = TestRankingEvent(List("candidate")).copy(user = Some(user))
    val history = Key(UserScope(user), feature.interactions.name)
    val viewed  = BoundedListValue(history, ts, List(TimeValue(ts, SString("previous"))), 90.days)
    def field(id: String, name: String, value: String) = {
      val key = item(id, s"viewed_$name")
      key -> ScalarValue(key, ts, SStringList(List(value)), 90.days)
    }
    val kv = RedisPersistence(Schema(feature.states), client, client, client, cache, BinaryStoreFormat).values
    val initial = Map(
      history -> viewed,
      field("previous", "author_id", "a"),
      field("previous", "category", "music"),
      field("candidate", "author_id", "b"),
      field("candidate", "category", "music")
    )
    kv.put(initial).unsafeRunSync()
    kv.put(Map(field("candidate", "author_id", "a"))).unsafeRunSync()
    val first  = kv.getForRanking(feature.valueKeys(ranking).toList, "initial").unsafeRunSync()
    val second = kv.getForRanking(feature.valueKeys2(ranking, first).toList, "dependent").unsafeRunSync()
    feature.values(ranking, first ++ second, ValueMode.OnlineInference) shouldBe
      List(VectorValue(conf.name, Array(1.0, 1.0), VectorDim(2)))
  }

  it should "fetch 500 complete items and 42 user values with 542 Redis keys" in {
    val items = for {
      i    <- 1 to 500
      name <- names
      key = item(s"content-$i", name)
    } yield key -> ScalarValue(key, ts, SString(s"$i-$name"), 90.days)
    val users = (1 to 42).map { i =>
      val key = Key(UserScope(UserId("user")), FeatureName(s"user_$i"))
      key -> CounterValue(key, ts, i.toLong, 180.days)
    }
    val expected = (items ++ users).toMap
    store.put(expected).unsafeRunSync()
    val counter = Metrics.rankFeatureKeys.labelValues("initial", "redis")
    val before  = counter.get()
    store.getForRanking(expected.keys.toList, "initial").unsafeRunSync() shouldBe expected
    counter.get() - before shouldBe 542.0
  }

  it should "skip old keys for missing items, missing fields and expired fields" in {
    val legacy = RedisKVStore[Key, FeatureValue](client, RedisPersistence.Prefix.VALUES, _.expire)(using
      BinaryStoreFormat.key,
      BinaryStoreFormat.featureValue
    )
    val a          = item("mixed", names.head)
    val b          = item("mixed", names(1))
    val author     = ScalarValue(a, ts, SString("old"), 90.days)
    val categories = ScalarValue(b, ts, SStringList(List("a", "b")), 180.days)
    legacy.put(Map(a -> author, b -> categories)).unsafeRunSync()
    legacy.get(List(a, b)).unsafeRunSync() shouldBe Map(a -> author, b -> categories)
    val counter = Metrics.rankFeatureKeys.labelValues("initial", "redis")
    val before  = counter.get()
    store.getForRanking(List(a, b), "initial").unsafeRunSync() shouldBe Map.empty
    val fresh = author.copy(value = SString("new"), expire = 1.second)
    store.put(Map(a -> fresh)).unsafeRunSync()
    store.getForRanking(List(a, b), "initial").unsafeRunSync() shouldBe Map(a -> fresh)
    store.put(Map(b -> categories)).unsafeRunSync()
    IO.sleep(1100.millis).unsafeRunSync()
    store.getForRanking(List(a, b), "initial").unsafeRunSync() shouldBe Map(b -> categories)
    counter.get() - before shouldBe 3.0
    store.get(List(a, b)).unsafeRunSync() shouldBe Map(b -> categories)
  }

  it should "merge concurrent partial updates and return only requested fields with JSON scalars" in {
    val json       = new RedisFeatureValues(client, JsonStoreFormat, schema)
    val second     = new RedisFeatureValues(client, JsonStoreFormat, schema)
    val a          = item("json", names.head)
    val b          = item("json", names(1))
    val c          = item("json", "views")
    val author     = ScalarValue(a, ts, SString("Иван"), 90.days)
    val categories = ScalarValue(b, ts, SStringList(List("a", "b")), 180.days)
    val views      = CounterValue(c, ts, 7L, 30.days)
    (json.put(Map(a -> author)), second.put(Map(b -> categories))).parTupled.unsafeRunSync()
    json.put(Map(c -> views)).unsafeRunSync()
    json.get(List(b, c)).unsafeRunSync() shouldBe Map(b -> categories, c -> views)
    json.get(List(a, b)).unsafeRunSync() shouldBe Map(a -> author, b -> categories)
    val updated = author.copy(value = SString("other"), ts = ts.plus(1.hour))
    json.put(Map(a -> updated)).unsafeRunSync()
    json.get(List(a, b)).unsafeRunSync() shouldBe Map(a -> updated, b -> categories)
  }

  it should "replace a complete snapshot and preserve remaining fields across partial batches" in {
    val small  = Schema(names.take(2).map(name => ScalarConfig(ItemScopeType, FeatureName(name))))
    val values = new RedisFeatureValues(client, BinaryStoreFormat, small)
    val snapshots = List("article", "video")
      .map { id =>
        val a          = item(id, names.head)
        val b          = item(id, names(1))
        val author     = ScalarValue(a, ts, SString(id), 90.days)
        val categories = ScalarValue(b, ts, SStringList(List("music", id)), 180.days)
        Map(a -> author, b -> categories)
      }
      .reduce(_ ++ _)
    values.put(snapshots).unsafeRunSync()
    val changes = snapshots.collect {
      case (k, v) if k.feature.value == names.head =>
        k -> v.copy(value = SString("another"))
    }
    values.put(changes).unsafeRunSync()
    values.get(snapshots.keys.toList).unsafeRunSync() shouldBe (snapshots ++ changes)
    values.put(snapshots).unsafeRunSync()
    values.getForRanking(snapshots.keys.toList, "initial").unsafeRunSync() shouldBe snapshots
  }
}
