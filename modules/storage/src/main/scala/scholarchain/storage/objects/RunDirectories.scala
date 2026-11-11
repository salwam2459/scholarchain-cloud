package scholarchain.storage.objects

import java.io.{InputStream, IOException}
import java.nio.file.{Files, LinkOption, Path}

import scholarchain.storage.ports._
import scholarchain.storage.retry.{Retrier, RetryAttempt}

/** A run directory on the local file system (tests, local runs, and EMR-local staging). */
final class LocalRunDirectory(root: Path) extends RunDirectory {
  private val base = root.toAbsolutePath.normalize()

  def describe: String = s"local:$base"

  def source(relativePath: String): Either[StorageError, Option[ObjectSource]] =
    if (!RunDirectory.isSafeRelativePath(relativePath))
      Left(StorageError.Permanent("ReadRunFile", s"not a safe relative path: '$relativePath'"))
    else {
      val file = base.resolve(relativePath).normalize()
      if (!file.startsWith(base))
        Left(
          StorageError.Permanent("ReadRunFile", s"path escapes the run directory: '$relativePath'")
        )
      else if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Right(None)
      else
        try {
          val size = Files.size(file)
          Right(Some(new ObjectSource {
            def length: Long = size
            def openStream(): InputStream = Files.newInputStream(file)
          }))
        } catch { case e: IOException => Left(StorageError.Transient("ReadRunFile", e.getMessage)) }
    }
}

/**
 * A run directory under an object-store prefix (for example a Spark `--output-root` in S3). The
 * length comes from `HEAD`; the body is fetched when the stream is opened.
 */
final class ObjectStoreRunDirectory(
    store: ObjectStore,
    bucket: String,
    prefix: String,
    retrier: Retrier,
    onRetry: RetryAttempt => Unit
) extends RunDirectory {
  private val base = if (prefix.isEmpty || prefix.endsWith("/")) prefix else prefix + "/"

  def describe: String = s"object-store:$bucket/$base"

  def source(relativePath: String): Either[StorageError, Option[ObjectSource]] =
    if (!RunDirectory.isSafeRelativePath(relativePath))
      Left(StorageError.Permanent("ReadRunFile", s"not a safe relative path: '$relativePath'"))
    else {
      val location = ObjectLocation(bucket, base + relativePath)
      retrier
        .run("HeadObject", onRetry)(store.head(location))
        .map(_.map { head =>
          new ObjectSource {
            def length: Long = head.contentLength
            def openStream(): InputStream =
              retrier.run("GetObject", onRetry)(store.openStream(location)) match {
                case Right(in) => in
                case Left(e)   => throw new IOException(e.describe)
              }
          }
        })
    }
}
