package ai.metarank.fstore

import ai.metarank.FeatureMapping
import ai.metarank.util.analytics.Metrics
import com.github.benmanes.caffeine.cache.{Caffeine, Ticker}
import java.util.concurrent.TimeUnit
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters.*
import ai.metarank.feature.{BaseFeature, InteractedWithFeature}
import ai.metarank.fstore.Persistence.KVStore
import ai.metarank.model.Event.RankingEvent
import ai.metarank.model.Key.FeatureName
import ai.metarank.model.Scope.ItemScope
import ai.metarank.model.{FeatureValue, Key}
import cats.effect.IO

import scala.collection.mutable

object FeatureValueLoader {
  def fromStateBackend(
      mapping: FeatureMapping,
      ranking: RankingEvent,
      values: KVStore[Key, FeatureValue],
      subset: Set[FeatureName]
  ): IO[Map[Key, FeatureValue]] =
    load(mapping, ranking, subset, (keys, _) => values.get(keys), None)

  def forRanking(
      mapping: FeatureMapping,
      ranking: RankingEvent,
      values: KVStore[Key, FeatureValue],
      subset: Set[FeatureName],
      reusableItemFields: Set[FeatureName],
      cache: Option[ItemFieldCache]
  ): IO[Map[Key, FeatureValue]] =
    load(
      mapping,
      ranking,
      subset,
      (keys, batch) =>
        if (keys.isEmpty) IO.pure(Map.empty)
        else cache.fold(values.getForRanking(keys, batch))(_.read(keys, values, batch)),
      Some(reusableItemFields)
    )

  private def load(
      mapping: FeatureMapping,
      ranking: RankingEvent,
      subset: Set[FeatureName],
      read: (List[Key], String) => IO[Map[Key, FeatureValue]],
      reusableItemFields: Option[Set[FeatureName]]
  ): IO[Map[Key, FeatureValue]] =
    for {
      modelFeatures <- IO { mapping.features.filter(f => subset.contains(f.schema.name)) }
      keys1         <- IO { firstBatchKeys(modelFeatures, ranking) }
      state1        <- read(keys1, "initial")
      keys2 <- IO {
        val dependent = modelFeatures.flatMap(_.valueKeys2(ranking, state1)).distinct
        reusableItemFields.fold(dependent) { fields =>
          var overlap = 0
          val missing = dependent.filterNot { key =>
            val present = state1.contains(key)
            if (present) overlap += 1
            present && isItemField(key, fields)
          }
          Metrics.rankFeatureOverlap.inc(overlap.toDouble)
          Metrics.rankFeatureKeys.labelValues("dependent", "reused").inc((dependent.size - missing.size).toDouble)
          missing
        }
      }
      state2 <- read(keys2, "dependent")
    } yield state1 ++ state2

  private def isItemField(key: Key, fields: Set[FeatureName]): Boolean = key.scope match {
    case _: ItemScope => fields.contains(key.feature)
    case _            => false
  }

  final class ItemFieldCache(
      fields: Set[FeatureName],
      maxEntries: Int,
      ttl: FiniteDuration,
      ticker: Ticker = Ticker.systemTicker()
  ) {
    private val cache = Caffeine
      .newBuilder()
      .maximumSize(maxEntries.toLong)
      .expireAfterWrite(ttl.toNanos, TimeUnit.NANOSECONDS)
      .ticker(ticker)
      .build[Key, FeatureValue]()

    def read(keys: List[Key], values: KVStore[Key, FeatureValue], batch: String): IO[Map[Key, FeatureValue]] =
      for {
        cached <- IO(cache.getAllPresent(keys.iterator.filter(isItemField(_, fields)).toList.asJava).asScala.toMap)
        _      <- IO(Metrics.rankFeatureKeys.labelValues(batch, "cache").inc(cached.size.toDouble))
        missing = if (cached.isEmpty) keys else keys.filterNot(cached.contains)
        loaded <- if (missing.isEmpty) IO.pure(Map.empty[Key, FeatureValue]) else values.getForRanking(missing, batch)
        _ <- IO(loaded.foreach { case (key, value) =>
          if (isItemField(key, fields)) cache.asMap().putIfAbsent(key, value)
        })
      } yield cached ++ loaded
  }

  private def firstBatchKeys(features: List[BaseFeature], ranking: RankingEvent): List[Key] = {
    val seenItemFields  = mutable.HashSet.empty[FeatureName]
    lazy val candidates = ranking.items.toList.iterator.map(_.id).distinct.map(ItemScope(_)).toList
    features.iterator
      .flatMap {
        case feature: InteractedWithFeature => feature.firstBatchKeys(ranking, candidates, seenItemFields.add)
        case feature                        => feature.valueKeys(ranking).iterator
      }
      .distinct
      .toList
  }
}
