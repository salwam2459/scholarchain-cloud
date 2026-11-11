package scholarchain.storage.objects

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.Sha256
import scholarchain.storage.fakes.TestSupport

class ObjectMetadataSpec extends AnyFunSuite {
  private val stored = StoredMetadata(Sha256.contentHash("body"), 4L, TestSupport.provenance)

  test("metadata carries content hash, length, and full provenance, and round-trips") {
    val m = ObjectMetadata.encode(stored)
    assert(m("sc-content-sha256") == stored.sha256)
    assert(m("sc-content-length") == "4")
    assert(m("sc-source-dataset") == "SCHOLARCHAIN")
    assert(m("sc-source-record-id") == "run:v1:upstream")
    assert(m("sc-source-ref") == "authored/window=2001-2002/part-00000.parquet")
    assert(m("sc-snapshot") == "synthetic-2026-11-01")
    assert(m("sc-run-id") == TestSupport.RunIdValue)
    assert(m("sc-producer") == "spark.collaboration-pipeline")
    assert(m("sc-schema-version") == "spark-load-manifest-v1")
    assert(m("sc-policy-version") == "er-v1+identity-v1")
    assert(m("sc-layout") == ObjectLayout.LayoutVersion)
    assert(ObjectMetadata.decode(m) == Right(stored))
    assert(ObjectMetadata.check(m, 2048).isEmpty)
  }

  test("policy version is optional; everything else is required") {
    val noPolicy = stored.copy(provenance = stored.provenance.copy(policyVersion = None))
    assert(ObjectMetadata.decode(ObjectMetadata.encode(noPolicy)) == Right(noPolicy))
    val full = ObjectMetadata.encode(stored)
    (full.keySet - "sc-policy-version").foreach { k =>
      val r = ObjectMetadata.decode(full - k)
      assert(r.left.exists(_.exists(_.startsWith(s"$k: missing"))), k)
    }
  }

  test("malformed values are refused") {
    val full = ObjectMetadata.encode(stored)
    Vector(
      "sc-content-sha256" -> "md5:x",
      "sc-content-length" -> "-1",
      "sc-source-dataset" -> "NOPE",
      "sc-run-id" -> "run:v0:x",
      "sc-layout" -> "s3-layout-v0",
      "sc-policy-version" -> ""
    ).foreach { case (k, v) => assert(ObjectMetadata.decode(full + (k -> v)).isLeft, k) }
  }

  test("non-ASCII values and oversized metadata are refused before writing") {
    val full = ObjectMetadata.encode(stored)
    assert(
      ObjectMetadata
        .check(full + ("sc-snapshot" -> "sé"), 2048)
        .exists(_.contains("not printable ASCII"))
    )
    assert(
      ObjectMetadata
        .check(full + ("sc-source-ref" -> "a\nb"), 2048)
        .exists(_.contains("not printable ASCII"))
    )
    val size = full.map { case (k, v) => k.length + v.length }.sum
    assert(ObjectMetadata.check(full, size).isEmpty)
    assert(ObjectMetadata.check(full, size - 1).exists(_.contains("byte bound")))
  }
}
