package ai.metarank.fstore.cache

import ai.metarank.fstore.FeatureValueLoader.ItemFieldCache
import ai.metarank.fstore.Persistence.KVStore
import ai.metarank.model.{FeatureValue, Key, Timestamp}
import ai.metarank.model.FeatureValue.ScalarValue
import ai.metarank.model.Identifier.{ItemId, SessionId}
import ai.metarank.model.Key.FeatureName
import ai.metarank.model.Scalar.SString
import ai.metarank.model.Scope.{ItemScope, SessionScope}
import cats.effect.{Deferred, IO, Ref}
import cats.effect.unsafe.implicits.global
import java.util.concurrent.atomic.AtomicLong
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.duration.*

class RankItemFieldCacheTest extends AnyFlatSpec with Matchers {
  it should "cache only existing selected item fields until their configured lifetime elapses" in {
    val feature    = FeatureName("shared_author")
    val item       = Key(ItemScope(ItemId("p1")), feature)
    val missing    = Key(ItemScope(ItemId("p2")), feature)
    val session    = Key(SessionScope(SessionId("s1")), feature)
    val unselected = Key(ItemScope(ItemId("p1")), FeatureName("other"))
    val keys       = List(item, missing, session, unselected)
    val ticker     = new AtomicLong()
    val cache      = new ItemFieldCache(Set(feature), 10, 5.seconds, () => ticker.get())
    def value(key: Key, text: String): FeatureValue = ScalarValue(key, Timestamp.now, SString(text), 1.day)
    val initial = List(item, session, unselected).map(key => key -> value(key, "old")).toMap
    val updated = keys.map(key => key -> value(key, "new")).toMap

    val (first, second, refreshed, batches) = (for {
      state <- Ref.of[IO, Map[Key, FeatureValue]](initial)
      reads <- Ref.of[IO, List[List[Key]]](Nil)
      backend = new KVStore[Key, FeatureValue] {
        override def get(keys: List[Key]): IO[Map[Key, FeatureValue]] =
          reads.update(_ :+ keys) *> state.get.map(items => keys.flatMap(key => items.get(key).map(key -> _)).toMap)
        override def put(values: Map[Key, FeatureValue]): IO[Unit] = state.set(values)
      }
      first     <- cache.read(keys, backend, "initial")
      _         <- backend.put(updated)
      second    <- cache.read(keys, backend, "dependent")
      _         <- IO(ticker.set(6.seconds.toNanos))
      refreshed <- cache.read(keys, backend, "initial")
      batches   <- reads.get
    } yield (first, second, refreshed, batches)).unsafeRunSync()

    first shouldBe initial
    second shouldBe updated.updated(item, initial(item))
    refreshed shouldBe updated
    batches shouldBe List(keys, List(missing, session, unselected), keys)
  }

  it should "preserve a value cached by a concurrent read when an earlier read completes later" in {
    val feature = FeatureName("shared_author")
    val item    = Key(ItemScope(ItemId("p1")), feature)
    val cache   = new ItemFieldCache(Set(feature), 10, 5.seconds)
    val old     = ScalarValue(item, Timestamp.now, SString("old"), 1.day)
    val updated = ScalarValue(item, Timestamp.now, SString("updated"), 1.day)

    val cached = (for {
      firstStarted  <- Deferred[IO, Unit]
      completeFirst <- Deferred[IO, Unit]
      reads         <- Ref.of[IO, Int](0)
      backend = new KVStore[Key, FeatureValue] {
        override def get(keys: List[Key]): IO[Map[Key, FeatureValue]] =
          reads.getAndUpdate(_ + 1).flatMap {
            case 0 => firstStarted.complete(()) *> completeFirst.get.as(Map(item -> old))
            case _ => IO.pure(Map(item -> updated))
          }
        override def put(values: Map[Key, FeatureValue]): IO[Unit] = IO.unit
      }
      first  <- cache.read(List(item), backend, "initial").start
      _      <- firstStarted.get
      _      <- cache.read(List(item), backend, "initial").guarantee(completeFirst.complete(()).void)
      _      <- first.joinWithNever
      result <- cache.read(List(item), backend, "initial")
      count  <- reads.get
    } yield (result, count)).unsafeRunSync()

    cached shouldBe (Map(item -> updated), 2)
  }
}
