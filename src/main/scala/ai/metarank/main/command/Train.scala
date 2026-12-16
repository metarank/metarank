package ai.metarank.main.command

import ai.metarank.FeatureMapping
import ai.metarank.config.{Config, ModelConfig}
import ai.metarank.fstore.{TrainStore, Persistence}
import ai.metarank.fstore.memory.MemPersistence
import ai.metarank.main.CliArgs.TrainArgs
import ai.metarank.ml.{Context, Model, Predictor}
import ai.metarank.ml.rank.LambdaMARTRanker.{LambdaMARTModel, LambdaMARTPredictor}
import ai.metarank.model.{TrainResult, TrainValues}
import ai.metarank.model.TrainResult.FeatureStatus
import ai.metarank.util.Logging
import cats.effect.IO
import cats.effect.kernel.Resource
import cats.implicits.*

object Train extends Logging {
  def run(
      conf: Config,
      storeResource: Resource[IO, Persistence],
      ctsResource: Resource[IO, TrainStore],
      mapping: FeatureMapping,
      args: TrainArgs
  ): IO[Unit] = {
    storeResource.use(store => {
      ctsResource.use(cts => {
        for {
          models <- args.model match {
            case Some(modelName) =>
              IO.fromOption(mapping.models.get(modelName).map(m => modelName -> m))(
                new Exception(
                  s"Model '$modelName' is not defined in config (possible values: ${mapping.models.keys.toList.mkString(", ")})"
                )
              ).map(x => Map(x._1 -> x._2))
            case None => info(s"Training all models: ${mapping.models.keys.toList}") *> IO.pure(mapping.models)
          }
          _ <- store match {
            case MemPersistence(_) =>
              IO.raiseError(
                new Exception(
                  """=======
                    |You're using an in-mem persistence and invoked a train sub-command.
                    |In-mem persistence is not actually persisting anything between metarank invocations,
                    |so it has zero saved click-through records for model training.
                    |
                    |You probably need to enable redis persistence in the config file, or use
                    |a standalone mode (which imports data and trains ML model within a single
                    |JVM process)
                    |=======""".stripMargin
                )
              )
            case _ => IO.unit
          }
          _ <- trainAll(store, cts, models.values.toList)
        } yield {
          logger.info("Training finished")
        }
      })
    })
  }

  type AnyPredictor = Predictor[? <: ModelConfig, ?, ? <: Model[? <: Context]]

  // A predictor together with the train data it has prepared for itself
  private class Prepared(val predictor: AnyPredictor)(val data: predictor.TrainData)

  def train(store: Persistence, cts: TrainStore, predictor: AnyPredictor): IO[TrainResult] =
    prepare(predictor, cts.getall()).flatMap(data => trainAndStore(store, new Prepared(predictor)(data)))

  // Reads the train store once: every predictor prepares its own train data from the same pass.
  // Training itself is sequential, as a booster already takes all the cores.
  def trainAll(store: Persistence, cts: TrainStore, predictors: List[AnyPredictor]): IO[Map[String, TrainResult]] =
    predictors match {
      case Nil => IO.pure(Map.empty)
      case _ =>
        for {
          prepared <- cts.getall().broadcastThrough(predictors.map(preparePipe)*).compile.toList
          byName = prepared.map(p => p.predictor.name -> p).toMap
          results <- predictors
            .flatMap(p => byName.get(p.name))
            .traverse(p => trainAndStore(store, p).map(result => p.predictor.name -> result))
        } yield {
          results.toMap
        }
    }

  // The selector is applied here, and only here: it may be a random sample, so each predictor
  // has to see every clickthrough judged exactly once.
  def prepare(predictor: AnyPredictor, data: fs2.Stream[IO, TrainValues]): IO[predictor.TrainData] =
    predictor.prepare(data.filter(tv => predictor.config.selector.accept(tv)))

  private def preparePipe(predictor: AnyPredictor): fs2.Pipe[IO, TrainValues, Prepared] =
    in => fs2.Stream.eval(prepare(predictor, in).map(data => new Prepared(predictor)(data)))

  private def trainAndStore(store: Persistence, prepared: Prepared): IO[TrainResult] = for {
    model <- prepared.predictor.train(prepared.data)
    weights = (model, prepared.predictor) match {
      case (m: LambdaMARTModel, p: LambdaMARTPredictor) =>
        m.weights(p.desc).map { case (name, w) => FeatureStatus(name, w) }
      case _ => Nil
    }
    _ <- store.models.put(model)
    _ <- store.sync
    _ <- info(s"model uploaded to store")
  } yield {
    weights.foreach(fs => logger.info(fs.asPrintString))
    TrainResult(weights.toList)
  }

}
