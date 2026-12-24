package ai.metarank.feature

import ai.metarank.FeatureMapping
import ai.metarank.feature.BaseFeature.ValueMode
import ai.metarank.feature.InteractedWithFeature.InteractedWithSchema
import ai.metarank.flow.{FeatureValueFlow, FeatureValueSink}
import ai.metarank.fstore.FeatureValueLoader
import ai.metarank.fstore.Persistence.KVStore
import ai.metarank.fstore.memory.MemPersistence
import ai.metarank.main.command.AutoFeature
import ai.metarank.model.Dimension.VectorDim
import ai.metarank.model.Field.{StringField, StringListField}
import ai.metarank.model.{FeatureValue, FieldName, ItemValue, Key, Schema}
import ai.metarank.model.FieldName.EventType.Item
import ai.metarank.model.Identifier.{ItemId, SessionId}
import ai.metarank.model.Key.FeatureName
import ai.metarank.model.MValue.VectorValue
import ai.metarank.model.Scalar.SStringList
import ai.metarank.model.Scope.{ItemScope, SessionScope}
import ai.metarank.model.ScopeType.SessionScopeType
import ai.metarank.model.Write.Put
import ai.metarank.util.{TestInteractionEvent, TestItemEvent, TestRankingEvent}
import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import fs2.Stream
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import io.circe.yaml.parser.parse
import io.circe.syntax.*

import scala.concurrent.duration.*
import scala.collection.mutable

class InteractedWithFeatureTest extends AnyFlatSpec with Matchers with FeatureTest {
  val conf = InteractedWithSchema(
    name = FeatureName("seen"),
    interaction = "impression",
    field = List(FieldName(Item, "color")),
    scope = SessionScopeType,
    count = Some(10),
    duration = Some(24.hours)
  )
  val feature = InteractedWithFeature(conf)

  val itemEvent1 = TestItemEvent("p1", List(StringField("color", "red")))
  val itemEvent2 = TestItemEvent("p2", List(StringField("color", "green")))
  val interactionEvent1 =
    TestInteractionEvent("p1", "i1", Nil).copy(session = Some(SessionId("s1")), `type` = "impression")
  val interactionEvent2 =
    TestInteractionEvent("p2", "i1", Nil).copy(session = Some(SessionId("s1")), `type` = "impression")
  val store = MemPersistence(Schema(feature.states))
  it should "decode config with single field" in {
    val yaml =
      """name: seen
        |interaction: impression
        |field: metadata.color
        |scope: session
        |count: 10
        |duration: 24h""".stripMargin
    parse(yaml).flatMap(_.as[InteractedWithSchema]) shouldBe Right(conf)
  }

  it should "decode config with multiple fields" in {
    val yaml =
      """name: seen
        |interaction: impression
        |field: [item.color, item.brand]
        |scope: session
        |count: 10
        |duration: 24h""".stripMargin
    parse(yaml).flatMap(_.as[InteractedWithSchema]) shouldBe Right(
      conf.copy(field = List(FieldName(Item, "color"), FieldName(Item, "brand")))
    )
  }

  it should "round-trip the schema after autofeature" in {
    val conf = InteractedWithSchema(
      name = FeatureName("foo"),
      interaction = "click",
      field = List(FieldName(Item, "tag")),
      scope = SessionScopeType,
      count = Some(10),
      duration = Some(1.hour)
    )
    val yaml    = AutoFeature.yamlFormat.pretty(conf.asJson)
    val decoded = parse(yaml).flatMap(_.as[InteractedWithSchema])
    decoded shouldBe Right(conf)
  }

  it should "emit writes on meta field" in {
    val writes = feature.writes(itemEvent1, store).unsafeRunSync().toList
    writes shouldBe List(
      Put(
        Key(ItemScope(ItemId("p1")), FeatureName("seen_color")),
        itemEvent1.timestamp,
        SStringList(List("red"))
      )
    )
  }

  it should "emit writes on meta list field" in {
    val event  = TestItemEvent("p1", List(StringListField("color", List("red"))))
    val writes = feature.writes(event, store).unsafeRunSync().toList
    writes shouldBe List(
      Put(
        Key(ItemScope(ItemId("p1")), FeatureName("seen_color")),
        event.timestamp,
        SStringList(List("red"))
      )
    )
  }

  it should "compute values" in {
    val values = process(
      List(itemEvent1, itemEvent2, interactionEvent1, interactionEvent2),
      feature.schema,
      TestRankingEvent(List("p1", "p2", "p3")).copy(session = Some(SessionId("s1")))
    )

    values shouldBe List(
      List(
        VectorValue(FeatureName("seen"), Array(1.0), VectorDim(1)),
        VectorValue(FeatureName("seen"), Array(1.0), VectorDim(1)),
        VectorValue(FeatureName("seen"), Array(0.0), VectorDim(1))
      )
    )
  }

  it should "compute values for multiple fields at once" in {
    val conf = InteractedWithSchema(
      name = FeatureName("seen"),
      interaction = "impression",
      field = List(FieldName(Item, "color"), FieldName(Item, "tags")),
      scope = SessionScopeType,
      count = Some(10),
      duration = Some(24.hours)
    )

    val values = process(
      List(itemEvent1, itemEvent2, interactionEvent1, interactionEvent2),
      conf,
      TestRankingEvent(List("p1", "p2", "p3")).copy(session = Some(SessionId("s1")))
    )

    values shouldBe List(
      List(
        VectorValue(FeatureName("seen"), Array(1.0, 0.0), VectorDim(2)),
        VectorValue(FeatureName("seen"), Array(1.0, 0.0), VectorDim(2)),
        VectorValue(FeatureName("seen"), Array(0.0, 0.0), VectorDim(2))
      )
    )
  }

  it should "compute values for list fields" in {
    val values = process(
      List(
        TestItemEvent("p1", List(StringListField("color", List("red", "green", "red")))),
        TestItemEvent("p2", List(StringListField("color", List("brown", "red", "green", "red")))),
        TestInteractionEvent("p1", "i1", Nil).copy(session = Some(SessionId("s1")), `type` = "impression")
      ),
      feature.schema,
      TestRankingEvent(List("p1", "p2", "p3")).copy(session = Some(SessionId("s1")))
    )
    values shouldBe List(
      List(
        VectorValue(conf.name, Array(5.0), VectorDim(1)),
        VectorValue(conf.name, Array(5.0), VectorDim(1)),
        VectorValue(conf.name, Array(0.0), VectorDim(1))
      )
    )
    feature.values(TestRankingEvent(List("p1")), Map.empty, ValueMode.OnlineInference) shouldBe
      List(VectorValue(conf.name, Array(0.0), VectorDim(1)))
  }

  it should "reuse existing item keys in both batches and preserve independent visitor histories" in {
    val liked   = conf.copy(name = FeatureName("liked"), interaction = "like")
    val skipped = conf.copy(name = FeatureName("skipped"), ttl = Some(180.days))
    val delayed = conf.copy(name = FeatureName("delayed"), refresh = Some(2.hours))
    val schemas = List(conf, liked, skipped, delayed)
    val events = List(
      itemEvent1,
      itemEvent2,
      TestItemEvent("p3", List(StringListField("color", List("red", "blue")))),
      interactionEvent1,
      interactionEvent2,
      interactionEvent1.copy(`type` = "like")
    )
    val ranking = TestRankingEvent(List("p2", "p3")).copy(session = Some(SessionId("s1")))
    val subset  = Set(conf.name, liked.name)

    def ingest(mapping: FeatureMapping) = {
      val store = MemPersistence(mapping.schema)
      Stream
        .emits(events)
        .covary[IO]
        .through(FeatureValueFlow(mapping, store).process)
        .through(FeatureValueSink(store).write)
        .compile
        .drain
        .as(store)
    }

    def load(mapping: FeatureMapping, store: MemPersistence, selected: Set[FeatureName], online: Boolean = false) =
      for {
        reads <- Ref.of[IO, List[List[Key]]](Nil)
        recording = new KVStore[Key, FeatureValue] {
          override def get(keys: List[Key])                = reads.update(_ :+ keys) *> store.values.get(keys)
          override def put(values: Map[Key, FeatureValue]) = store.values.put(values)
        }
        state <-
          if (online)
            FeatureValueLoader.forRanking(mapping, ranking, recording, selected, Set(FeatureName("seen_color")), None)
          else FeatureValueLoader.fromStateBackend(mapping, ranking, recording, selected)
        values <- IO.fromEither(ItemValue.fromState(ranking, state, mapping, ValueMode.OnlineInference, selected))
        keys   <- reads.get
      } yield (values, keys)

    val legacyFeatures = schemas.map(InteractedWithFeature(_))
    val legacy         = FeatureMapping(legacyFeatures, Schema(legacyFeatures.flatMap(_.states)), Map.empty)

    val (baseline, onExistingState, onSharedState, online, consumerOnly, sharedMapping) = (for {
      shared <- FeatureMapping.fromFeatureSchema(schemas, Map.empty)
      old    <- ingest(legacy)
      fresh  <- ingest(shared)
      before <- load(legacy, old, subset)
      reused <- load(shared, old, subset)
      after  <- load(shared, fresh, subset)
      online <- load(shared, fresh, subset, online = true)
      only   <- load(shared, fresh, Set(liked.name))
    } yield (before, reused, after, online, only, shared)).unsafeRunSync()

    sharedMapping.schema.scalars.values.map(_.name).toSet shouldBe
      Set(FeatureName("seen_color"), FeatureName("skipped_color"), FeatureName("delayed_color"))
    baseline._2.map(_.size) shouldBe List(6, 3)
    onSharedState._2.map(_.size) shouldBe List(4, 2)
    onSharedState._2.head shouldBe sharedMapping.features
      .filter(f => subset.contains(f.schema.name))
      .flatMap(_.valueKeys(ranking))
      .distinct
    online._1 shouldBe onSharedState._1
    online._2.head shouldBe onSharedState._2.head
    online._2.last shouldBe List(Key(ItemScope(ItemId("p1")), FeatureName("seen_color")))
    onExistingState shouldBe onSharedState
    onSharedState._1 shouldBe baseline._1
    onSharedState._1.head.values shouldBe List(
      VectorValue(conf.name, Array(1.0), VectorDim(1)),
      VectorValue(liked.name, Array(0.0), VectorDim(1))
    )
    consumerOnly._1.last.values shouldBe List(VectorValue(liked.name, Array(1.0), VectorDim(1)))
  }

  it should "skip candidate key generation when a shared field was already requested" in {
    val liked = InteractedWithFeature(conf.copy(name = FeatureName("liked"), interaction = "like"))
    val sharedFeatures = InteractedWithFeature.shareItemFields(List(feature, liked)).collect {
      case f: InteractedWithFeature => f
    }
    val ranking    = TestRankingEvent(List("p1", "p2")).copy(session = Some(SessionId("s1")))
    val seenFields = mutable.HashSet.empty[FeatureName]

    sharedFeatures.head
      .firstBatchKeys(ranking, List(ItemScope(ItemId("p1")), ItemScope(ItemId("p2"))), seenFields.add)
      .toList shouldBe sharedFeatures.head.valueKeys(ranking)
    sharedFeatures.last.firstBatchKeys(ranking, fail("shared field expanded again"), seenFields.add).toList shouldBe
      List(Key(SessionScope(SessionId("s1")), liked.interactions.name))
  }

  it should "keep item field storage independent when a state key already collides" in {
    val brand     = FieldName(Item, "brand_name")
    val seen      = conf.copy(field = List(brand))
    val seenBrand = conf.copy(name = FeatureName("seen_brand"), field = List(FieldName(Item, "name")))
    val liked     = seen.copy(name = FeatureName("liked"), interaction = "like")
    val mapping = FeatureMapping
      .fromFeatureSchema(List(seen, seenBrand, liked), Map.empty)
      .unsafeRunSync()

    val likedKey = FeatureName("liked_brand_name")
    mapping.schema.scalars.values.map(_.name).toSet shouldBe Set(FeatureName("seen_brand_name"), likedKey)
    mapping.features.last.valueKeys(TestRankingEvent(List("p1"))) should contain(Key(ItemScope(ItemId("p1")), likedKey))
  }
}
