package scholarchain.storage.config

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.ports.GraphExplorationLimits

/** `graph-exploration` and `evidence-lookup`: every key required, fail closed, no default. */
class ExplorationSettingsSpec extends AnyFunSuite {
  private val Complete =
    """scholarchain.storage-loader.graph-exploration {
      |  max-depth = 3
      |  max-result-limit = 20
      |  max-fanout = 25
      |  max-expanded-nodes = 200
      |  max-cursor-bytes = 1024
      |  timeout-ms = 3000
      |  max-concurrent-reads = 4
      |  max-queued-reads = 16
      |}
      |scholarchain.storage-loader.evidence-lookup {
      |  max-citations = 10
      |  timeout-ms = 1000
      |  max-concurrent-reads = 4
      |  max-queued-reads = 16
      |}""".stripMargin

  private def config(overrides: String = "") =
    ConfigFactory.parseString(overrides).withFallback(ConfigFactory.parseString(Complete)).resolve()

  test("complete sections load every bound") {
    val g = ExplorationSettings.graph(config()).fold(e => fail(e.mkString("; ")), identity)
    assert(
      g == GraphExplorationSettings(GraphExplorationLimits(3, 20, 25, 200, 1024, 3000L), 4, 16)
    )
    val e = ExplorationSettings.evidence(config()).fold(x => fail(x.mkString("; ")), identity)
    assert(e == EvidenceLookupSettings(10, 1000L, 4, 16))
  }

  test("missing, placeholder, non-positive, or malformed values are refused") {
    val bad = config(
      """scholarchain.storage-loader.graph-exploration.max-depth = 0
        |scholarchain.storage-loader.graph-exploration.max-fanout = "__UNSET__"
        |scholarchain.storage-loader.graph-exploration.max-cursor-bytes = x
        |scholarchain.storage-loader.evidence-lookup.max-citations = -1
        |scholarchain.storage-loader.evidence-lookup.timeout-ms = 99999999999""".stripMargin
    )
    val g = ExplorationSettings.graph(bad).left.toOption.get
    assert(g.exists(_.contains("max-depth")) && g.exists(_.contains("__UNSET__")))
    assert(g.exists(_.contains("max-cursor-bytes")) && g.size == 3)
    val e = ExplorationSettings.evidence(bad).left.toOption.get
    assert(e.size == 1 && e.head.contains("max-citations"))
    assert(ExplorationSettings.graph(ConfigFactory.empty()).left.exists(_.size == 8))
    assert(ExplorationSettings.evidence(ConfigFactory.empty()).left.exists(_.size == 4))
    val tooBig = config("scholarchain.storage-loader.graph-exploration.max-depth = 3000000000")
    assert(ExplorationSettings.graph(tooBig).left.exists(_.exists(_.contains("max-depth"))))
  }
}
