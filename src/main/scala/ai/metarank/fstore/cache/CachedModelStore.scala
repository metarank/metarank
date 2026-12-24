package ai.metarank.fstore.cache

import ai.metarank.config.ModelConfig
import ai.metarank.fstore.Persistence.{ModelName, ModelSource, ModelStore}
import ai.metarank.ml.{Context, Model, Predictor}
import ai.metarank.util.Logging
import cats.effect.{Deferred, IO, Resource}
import com.github.benmanes.caffeine.cache.Ticker
import com.github.blemale.scaffeine.{Cache, Scaffeine}

import java.util.concurrent.{Executor, ForkJoinPool}
import scala.concurrent.duration.*
import scala.util.control.NonFatal

final class CachedModelStore(
    slow: ModelSource,
    ticker: Ticker = Ticker.systemTicker(),
    size: Int = 32,
    expire: FiniteDuration = 1.hour,
    executor: Executor = ForkJoinPool.commonPool()
) extends ModelStore {
  import CachedModelStore.*

  private val cache: Cache[ModelName, Entry] = Scaffeine()
    .ticker(ticker)
    .executor(executor)
    .maximumSize(size)
    .expireAfterAccess(expire)
    .removalListener((_: ModelName, entry: Entry, _) => entry.retire())
    .build[ModelName, Entry]()
  private val entries = cache.asMap()

  def invalidate(key: ModelName): Unit = cache.invalidate(key)
  def invalidateAll(): Unit            = cache.invalidateAll()

  override def put(value: Model[?]): IO[Unit] =
    IO.uncancelable { _ =>
      (IO.defer(slow.save(value)) *> IO(invalidate(ModelName(value.name))))
        .guarantee(IO.blocking(close(value)))
    }

  override def get[C <: ModelConfig, T <: Context, M <: Model[T]](
      key: ModelName,
      pred: Predictor[C, T, M]
  ): Resource[IO, Option[M]] = {
    val findOrLoad = IO(cache.getIfPresent(key)).flatMap {
      case Some(entry) => IO.pure(entry)
      case None =>
        newEntry.flatMap { pending =>
          IO(entries.putIfAbsent(key, pending)).flatMap {
            case Some(entry) => IO.pure(entry)
            case None =>
              slow
                .load(key, pred)
                .attempt
                .flatMap { result =>
                  pending.complete(result) *>
                    IO.whenA(result.toOption.flatten.isEmpty)(IO(entries.remove(key, pending)).void)
                }
                .as(pending)
          }
        }
    }

    Resource
      .makeFull[IO, Option[(Entry, M)]] { poll =>
        def borrow: IO[Option[(Entry, M)]] = findOrLoad.flatMap { entry =>
          poll(entry.ready.get).rethrow.flatMap {
            case None => IO.pure(None)
            case Some(model) =>
              IO(entry.acquire()).flatMap {
                case true  => IO.pure(Some(entry -> model.asInstanceOf[M]))
                case false => borrow
              }
          }
        }
        borrow
      }(_.fold(IO.unit) { case (entry, _) =>
        IO(entry.release()).flatMap(_.fold(IO.unit)(model => IO.blocking(close(model))))
      })
      .map(_.map(_._2))
  }
}

object CachedModelStore extends Logging {
  private type Loaded = Either[Throwable, Option[Model[?]]]

  private def newEntry: IO[Entry] = Deferred[IO, Loaded].map(new Entry(_))

  // A removed entry can outlive its cache key while requests still use its native model.
  private final class Entry(val ready: Deferred[IO, Loaded]) {
    private var model: Option[Model[?]] = None
    private var users                   = 0
    private var retired                 = false

    def complete(result: Loaded): IO[Unit] =
      IO {
        synchronized {
          val loaded = result.toOption.flatten
          if (retired) loaded
          else {
            model = loaded
            None
          }
        }
      }.flatMap(unused => unused.fold(IO.unit)(value => IO.blocking(close(value)))) *>
        ready.complete(result).void

    def acquire(): Boolean = synchronized {
      if (retired) false
      else {
        users += 1
        true
      }
    }

    def release(): Option[Model[?]] = synchronized {
      users -= 1
      takeRetired()
    }

    def retire(): Unit = {
      val unused = synchronized {
        retired = true
        takeRetired()
      }
      unused.foreach(close)
    }

    private def takeRetired(): Option[Model[?]] =
      if (retired && users == 0) {
        val unused = model
        model = None
        unused
      } else None
  }

  private def close(model: Model[?]): Unit =
    try model.close()
    catch {
      case NonFatal(err) => logger.warn(s"cannot close model ${model.name}", err)
    }
}
