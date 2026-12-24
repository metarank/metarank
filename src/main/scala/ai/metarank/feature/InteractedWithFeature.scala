package ai.metarank.feature

import ai.metarank.feature.InteractedWithFeature.InteractedWithSchema
import ai.metarank.feature.BaseFeature.{ItemFeature, ValueMode}
import ai.metarank.fstore.Persistence
import ai.metarank.model.Dimension.VectorDim
import ai.metarank.model.Event.{InteractionEvent, ItemEvent, RankItem}
import ai.metarank.model.Feature.BoundedListFeature.BoundedListConfig
import ai.metarank.model.Feature.FeatureConfig
import ai.metarank.model.Feature.ScalarFeature.ScalarConfig
import ai.metarank.model.FeatureValue.{BoundedListValue, ScalarValue}
import ai.metarank.model.Field.{StringField, StringListField}
import ai.metarank.model.FieldName.EventType
import ai.metarank.model.MValue.VectorValue
import ai.metarank.model.{
  Event,
  FeatureKey,
  FeatureSchema,
  FeatureValue,
  Field,
  FieldName,
  Key,
  MValue,
  ScopeType,
  Write
}
import ai.metarank.model.Identifier.*
import ai.metarank.model.Key.FeatureName
import ai.metarank.model.Scalar.{SString, SStringList}
import ai.metarank.model.Scope.{ItemScope, SessionScope, UserScope}
import ai.metarank.model.ScopeType.{ItemScopeType, SessionScopeType, UserScopeType}
import ai.metarank.model.Write.{Append, Put}
import ai.metarank.util.Logging
import cats.effect.IO
import io.circe.{Decoder, Encoder}
import io.circe.generic.semiauto.{deriveDecoder, deriveEncoder}

import scala.concurrent.duration.*
import scala.concurrent.duration.FiniteDuration

case class InteractedWithFeature(schema: InteractedWithSchema, sharedFields: Map[String, ScalarConfig] = Map.empty)
    extends ItemFeature
    with Logging {
  override val dim: VectorDim = VectorDim(schema.field.size)

  // stores last interactions of customer
  val interactions = BoundedListConfig(
    scope = schema.scope,
    name = FeatureName(schema.name.value + s"_interactions"),
    count = schema.count.getOrElse(100),
    duration = schema.duration.getOrElse(24.hours),
    refresh = schema.refresh.getOrElse(0.seconds),
    ttl = schema.ttl.getOrElse(90.days)
  )

  private val ownFields = schema.field
    .map(field =>
      field.field -> ScalarConfig(
        scope = ItemScopeType,
        name = FeatureName(schema.name.value + s"_${field.field}"),
        refresh = schema.refresh.getOrElse(0.seconds),
        ttl = schema.ttl.getOrElse(90.days)
      )
    )
    .toMap
  private val writtenFields = ownFields.filterNot { case (field, _) => sharedFields.contains(field) }
  private val fields = ownFields.map { case (field, config) =>
    field -> sharedFields.getOrElse(field, config)
  }
  private val scoringFields                = fields.valuesIterator.map(_.name).toArray
  override val states: List[FeatureConfig] = List(interactions) ++ writtenFields.values.toList

  override def writes(event: Event, store: Persistence): IO[Iterable[Write]] =
    event match {
      case item: ItemEvent =>
        IO {
          for {
            field         <- item.fields
            scalarFeature <- writtenFields.get(field.name)
            stringValues = field match {
              case Field.StringField(_, value)     => List(value)
              case Field.StringListField(_, value) => value
              case _                               => Nil
            }
          } yield {
            Put(
              key = Key(ItemScope(item.item), scalarFeature.name),
              ts = event.timestamp,
              value = SStringList(stringValues)
            )
          }
        }
      case int: InteractionEvent if int.`type` == schema.interaction =>
        IO {
          for {
            key <- makeVisitorKey(int.user, int.session)
          } yield {
            Append(key, SString(int.item.value), int.timestamp)
          }
        }
      case _ => IO.pure(Nil)
    }

  private[metarank] def itemFieldNames = fields.iterator.map { case (field, config) =>
    FieldName(FieldName.EventType.Item, field) -> config.name
  }

  override def valueKeys(event: Event.RankingEvent): Iterable[Key] = {
    lazy val candidates = event.items.toList.map(item => ItemScope(item.id))
    firstBatchKeys(event, candidates, _ => true).toList
  }

  private[metarank] def firstBatchKeys(
      event: Event.RankingEvent,
      candidates: => List[ItemScope],
      includeItemField: FeatureName => Boolean
  ): Iterator[Key] =
    makeVisitorKey(event.user, event.session).iterator ++
      fields.valuesIterator.map(_.name).filter(includeItemField).flatMap { field =>
        candidates.iterator.map(scope => Key(scope, field))
      }

  override def valueKeys2(event: Event.RankingEvent, features: Map[Key, FeatureValue]): Iterable[Key] = for {
    visitorKey      <- makeVisitorKey(event.user, event.session).toSeq
    interactedItems <- features.get(visitorKey).toSeq
    item <- interactedItems match {
      case BoundedListValue(_, _, values, _) => values.map(_.value).collect { case SString(id) => id }
      case _                                 => Nil
    }
    (_, itemFieldFeature) <- fields
  } yield {
    Key(ItemScope(ItemId(item)), itemFieldFeature.name)
  }

  private def makeVisitorKey(user: Option[UserId], session: Option[SessionId]) = schema.scope match {
    case SessionScopeType => session.map(s => Key(SessionScope(s), interactions.name))
    case UserScopeType    => user.map(u => Key(UserScope(u), interactions.name))
    case _                => None
  }

  override def value(request: Event.RankingEvent, features: Map[Key, FeatureValue], id: RankItem): MValue = ???

  override def values(request: Event.RankingEvent, features: Map[Key, FeatureValue], mode: ValueMode): List[MValue] = {
    val history = makeVisitorKey(request.user, request.session).flatMap(features.get) match {
      case Some(BoundedListValue(_, _, values, _)) =>
        values.collect { case BoundedListValue.TimeValue(_, SString(id)) => ItemScope(ItemId(id)) }
      case _ => Nil
    }

    def fieldValues(scope: ItemScope, field: FeatureName): List[String] =
      features.get(Key(scope, field)) match {
        case Some(ScalarValue(_, _, SStringList(values), _)) => values
        case _                                               => Nil
      }

    val visitorFields = scoringFields.map { field =>
      history.flatMap(scope => fieldValues(scope, field)).groupMapReduce(identity)(_ => 1)(_ + _)
    }

    request.items.toList.map { item =>
      val scope        = ItemScope(item.id)
      val intersection = new Array[Double](scoringFields.length)
      var index        = 0
      while (index < scoringFields.length) {
        val counts = visitorFields(index)
        if (counts.nonEmpty) {
          var score  = 0.0
          var values = fieldValues(scope, scoringFields(index))
          while (values.nonEmpty) {
            score += counts.getOrElse(values.head, 0)
            values = values.tail
          }
          intersection(index) = score
        }
        index += 1
      }
      VectorValue(schema.name, intersection, dim)
    }
  }

}

object InteractedWithFeature {
  import ai.metarank.util.DurationJson.given

  def shareItemFields(features: List[BaseFeature]): List[BaseFeature] = {
    def fieldPolicy(field: String, config: ScalarConfig) = (field, config.ttl, config.refresh)

    val keyCounts  = features.flatMap(_.states).groupMapReduce(c => FeatureKey(c.scope, c.name))(_ => 1)(_ + _)
    val itemFields = features.collect { case feature: InteractedWithFeature => feature.ownFields.toList }.flatten
    val sources = itemFields.groupMap { case (field, config) => fieldPolicy(field, config) }(_._2).collect {
      case (policy, configs) if configs.forall(c => keyCounts.get(FeatureKey(c.scope, c.name)).contains(1)) =>
        policy -> configs.head
    }

    features.map {
      case feature: InteractedWithFeature =>
        val shared = feature.ownFields.flatMap { case (field, config) =>
          sources.get(fieldPolicy(field, config)).filterNot(_ == config).map(field -> _)
        }
        feature.copy(sharedFields = shared)
      case feature => feature
    }
  }

  case class InteractedWithSchema(
      name: FeatureName,
      interaction: String,
      field: List[FieldName],
      scope: ScopeType,
      count: Option[Int],
      duration: Option[FiniteDuration],
      refresh: Option[FiniteDuration] = None,
      ttl: Option[FiniteDuration] = None
  ) extends FeatureSchema {
    override def create(): IO[BaseFeature] = IO.pure(InteractedWithFeature(this))
  }

  given interWithDecoder: Decoder[InteractedWithSchema] = Decoder.instance(c =>
    for {
      name        <- c.downField("name").as[FeatureName]
      interaction <- c.downField("interaction").as[String]
      fields <- c.downField("field").as[FieldName] match {
        case Left(_)      => c.downField("field").as[List[FieldName]]
        case Right(value) => Right(List(value))
      }
      scope    <- c.downField("scope").as[ScopeType]
      count    <- c.downField("count").as[Option[Int]]
      duration <- c.downField("duration").as[Option[FiniteDuration]]
      refresh  <- c.downField("refresh").as[Option[FiniteDuration]]
      ttl      <- c.downField("ttl").as[Option[FiniteDuration]]
    } yield {
      InteractedWithSchema(name, interaction, fields, scope, count, duration, refresh, ttl)
    }
  )
  deriveDecoder[InteractedWithSchema]
    .ensure(onlyItem, "can only be applied to item fields")
    .ensure(onlyUserSession, "can only be scoped to user/session")
    .withErrorMessage("cannot parse a feature definition of type 'interacted_with'")

  given interWithEncoder: Encoder[InteractedWithSchema] = deriveEncoder

  def onlyItem(schema: InteractedWithSchema) = schema.field.forall(f =>
    f.event match {
      case EventType.Item => true
      case _              => false
    }
  )

  def onlyUserSession(schema: InteractedWithSchema) = schema.scope match {
    case ScopeType.UserScopeType    => true
    case ScopeType.SessionScopeType => true
    case _                          => false
  }
}
