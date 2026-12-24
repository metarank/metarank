package ai.metarank.main

import ai.metarank.config.CoreConfig.ClickthroughJoinConfig
import ai.metarank.config.Selector.{FieldSelector, SampleSelector}
import ai.metarank.flow.TrainBuffer
import ai.metarank.fstore.Persistence.ModelName
import ai.metarank.fstore.TrainStore
import ai.metarank.fstore.memory.{MemTrainStore, MemPersistence}
import ai.metarank.main.TrainTest.CountingTrainStore
import ai.metarank.main.command.{Import, Train}
import ai.metarank.ml.rank.LambdaMARTRanker.LambdaMARTPredictor
import ai.metarank.ml.rank.NoopRanker.{NoopConfig, NoopPredictor}
import ai.metarank.ml.recommend.RandomRecommender.{RandomConfig, RandomPredictor}
import ai.metarank.model.Field.StringField
import ai.metarank.model.{EventId, TrainValues}
import ai.metarank.util.{RandomDataset, TestClickthroughValues, TestConfig}
import cats.effect.IO
import cats.effect.unsafe.implicits.global

import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class TrainTest extends AnyFlatSpec with Matchers {
  lazy val dataset = RandomDataset.generate(1000)
  lazy val store   = MemPersistence(dataset.mapping.schema)
  lazy val cs      = MemTrainStore()
  lazy val buffer  = TrainBuffer(ClickthroughJoinConfig(), store.values, cs, dataset.mapping)

  it should "generate test data" in {
    Import.slurp(fs2.Stream.emits(dataset.events), store, dataset.mapping, buffer, TestConfig()).unsafeRunSync()
    buffer.flushAll().unsafeRunSync()
  }

  it should "train xgboost model" in {
    val result = train("xgboost")
    result.features.size shouldBe 2
  }

  it should "train xgboost model with a feature subset" in {
    val result = train("xgboost1")
    result.features.size shouldBe 1
  }

// enthropy issue, needs rebuild of native lib
  it should "train lightgbm model" ignore {
    val result = train("lightgbm")
    result.features.size shouldBe 2
  }

  it should "select events per model" in {
    val store = MemTrainStore()
    val ct    = TestClickthroughValues()
    val ct1   = ct.copy(ct = ct.ct.copy(id = EventId("1"), rankingFields = List(StringField("source", "search"))))
    val ct2   = ct.copy(ct = ct.ct.copy(id = EventId("2"), rankingFields = List(StringField("source", "recs"))))
    val model = dataset.mapping.models.values.collectFirst { case m: LambdaMARTPredictor =>
      m.copy(config = m.config.copy(selector = FieldSelector("source", "search")))
    }.get
    store.put(List(ct1, ct2)).unsafeRunSync()
    val load = Train.prepare(model, store.getall()).unsafeRunSync()
    load.queries.size shouldBe 1
  }

  it should "apply a sampling selector once per clickthrough" in {
    val total = 4000
    val model = dataset.mapping.models.values.collectFirst { case m: LambdaMARTPredictor =>
      m.copy(config = m.config.copy(selector = SampleSelector(0.5)))
    }.get
    val cts  = List.fill(total)(TestClickthroughValues())
    val load = Train.prepare(model, fs2.Stream.emits(cts)).unsafeRunSync()
    // sampled twice it would keep about a quarter
    load.queries.size should (be > (total * 0.4).toInt and be < (total * 0.6).toInt)
  }

  it should "read the train store once for all models" in {
    val counting = CountingTrainStore(cs)
    val models = List(
      dataset.mapping.models("xgboost"),
      NoopPredictor("noop", NoopConfig()),
      dataset.mapping.models("xgboost1"),
      RandomPredictor("random", RandomConfig())
    )
    val results = Train.trainAll(store, counting, models).unsafeRunSync()
    counting.reads.get() shouldBe 1
    results.keySet shouldBe Set("xgboost", "noop", "xgboost1", "random")
    results("xgboost").features.size shouldBe 2
    results("xgboost1").features.size shouldBe 1
    val random = store.models
      .get(ModelName("random"), RandomPredictor("random", RandomConfig()))
      .use(value => IO.pure(value.map(_.items.length)))
      .unsafeRunSync()
    random shouldBe Some(1000)
  }

  def train(name: String) = {
    val model = dataset.mapping.models(name).asInstanceOf[LambdaMARTPredictor]
    Train.train(store, cs, model).unsafeRunSync()
  }
}

object TrainTest {
  // Counts full reads, and emits small chunks so that models preparing concurrently have to take turns
  case class CountingTrainStore(underlying: TrainStore, reads: AtomicInteger = new AtomicInteger(0))
      extends TrainStore {
    override def put(cts: List[TrainValues]): IO[Unit] = underlying.put(cts)
    override def flush(): IO[Unit]                     = underlying.flush()
    override def getall(): fs2.Stream[IO, TrainValues] =
      fs2.Stream.exec(IO(reads.incrementAndGet()).void) ++ underlying.getall().chunkLimit(16).unchunks
  }
}
