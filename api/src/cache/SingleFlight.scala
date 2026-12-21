package wifihaven.api.cache

import zio.*

import java.util.concurrent.ConcurrentHashMap

/**
 * Per-key single-flight: concurrent callers for one key share one run of the computation instead of
 * each starting their own (#2012). The first caller to find no run in flight for a key starts one;
 * every caller, that one included, then awaits the run's result.
 *
 * The computation runs on its own daemon fiber, which completes the run's promise and then frees
 * the key. So interrupting a caller (a request whose client disconnected, say) stops only that
 * caller's wait. It neither fails the other callers with that interruption (#3077) nor leaves the
 * key registered with a promise nobody will complete (#3069). Registering the key and forking the
 * computation happen in one uninterruptible step, so a key is never registered without the fiber
 * that will free it.
 *
 * Every single-flight in the API goes through this class, so the two bugs above stay fixed in one
 * place; both were first fixed separately in hand-written copies.
 */
final class SingleFlight[K, V] {

  private val inFlight = new ConcurrentHashMap[K, Promise[Throwable, V]]()

  /**
   * Await the run for `key`, starting `compute` as that run if none is in flight. `onJoin` runs
   * when this caller joins a run already in flight instead of starting one.
   */
  def apply(key: K, onJoin: UIO[Unit] = ZIO.unit)(compute: => Task[V]): Task[V] =
    Promise.make[Throwable, V].flatMap { mine =>
      ZIO
        .uninterruptibleMask { restore =>
          ZIO.succeed(Option(inFlight.putIfAbsent(key, mine))).flatMap {
            case Some(theirs) => onJoin.as(theirs)
            case None         =>
              // Complete the promise before freeing the key: a caller that arrives in between
              // joins the finished run and gets its result instead of starting another run.
              restore(compute).exit
                .flatMap(exit => mine.done(exit) *> ZIO.succeed(inFlight.remove(key, mine)))
                .forkDaemon
                .as(mine)
          }
        }
        .flatMap(_.await)
    }
}
