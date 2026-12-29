package ai.metarank.fstore.redis

import io.lettuce.core.{RedisCommandExecutionException, RedisCommandTimeoutException, RedisException}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class RedisRankReadersTest extends AnyFlatSpec with Matchers {
  private val connected = "role:slave\r\nmaster_link_status:up\r\nmaster_sync_in_progress:0\r\n"

  it should "use only connected replicas out of full synchronization" in {
    RedisRankReaders.isReadyReplica(connected) shouldBe true
    RedisRankReaders.isReadyReplica("role:master\r\nconnected_slaves:2\r\n") shouldBe false
    RedisRankReaders.isReadyReplica(connected.replace("status:up", "status:down")) shouldBe false
    RedisRankReaders.isReadyReplica(connected.replace("progress:0", "progress:1")) shouldBe false
  }

  it should "retry a disconnected in-flight read without retrying a timed-out command" in {
    RedisRankReaders.replicaUnavailable(new RedisException("Connection disconnected")) shouldBe true
    RedisRankReaders.replicaUnavailable(new RedisException("Connection closed")) shouldBe true
    RedisRankReaders.replicaUnavailable(new RedisCommandExecutionException("MASTERDOWN Link is down")) shouldBe true
    RedisRankReaders.replicaUnavailable(new RedisCommandTimeoutException("Command timed out")) shouldBe false
  }
}
