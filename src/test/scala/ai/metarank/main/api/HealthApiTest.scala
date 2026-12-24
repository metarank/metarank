package ai.metarank.main.api

import ai.metarank.api.routes.HealthApi
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.http4s.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class HealthApiTest extends AnyFlatSpec with Matchers {
  it should "report liveness even when readiness fails" in {
    val api = HealthApi(IO.raiseError(new RuntimeException("store unavailable")))
    request(api, "/live") shouldBe Some(Status.Ok)
    request(api, "/health") shouldBe Some(Status.ServiceUnavailable)
  }

  it should "report readiness when the store responds" in {
    request(HealthApi(IO.unit), "/health") shouldBe Some(Status.Ok)
  }

  it should "bound the dependency check" in {
    request(HealthApi(IO.never), "/health") shouldBe Some(Status.ServiceUnavailable)
  }

  private def request(api: HealthApi, path: String): Option[Status] =
    api.routes(Request(uri = Uri.unsafeFromString(path))).value.unsafeRunSync().map(_.status)
}
