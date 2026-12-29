package ai.metarank.util.analytics

import cats.effect.IO
import io.prometheus.metrics.core.metrics.{Counter, Histogram, Summary}

object Metrics {
  lazy val requests =
    Counter.builder().name("metarank_rank_requests").help("Number of /rank requests").labelNames("model").register()

  lazy val rankRejections = Counter
    .builder()
    .name("metarank_rank_rejections")
    .help("Rank requests rejected by the concurrency limit or deadline")
    .labelNames("reason")
    .register()

  lazy val rankFeatureKeys = Counter
    .builder()
    .name("metarank_rank_feature_keys")
    .help("Rank feature keys sent to Redis, reused within a request or served from local cache")
    .labelNames("batch", "source")
    .register()

  lazy val rankFeatureOverlap = Counter
    .builder()
    .name("metarank_rank_feature_batch_overlap")
    .help("Dependent feature keys already returned by the first batch")
    .register()

  lazy val rankRedisPayload = Counter
    .builder()
    .name("metarank_rank_redis_payload_bytes")
    .help("Encoded rank feature key and value payload bytes, excluding RESP framing")
    .labelNames("batch", "direction")
    .register()

  lazy val rankRedisBatchTime = Histogram
    .builder()
    .name("metarank_rank_redis_batch_duration_seconds")
    .help("Rank feature waits for Lettuce and application decoding")
    .labelNames("batch", "stage")
    .classicOnly()
    .classicUpperBounds(0.001, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 3.0)
    .register()

  def timeRankRedis[A](batch: Option[String], stage: String)(effect: IO[A]): IO[A] = batch.fold(effect) { label =>
    IO.monotonic.flatMap { start =>
      effect.guarantee(IO.monotonic.flatMap { end =>
        IO(rankRedisBatchTime.labelValues(label, stage).observe((end - start).toNanos / 1e9))
      })
    }
  }

  lazy val events =
    Counter.builder().name("metarank_feedback_events").help("Number of feedback events received").register()

  lazy val requestLatency = Summary
    .builder()
    .name("metarank_rank_latency_seconds")
    .help("rank endpoint latency")
    .labelNames("model")
    .maxAgeSeconds(600)
    .quantile(0.5, 0.01)
    .quantile(0.8, 0.01)
    .quantile(0.9, 0.01)
    .quantile(0.95, 0.01)
    .quantile(0.98, 0.001)
    .quantile(0.99, 0.001)
    .register()

}
