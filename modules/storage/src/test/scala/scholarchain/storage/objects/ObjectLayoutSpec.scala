package scholarchain.storage.objects

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.Sha256
import scholarchain.storage.fakes.TestSupport

class ObjectLayoutSpec extends AnyFunSuite {
  private val run = TestSupport.RunIdValue
  private val runHex = run.stripPrefix("run:v1:")
  private def spec(
      zone: S3Zone = S3Zone.Graph,
      name: String = "authored/window=2001-2002/part-00000.parquet"
  ) =
    VersionedKey(
      zone,
      "spark.collaboration-pipeline",
      "synthetic-2026-11-01",
      "spark-load-manifest-v1",
      run,
      name
    )

  test("the key layout is root/zone/product/snapshot/schema/run/name") {
    assert(
      ObjectLayout.key("scholarchain/dev", spec(), 1024) ==
        Right(
          s"scholarchain/dev/graph/spark.collaboration-pipeline/snapshot=synthetic-2026-11-01/" +
            s"schema=spark-load-manifest-v1/run=v1-$runHex/authored/window=2001-2002/part-00000.parquet"
        )
    )
  }

  test("each zone has its own prefix, and the raw zone lives in the raw bucket") {
    assert(
      S3Zone.values
        .map(_.segment) == Vector("raw", "curated", "graph", "semantic-context", "reports", "logs")
    )
    assert(
      S3Zone.values.map(z => ObjectLayout.zonePrefix("r", z)) ==
        Vector("r/raw/", "r/curated/", "r/graph/", "r/semantic-context/", "r/reports/", "r/logs/")
    )
    assert(ObjectLayout.zonePrefix("", S3Zone.Logs) == "logs/")
    S3Zone.values.foreach { z =>
      val loc = ObjectLayout.location("r", TestSupport.buckets, spec(zone = z), 1024).toOption.get
      assert(loc.bucket == (if (z == S3Zone.Raw) "test-raw-bucket" else "test-curated-bucket"))
      assert(loc.key.startsWith(s"r/${z.segment}/"))
    }
  }

  test("keys are deterministic: same inputs, same key; any changed input, a different key") {
    val a = ObjectLayout.key("r", spec(), 1024)
    assert(a == ObjectLayout.key("r", spec(), 1024))
    val other = TestSupport.RunIdValue.dropRight(1) + (if (run.last == '0') "1" else "0")
    val variants = Vector(
      spec().copy(runId = other),
      spec().copy(snapshot = "synthetic-2026-12-01"),
      spec().copy(schemaVersion = "spark-load-manifest-v2"),
      spec().copy(name = "authored/window=2003-2004/part-00000.parquet"),
      spec().copy(product = "other"),
      spec(zone = S3Zone.Curated)
    )
    variants.foreach(v => assert(ObjectLayout.key("r", v, 1024) != a, v))
    assert(variants.map(v => ObjectLayout.key("r", v, 1024)).distinct.size == variants.size)
  }

  test("unsafe parts are refused rather than rewritten") {
    Vector(
      spec().copy(snapshot = "2026 11"),
      spec().copy(snapshot = ".."),
      spec().copy(product = "a/b"),
      spec().copy(schemaVersion = "v1:x"),
      spec().copy(runId = "not-a-run"),
      spec().copy(name = "../escape"),
      spec().copy(name = "a//b"),
      spec().copy(name = "/abs"),
      spec().copy(name = "a\\b"),
      spec().copy(name = "café"),
      spec().copy(name = "")
    ).foreach(v => assert(ObjectLayout.key("r", v, 1024).isLeft, v))
  }

  test("keys longer than the configured bound are refused") {
    val k = ObjectLayout.key("r", spec(), 1024).toOption.get
    assert(ObjectLayout.key("r", spec(), k.length) == Right(k))
    assert(ObjectLayout.key("r", spec(), k.length - 1).isLeft)
  }

  test("content-addressed names derive from the content hash only") {
    val h = Sha256.contentHash("profile text")
    assert(
      ObjectLayout.contentAddressedName(h, "json") == Right(
        s"sha256-${h.stripPrefix("sha256:")}.json"
      )
    )
    assert(ObjectLayout.contentAddressedName("md5:abc", "json").isLeft)
    assert(ObjectLayout.contentAddressedName(h, "a/b").isLeft)
  }
}
