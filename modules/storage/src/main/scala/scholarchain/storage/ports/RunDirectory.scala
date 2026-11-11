package scholarchain.storage.ports

/**
 * The output directory of one upstream pipeline run (for example a Spark run), addressed by paths
 * relative to it. Implementations exist for a local directory and for an object-store prefix.
 */
trait RunDirectory {

  /** A human-readable description for reports (never a credential). */
  def describe: String

  /** The file at `relativePath`, or None when it does not exist. */
  def source(relativePath: String): Either[StorageError, Option[ObjectSource]]
}

object RunDirectory {

  /** True when `path` is relative, uses `/`, and has no empty, `.`, or `..` segment. */
  def isSafeRelativePath(path: String): Boolean =
    path != null && path.nonEmpty && !path.startsWith("/") && !path.contains("\\") &&
      path.split("/", -1).forall(s => s.nonEmpty && s != "." && s != "..")
}
