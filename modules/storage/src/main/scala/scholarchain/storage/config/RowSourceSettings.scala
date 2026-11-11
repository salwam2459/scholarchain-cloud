package scholarchain.storage.config

import scala.util.Try

import com.typesafe.config.Config
import scholarchain.core.config.ConfigLoader

/**
 * Bounds of the JSON Lines row reader (`scholarchain.storage.rows.JsonLinesRowSource`), read from
 * `scholarchain.storage-loader.jsonl`. Both are memory bounds, so both are configured.
 *
 * {{{
 * scholarchain.storage-loader.jsonl { read-buffer-bytes, max-line-bytes }
 * }}}
 *
 * @param readBufferBytes
 *   the most bytes requested from the object stream in one read (the reader's only fixed buffer)
 * @param maxLineBytes
 *   the longest accepted line, in UTF-8 bytes without its `\n`; a longer line is refused as
 *   malformed instead of being buffered
 */
final case class JsonLinesSettings(readBufferBytes: Int, maxLineBytes: Int)

/**
 * The bound of the DynamoDB loader's item-key scan (the rows of a v2 table are read through the row
 * source and every (partition key, sort key) pair is checked for uniqueness), read from
 * `scholarchain.storage-loader.item-key-scan`.
 *
 * {{{
 * scholarchain.storage-loader.item-key-scan { max-rows-per-table }
 * }}}
 *
 * @param maxRowsPerTable
 *   the most rows of one table (all windows) whose keys are held in memory; a larger table is
 *   refused, not partially checked
 */
final case class ItemKeyScanSettings(maxRowsPerTable: Int)

/**
 * Loads the two sections above. They are separate from [[StorageLoaderSettings]] so that a
 * deployment that does not read JSON Lines needs neither; a component that uses them loads them
 * explicitly, and loading fails closed: every key is required, `__UNSET__` is refused, and there is
 * no default in code.
 */
object RowSourceSettings {
  val JsonLinesRoot: String = s"${StorageLoaderSettings.Root}.jsonl"
  val ItemKeyScanRoot: String = s"${StorageLoaderSettings.Root}.item-key-scan"

  /** The JVM array bound: a line is held in one array. */
  private val MaxLineBytes: Long = StorageLoaderSettings.MaxInMemoryBytes

  def jsonLines(c: Config): Either[Vector[String], JsonLinesSettings] = {
    val errors = Vector.newBuilder[String]
    val buffer = positiveInt(c, s"$JsonLinesRoot.read-buffer-bytes", errors)
    val line = positiveInt(c, s"$JsonLinesRoot.max-line-bytes", errors)
    if (line > MaxLineBytes) errors += s"$JsonLinesRoot.max-line-bytes: must be <= $MaxLineBytes"
    val all = errors.result()
    if (all.nonEmpty) Left(all) else Right(JsonLinesSettings(buffer, line))
  }

  def itemKeyScan(c: Config): Either[Vector[String], ItemKeyScanSettings] = {
    val errors = Vector.newBuilder[String]
    val rows = positiveInt(c, s"$ItemKeyScanRoot.max-rows-per-table", errors)
    val all = errors.result()
    if (all.nonEmpty) Left(all) else Right(ItemKeyScanSettings(rows))
  }

  private def positiveInt(
      c: Config,
      key: String,
      errors: scala.collection.mutable.Builder[String, Vector[String]]
  ): Int =
    Try(c.getString(key).trim).toEither match {
      case Left(e) => errors += s"$key: ${e.getMessage}"; 0
      case Right(v) if v == ConfigLoader.Placeholder =>
        errors += s"$key: still ${ConfigLoader.Placeholder}"; 0
      case Right(v) =>
        v.toIntOption match {
          case None             => errors += s"$key: not an integer in the Int range: '$v'"; 0
          case Some(n) if n < 1 => errors += s"$key: must be >= 1, got $n"; 0
          case Some(n)          => n
        }
    }
}
