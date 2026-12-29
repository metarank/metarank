package ai.metarank.api.routes

import cats.effect.IO
import org.http4s.HttpRoutes
import org.http4s.dsl.io.*
import scala.concurrent.duration.*

case class HealthApi(healthcheck: IO[Unit]) {
  val routes = HttpRoutes.of[IO] {
    case GET -> Root / "live" => Ok()
    case GET -> Root / "health" =>
      healthcheck.attempt.map(_.isRight).timeoutTo(1.second, IO.pure(false)).flatMap {
        case true  => Ok()
        case false => ServiceUnavailable()
      }
  }
}
