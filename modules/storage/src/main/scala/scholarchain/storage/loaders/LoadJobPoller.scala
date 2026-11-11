package scholarchain.storage.loaders

import scholarchain.storage.config.NeptuneSettings
import scholarchain.storage.ports.{GraphBulkLoader, LoadJobStatus, StorageError}
import scholarchain.storage.retry.{Retrier, RetryAttempt, Sleeper}

/**
 * Neptune loader job statuses (`overallStatus.status`). Only these three are treated as still
 * running; `LOAD_COMPLETED` is success; every other value, including one this code does not know,
 * is a terminal failure (fail closed). The list is UNVERIFIED (Phase 7 chunk C report).
 */
object LoaderStatus {
  val Completed = "LOAD_COMPLETED"
  val Pending: Set[String] = Set("LOAD_NOT_STARTED", "LOAD_IN_QUEUE", "LOAD_IN_PROGRESS")
}

/** How one load job ended, as far as the poller could see. */
sealed trait JobOutcome {
  def polls: Int
}

object JobOutcome {
  final case class Completed(status: LoadJobStatus, polls: Int) extends JobOutcome

  /** A terminal failure; `status.errors` holds the first page of the job's error log. */
  final case class Failed(status: LoadJobStatus, polls: Int, errorLogProblem: Option[String])
      extends JobOutcome

  /** The poll bound ran out while the job was still pending; the job may still be running. */
  final case class NotFinished(loadId: String, lastStatus: String, polls: Int) extends JobOutcome

  /** A status call failed permanently or exhausted its retries. */
  final case class StatusUnavailable(loadId: String, error: StorageError, polls: Int)
      extends JobOutcome
}

/**
 * Polls one load job at `poll-interval-ms` for at most `max-polls` status calls. Each status call
 * runs under the shared [[Retrier]] (transient errors only), and each retry is reported through
 * `onRetry` for the run ledger. On a terminal failure it fetches the first `errors-per-page`
 * error-log entries once.
 */
final class LoadJobPoller(
    loader: GraphBulkLoader,
    retrier: Retrier,
    sleeper: Sleeper,
    settings: NeptuneSettings
) {

  def await(loadId: String, onRetry: RetryAttempt => Unit): JobOutcome = {
    @annotation.tailrec
    def loop(poll: Int): JobOutcome =
      retrier.run("GetLoaderJobStatus", onRetry)(loader.status(loadId, false, 0)) match {
        case Left(e) => JobOutcome.StatusUnavailable(loadId, e, poll)
        case Right(s) if s.status == LoaderStatus.Completed => JobOutcome.Completed(s, poll)
        case Right(s) if LoaderStatus.Pending.contains(s.status) =>
          if (poll >= settings.maxPolls) JobOutcome.NotFinished(loadId, s.status, poll)
          else {
            sleeper.sleep(settings.pollIntervalMillis)
            loop(poll + 1)
          }
        case Right(s) =>
          retrier.run("GetLoaderJobStatus", onRetry)(
            loader.status(loadId, true, settings.errorsPerPage)
          ) match {
            case Right(withErrors) =>
              JobOutcome.Failed(
                s.copy(errors = withErrors.errors.take(settings.errorsPerPage)),
                poll,
                None
              )
            case Left(e) => JobOutcome.Failed(s, poll, Some(e.describe))
          }
      }
    loop(1)
  }
}
