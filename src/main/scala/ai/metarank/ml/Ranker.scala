package ai.metarank.ml

import ai.metarank.FeatureMapping
import ai.metarank.config.ApiConfig.ItemFieldCacheConfig
import ai.metarank.feature.InteractedWithFeature
import ai.metarank.fstore.FeatureValueLoader.ItemFieldCache
import ai.metarank.flow.ClickthroughQuery
import ai.metarank.fstore.{FeatureValueLoader, Persistence}
import ai.metarank.fstore.Persistence.ModelName
import ai.metarank.api.routes.RankApi.{ModelError, RankResponse}
import ai.metarank.model.Event.RankingEvent
import ai.metarank.api.routes.RankApi.RankResponse.{ItemScoreValues, StateValues}
import ai.metarank.feature.BaseFeature.ValueMode
import ai.metarank.ml.Model.RankModel
import ai.metarank.ml.Predictor.{RankPredictor, RecommendPredictor}
import ai.metarank.model.{FeatureValue, ItemValue, Key}
import ai.metarank.ml.Ranker.QueryValues
import ai.metarank.ml.rank.LambdaMARTRanker.LambdaMARTPredictor
import ai.metarank.ml.rank.NoopRanker.{NoopModel, NoopPredictor}
import ai.metarank.ml.rank.QueryRequest
import ai.metarank.ml.rank.ShuffleRanker.{ShuffleModel, ShufflePredictor}
import ai.metarank.model.Key.FeatureName
import ai.metarank.model.ScopeType.ItemScopeType
import ai.metarank.util.{KendallCorrelation, Logging}
import cats.effect.{IO, Resource}
import io.github.metarank.ltrlib.model.{DatasetDescriptor, Query}

case class Ranker(mapping: FeatureMapping, store: Persistence, itemFieldCache: Option[ItemFieldCache] = None)
    extends Logging {
  private val reusableItemFields = Ranker.interactedWithItemFields(mapping).map(_._2).toSet

  def rerank(request: RankingEvent, modelName: String, explain: Boolean, silent: Boolean): IO[RankResponse] =
    for {
      start <- IO { System.currentTimeMillis() }
      predictor <- mapping.models.get(modelName) match {
        case Some(existing: RankPredictor[?, ?]) => IO.pure(existing)
        case Some(existing: RecommendPredictor[?, ?]) =>
          val otherRankModels = mapping.models.values.collect { case predictor: RankPredictor[?, ?] =>
            predictor.name
          }
          IO.raiseError(
            ModelError(
              s"""Received a 'rank' request for a model $modelName, which is a recommender (not a ranker model).
                 |Have you tried other ranker models like $otherRankModels?""".stripMargin
            )
          )
        case None => IO.raiseError(ModelError(s"model $modelName is not configured"))
      }
      prediction <- loadModel(predictor, modelName).use { model =>
        for {
          query <- predictor match {
            case LambdaMARTPredictor(_, config, desc) =>
              makeQuery(request, desc, config.features.toList.toSet, silent = silent)
            case _ => makeQuery(request, DatasetDescriptor(Map.empty, Nil, 0), Set.empty, silent = silent)
          }
          stateTook <- IO(System.currentTimeMillis())
          scores    <- model.predict(QueryRequest(request, query.query))
        } yield (query, stateTook, scores)
      }
      (queryValues, stateTook, scores) = prediction
      result <- explain match {
        case true =>
          IO {
            queryValues.values
              .zip(scores.items.toList)
              .map(x => ItemScoreValues(x._1.id, x._2.score, Some(x._1.values)))
              .sortBy(-_.score)
          }
        case false =>
          IO {
            queryValues.values
              .zip(scores.items.toList)
              .map(x => ItemScoreValues(x._1.id, x._2.score, None))
              .sortBy(-_.score)
          }
      }
      _ <- IO.whenA(!silent)(IO {
        val total = System.currentTimeMillis() - start
        logger.info(s"rank model=$modelName candidates=${result.size} state=${stateTook - start}ms, total=${total}ms")
        if (logger.isDebugEnabled) {
          val items   = result.iterator.map(is => s"${is.item.value}=${String.format("%.2f", is.score)}").mkString(",")
          val kendall = KendallCorrelation(request.items.map(_.id).toList, result.map(_.item).toList)
          logger.debug(s"response: krr=$kendall user=${request.user.getOrElse("")} items=$items")
        }
      })

    } yield {
      RankResponse(
        state = Option.when(explain)(StateValues(queryValues.state.values.toList)),
        items = result,
        took = System.currentTimeMillis() - start
      )
    }

  private def loadModel(pred: Predictor[?, ?, ?], name: String): Resource[IO, RankModel] = pred match {
    case lm: LambdaMARTPredictor =>
      store.models.get(ModelName(name), lm).flatMap {
        case Some(s) => Resource.pure(s)
        case None    => Resource.eval(IO.raiseError(ModelError(s"model scorer $name is not yet trained")))
      }
    case p: NoopPredictor    => Resource.pure(NoopModel(pred.name, p.config))
    case p: ShufflePredictor => Resource.pure(ShuffleModel(pred.name, p.config))
    case other               => Resource.eval(IO.raiseError(ModelError(s"model type $other not supported")))
  }

  def makeQuery(request: RankingEvent, ds: DatasetDescriptor, modelFeatures: Set[FeatureName], silent: Boolean) = for {
    state <- store.withRankingValues(values =>
      FeatureValueLoader.forRanking(mapping, request, values, modelFeatures, reusableItemFields, itemFieldCache)
    )
    itemFeatureValues <- IO.fromEither(
      ItemValue.fromState(request, state, mapping, ValueMode.OnlineInference, modelFeatures)
    )
    query <- IO { ClickthroughQuery(itemFeatureValues, request.id.value, ds) }
    _ <- IO.whenA(!silent && logger.isDebugEnabled)(
      debug(s"generated query ${query.group} size=${query.columns}x${query.rows}")
    )
  } yield {
    QueryValues(query, itemFeatureValues, state)
  }
}

object Ranker {
  def withItemFieldCache(mapping: FeatureMapping, store: Persistence, config: Option[ItemFieldCacheConfig]): Ranker = {
    val cache = config.map { value =>
      val configured = interactedWithItemFields(mapping).filter { case (field, _) => value.fields.contains(field) }
      new ItemFieldCache(configured.map(_._2).toSet, value.maxEntries, value.ttl)
    }
    Ranker(mapping, store, cache)
  }

  private def interactedWithItemFields(mapping: FeatureMapping) = {
    val itemWriters = mapping.features.iterator
      .flatMap(_.states)
      .filter(_.scope == ItemScopeType)
      .toList
      .groupMapReduce(_.name)(_ => 1)(_ + _)
    mapping.features.iterator
      .collect { case feature: InteractedWithFeature => feature }
      .flatMap(_.itemFieldNames)
      .filter { case (_, name) => itemWriters.get(name).contains(1) }
  }

  case class QueryValues(query: Query, values: List[ItemValue], state: Map[Key, FeatureValue])
}
