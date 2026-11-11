package scholarchain.storage.ports

/**
 * A store-neutral failure of one storage operation. Adapters map their SDK exceptions to these
 * cases; loaders and the retry component only ever see this type.
 *
 * Only [[StorageError.Transient]] is retried (see `scholarchain.storage.retry.Retrier`). Every
 * other case is final for the attempt that produced it.
 */
sealed trait StorageError {
  def operation: String
  def message: String
  def transient: Boolean = false
  def describe: String = s"${getClass.getSimpleName}($operation): $message"
}

object StorageError {

  /** Throttling, a 5xx response, a timeout, or a network failure. Safe to retry. */
  final case class Transient(operation: String, message: String) extends StorageError {
    override def transient: Boolean = true
  }

  /** A conditional write found that the object already exists (HTTP 412). */
  final case class PreconditionFailed(operation: String, message: String) extends StorageError

  /** The object, upload, or item does not exist. */
  final case class NotFound(operation: String, message: String) extends StorageError

  /** The store rejected the body because it does not match the declared checksum. */
  final case class Integrity(operation: String, message: String) extends StorageError

  /**
   * The stored content breaks the format its producer documented (for example a JSON Lines file
   * with a malformed line, a byte order mark, a carriage return, or no final newline). Final: the
   * same bytes would fail again.
   */
  final case class Malformed(operation: String, message: String) extends StorageError

  /** Any other failure (access denied, invalid request, oversized input, unknown errors). */
  final case class Permanent(operation: String, message: String) extends StorageError

  /** A transient failure that persisted for the whole bounded attempt budget. */
  final case class RetriesExhausted(operation: String, attempts: Int, last: StorageError)
      extends StorageError {
    def message: String = s"gave up after $attempts attempts; last error: ${last.describe}"
  }
}
