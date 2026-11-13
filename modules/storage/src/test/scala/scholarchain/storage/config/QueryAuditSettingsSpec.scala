package scholarchain.storage.config

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.fakes.TestSupport

/** `scholarchain.storage-loader.query-audit.table`: required, no default, fail closed. */
class QueryAuditSettingsSpec extends AnyFunSuite {
  private val others = TestSupport.settings().dynamodb.tables.all

  private def load(hocon: String) =
    QueryAuditSettings.fromConfig(ConfigFactory.parseString(hocon).resolve(), others)

  test("a configured name loads and resolves with core's table prefix") {
    val s = load("""scholarchain.storage-loader.query-audit.table = "QueryAudit"""")
    assert(s == Right(QueryAuditSettings("QueryAudit")))
    assert(s.map(_.resolve("test-").table) == Right("test-QueryAudit"))
    assert(QueryAuditSettings.TableKey == "scholarchain.storage-loader.query-audit.table")
  }

  test("a missing, placeholder, empty, unsafe, or reused name is refused") {
    def refused(hocon: String, hint: String): Unit =
      load(hocon) match {
        case Left(errors) => assert(errors.exists(_.contains(hint)), errors)
        case Right(s)     => fail(s"expected a refusal ($hint), got $s")
      }
    val key = QueryAuditSettings.TableKey
    refused("scholarchain.storage-loader.dynamodb.max-item-bytes = 1", key)
    refused(s"""$key = "__UNSET__"""", "still __UNSET__")
    refused(s"""$key = "  """", "empty")
    refused(s"""$key = "Query Audit"""", "must match")
    refused(s"""$key = "QuerySession"""", "already another table's name")
  }
}
