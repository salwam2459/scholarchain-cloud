package scholarchain.storage.config

import scala.util.Try

import com.typesafe.config.Config
import scholarchain.core.config.ConfigLoader

/**
 * The configured (unprefixed) name of the QueryAudit table. The deployed name is core's
 * `storage.dynamodb-table-prefix` followed by `table` ([[QueryAuditSettings.resolve]]).
 */
final case class QueryAuditSettings(table: String) {
  def resolve(prefix: String): QueryAuditSettings = QueryAuditSettings(prefix + table)
}

/**
 * Loads `scholarchain.storage-loader.query-audit`. The section is separate from
 * [[StorageLoaderSettings]] (like `serving`) so deployments that do not answer queries need none of
 * it. It fails closed: the key is required, `__UNSET__` and empty values are refused, there is no
 * default in code, and the name must differ from every other configured table name, so audits can
 * never be written into another table.
 *
 * {{{
 * scholarchain.storage-loader.query-audit {
 *   table = "QueryAudit"
 * }
 * }}}
 *
 * The item bounds (`max-item-bytes`, key bytes, `query-page-limit`) are the shared
 * `scholarchain.storage-loader.dynamodb` values (`QueryAuditTable.limitsOf`).
 */
object QueryAuditSettings {
  val Root: String = s"${StorageLoaderSettings.Root}.query-audit"
  val TableKey: String = s"$Root.table"
  private val SafeTableName = "[A-Za-z0-9_.-]+".r

  /**
   * @param otherTables
   *   every other configured table name (unprefixed), for example `DynamoDbTableNames.all ++
   *   ServingTableNames.all`; the audit table must differ from each
   */
  def fromConfig(
      c: Config,
      otherTables: Vector[String]
  ): Either[Vector[String], QueryAuditSettings] =
    Try(c.getString(TableKey).trim).toEither match {
      case Left(e) => Left(Vector(s"$TableKey: ${e.getMessage}"))
      case Right(v) if v == ConfigLoader.Placeholder =>
        Left(Vector(s"$TableKey: still ${ConfigLoader.Placeholder}"))
      case Right(v) if v.isEmpty => Left(Vector(s"$TableKey: empty"))
      case Right(v) if !SafeTableName.matches(v) =>
        Left(Vector(s"$TableKey: must match [A-Za-z0-9_.-]+: '$v'"))
      case Right(v) if otherTables.contains(v) =>
        Left(Vector(s"$TableKey: '$v' is already another table's name"))
      case Right(v) => Right(QueryAuditSettings(v))
    }
}
