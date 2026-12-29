package ai.metarank.fstore.redis

import ai.metarank.fstore.Persistence.KVStore
import ai.metarank.model.{FeatureValue, Key}
import ai.metarank.util.Logging
import cats.effect.{FiberIO, IO, Ref, Resource}
import cats.effect.std.Supervisor
import cats.syntax.foldable.*
import cats.syntax.traverse.*
import io.lettuce.core.{RedisCommandExecutionException, RedisConnectionException, RedisException}

import java.net.{InetAddress, UnknownHostException}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

final class RedisRankReaders private (readers: Ref[IO, Map[InetAddress, RedisKVStore[Key, FeatureValue]]]) {
  private val next = new AtomicInteger()

  private[redis] def read[A](primary: KVStore[Key, FeatureValue])(load: KVStore[Key, FeatureValue] => IO[A]): IO[A] =
    readers.get.flatMap { current =>
      val connected = current.valuesIterator.filter(_.client.readerConn.isOpen).toVector
      if (connected.isEmpty) load(primary)
      else {
        val replica = connected(Math.floorMod(next.getAndIncrement(), connected.size))
        load(replica).recoverWith {
          case error if RedisRankReaders.replicaUnavailable(error) => load(primary)
        }
      }
    }
}

object RedisRankReaders extends Logging {
  private val interval = 5.seconds

  private[redis] def create(
      host: String,
      connect: InetAddress => Resource[IO, RedisKVStore[Key, FeatureValue]]
  ): Resource[IO, RedisRankReaders] = for {
    readers    <- Resource.eval(Ref.of[IO, Map[InetAddress, RedisKVStore[Key, FeatureValue]]](Map.empty))
    supervisor <- Supervisor[IO]
    _ <- {
      def watch(address: InetAddress): IO[Unit] =
        connect(address)
          .use[Unit] { values =>
            val info = IO.fromCompletableFuture(IO(values.client.reader.info("replication").toCompletableFuture))
            (info.attempt.flatMap { result =>
              readers.update { current =>
                if (result.exists(isReadyReplica)) current.updated(address, values)
                else current - address
              }
            } *> IO.sleep(interval)).foreverM.guarantee(readers.update(_ - address))
          }
          .handleErrorWith(err =>
            warn(s"cannot open rank read connection to $host at ${address.getHostAddress}: ${err.getMessage}")
          )
          .flatMap(_ => IO.sleep(interval) *> watch(address))

      val resolve = IO.blocking(InetAddress.getAllByName(host).toSet).recover { case _: UnknownHostException =>
        Set.empty[InetAddress]
      }

      def refresh(watchers: Map[InetAddress, FiberIO[Unit]]): IO[Unit] =
        resolve.flatMap { addresses =>
          val removed = watchers.keySet -- addresses
          (addresses -- watchers.keySet).toList
            .traverse(address => supervisor.supervise(watch(address)).map(address -> _))
            .flatMap { started =>
              removed.toList.traverse_(address => watchers(address).cancel) *>
                IO.sleep(interval) *> refresh((watchers -- removed) ++ started)
            }
        }

      refresh(Map.empty).background
    }
  } yield new RedisRankReaders(readers)

  private[redis] def isReadyReplica(info: String): Boolean = {
    val lines = info.linesIterator.toSet
    lines.contains("role:slave") && lines.contains("master_link_status:up") &&
    lines.contains("master_sync_in_progress:0")
  }

  private[redis] def replicaUnavailable(error: Throwable): Boolean = error match {
    case _: RedisConnectionException => true
    case e: RedisCommandExecutionException =>
      Option(e.getMessage).exists(message => message.startsWith("MASTERDOWN ") || message.startsWith("LOADING "))
    case e: RedisException =>
      e.getMessage match {
        case "Connection is closed" | "Connection closed" | "Connection disconnected" |
            "Currently not connected. Commands are rejected." =>
          true
        case _ => false
      }
    case _ => false
  }
}
