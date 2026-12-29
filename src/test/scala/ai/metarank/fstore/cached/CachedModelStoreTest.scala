package ai.metarank.fstore.cached

import ai.metarank.config.ModelConfig
import ai.metarank.fstore.EventTicker
import ai.metarank.fstore.Persistence.{ModelName, ModelSource}
import ai.metarank.fstore.cache.CachedModelStore
import ai.metarank.ml.Model.RankModel
import ai.metarank.ml.rank.QueryRequest
import ai.metarank.ml.{Context, Model, Predictor}
import ai.metarank.model.Timestamp
import cats.effect.{Deferred, IO, Resource}
import cats.effect.unsafe.implicits.global
import cats.syntax.parallel.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.duration.*

class CachedModelStoreTest extends AnyFlatSpec with Matchers {
  private val modelKey = ModelName("rank")

  private final class TestModel(val version: Int = 0) extends RankModel {
    val closes = new AtomicInteger(0)

    override def name: String                                       = modelKey.name
    override def predict(request: QueryRequest): IO[Model.Response] = IO.raiseError(new UnsupportedOperationException)
    override def save(): Option[Array[Byte]]                        = None
    override def close(): Unit                                      = { closes.incrementAndGet(); () }
    override def isClosed(): Boolean                                = closes.get() > 0
  }

  private final class TestSource(read: IO[TestModel], write: Model[?] => IO[Unit] = _ => IO.unit) extends ModelSource {
    override def save(value: Model[?]): IO[Unit] = write(value)

    override def load[C <: ModelConfig, T <: Context, M <: Model[T]](
        key: ModelName,
        pred: Predictor[C, T, M]
    ): IO[Option[M]] = read.map(model => Some(model.asInstanceOf[M]))
  }

  private def borrowed(store: CachedModelStore): Resource[IO, TestModel] =
    store
      .get[ModelConfig, QueryRequest, TestModel](modelKey, null)
      .evalMap(IO.fromOption(_)(new AssertionError("no model")))

  it should "keep a replaced model alive through every outstanding borrow" in {
    val original  = new TestModel
    val newer     = new TestModel
    val trained   = new TestModel
    val persisted = new AtomicReference(original)
    val store = CachedModelStore(new TestSource(IO(persisted.get()), _ => IO(persisted.set(newer))), executor = _.run())
    val test = borrowed(store).use { first =>
      borrowed(store).use { second =>
        store.put(trained) *> borrowed(store).use { current =>
          IO {
            trained.closes.get() shouldBe 1
            current shouldBe newer
            first shouldBe original
            second shouldBe original
            original.isClosed() shouldBe false
          }
        }
      } *> IO(original.isClosed() shouldBe false)
    } *> IO {
      original.closes.get() shouldBe 1
      store.invalidate(modelKey)
      newer.closes.get() shouldBe 1
    }
    test.unsafeRunSync()
  }

  it should "reload the persisted version when model writes finish out of order" in {
    val older     = new TestModel(1)
    val newer     = new TestModel(2)
    val persisted = new AtomicInteger(0)
    val test = for {
      firstSaved  <- Deferred[IO, Unit]
      finishFirst <- Deferred[IO, Unit]
      store = CachedModelStore(
        new TestSource(
          IO(new TestModel(persisted.get())),
          value => {
            val version = value.asInstanceOf[TestModel].version
            IO(persisted.set(version)) *> IO.whenA(version == 1)(firstSaved.complete(()) *> finishFirst.get)
          }
        ),
        executor = _.run()
      )
      first <- store.put(older).start
      _     <- firstSaved.get
      _     <- store.put(newer)
      _     <- borrowed(store).use(value => IO(value.version shouldBe 2))
      _     <- finishFirst.complete(())
      _     <- first.joinWithNever
      _     <- borrowed(store).use(value => IO(value.version shouldBe 2))
      _ <- IO {
        older.closes.get() shouldBe 1
        newer.closes.get() shouldBe 1
        store.invalidateAll()
      }
    } yield ()
    test.timeout(5.seconds).unsafeRunSync()
  }

  it should "retain a model across expiration and release it after request cancellation" in {
    val original = new TestModel
    val newer    = new TestModel
    val loads    = new AtomicInteger(0)
    val ticker   = new EventTicker
    val store = CachedModelStore(
      new TestSource(IO(if (loads.getAndIncrement() == 0) original else newer)),
      ticker = ticker,
      expire = 1.second,
      executor = _.run()
    )
    val test = for {
      entered <- Deferred[IO, Unit]
      reader  <- borrowed(store).use(_ => entered.complete(()) *> IO.never).start
      _       <- entered.get
      _       <- IO(ticker.tick(Timestamp(2000L)))
      _       <- borrowed(store).use(current => IO(current shouldBe newer))
      _       <- IO(original.closes.get() shouldBe 0)
      _       <- reader.cancel
      _       <- IO(original.closes.get() shouldBe 1)
      _       <- IO(store.invalidateAll())
      _       <- IO(newer.closes.get() shouldBe 1)
    } yield ()
    test.timeout(5.seconds).unsafeRunSync()
  }

  it should "share the load for simultaneous cache misses" in {
    val model = new TestModel
    val loads = new AtomicInteger(0)
    val test = for {
      gate    <- Deferred[IO, Unit]
      started <- Deferred[IO, Unit]
      store = CachedModelStore(
        new TestSource(IO(loads.incrementAndGet()) *> started.complete(()) *> gate.get.as(model)),
        executor = _.run()
      )
      readers <- List.fill(24)(borrowed(store).use(value => IO(value shouldBe model))).parSequence.start
      _       <- started.get
      _       <- gate.complete(())
      _       <- readers.joinWithNever
      _       <- IO(loads.get() shouldBe 1)
      _       <- IO(store.invalidateAll())
      _       <- IO(model.closes.get() shouldBe 1)
    } yield ()
    test.timeout(5.seconds).unsafeRunSync()
  }

  it should "clear a failed load so the next request can try again" in {
    val model    = new TestModel
    val failure  = new IllegalStateException("load failed")
    val attempts = new AtomicInteger(0)
    val store = CachedModelStore(
      new TestSource(IO(attempts.getAndIncrement()).flatMap {
        case 0 => IO.raiseError(failure)
        case _ => IO.pure(model)
      }),
      executor = _.run()
    )
    val test = for {
      failed <- borrowed(store).use(_ => IO.unit).attempt
      _      <- IO(failed shouldBe Left(failure))
      _      <- borrowed(store).use(current => IO(current shouldBe model))
      _      <- IO(attempts.get() shouldBe 2)
      _      <- IO(store.invalidateAll())
      _      <- IO(model.closes.get() shouldBe 1)
    } yield ()
    test.unsafeRunSync()
  }

  it should "close a model that could not be saved and keep the previous version" in {
    val original = new TestModel
    val trained  = new TestModel
    val failure  = new IllegalStateException("save failed")
    val store    = CachedModelStore(new TestSource(IO.pure(original), _ => IO.raiseError(failure)), executor = _.run())
    val test = for {
      _      <- borrowed(store).use(current => IO(current shouldBe original))
      failed <- store.put(trained).attempt
      _      <- IO(failed shouldBe Left(failure))
      _      <- borrowed(store).use(current => IO(current shouldBe original))
      _ <- IO {
        trained.closes.get() shouldBe 1
        original.closes.get() shouldBe 0
        store.invalidateAll()
        original.closes.get() shouldBe 1
      }
    } yield ()
    test.unsafeRunSync()
  }
}
