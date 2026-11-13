package scholarchain.storage.config

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.fakes.ServingFixtures

/** `scholarchain.storage-loader.serving`: every key required, fail closed. */
class ServingSettingsSpec extends AnyFunSuite {
  test("a complete section loads; table names resolve with core's prefix") {
    val t = ServingFixtures.tables()
    assert(
      t.researcherMetrics == "test-ResearcherMetrics" && t.servingCatalog == "test-ServingCatalog"
    )
    val r = ServingFixtures.readSettings()
    assert(r.runId == ServingFixtures.Run && r.timeoutMillis == 2000 && r.maxResultLimit == 20)
    assert(r.limits(3).maxPathDepth == 3 && r.limits(3).maxLabelBytes == 256)
    assert(ServingFixtures.loadSettings().maxRowsPerWindow == 100)
  }

  test("missing, placeholder, non-positive, or malformed values are refused") {
    val c = ServingFixtures.config(
      """scholarchain.storage-loader.serving.read.run-id = "run:v1:nope"
        |scholarchain.storage-loader.serving.read.timeout-ms = 0
        |scholarchain.storage-loader.serving.read.max-result-limit = "__UNSET__"
        |scholarchain.storage-loader.serving.tables.metric-rankings = "ResearcherMetrics"
        |scholarchain.storage-loader.serving.load.max-rows-per-window = x""".stripMargin
    )
    val read = ServingSettings.read(c).left.toOption.get
    assert(
      read.exists(_.contains("run-id")) && read.exists(_.contains("timeout-ms")) && read.exists(
        _.contains("__UNSET__")
      )
    )
    assert(ServingSettings.tables(c).left.exists(_.exists(_.contains("distinct"))))
    assert(ServingSettings.load(c).isLeft)
    assert(ServingSettings.read(ConfigFactory.empty()).isLeft)
  }
}
