package scholarchain.storage.vectors

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{EntityKeyId, IdNamespace, Sha256, StableId}
import scholarchain.storage.fakes.{VectorEnv, VectorFixtures}
import scholarchain.storage.ports._

/**
 * The metadata budget with every `vector-metadata-v1` field present at production lengths: the
 * Phase 8 model version string, 87-byte researcher-identity IDs, 79-byte institution IDs, 73-byte
 * topic IDs, 80-byte community IDs, and the S3 Vectors budgets of 40 KiB total and 2 KiB filterable
 * metadata per vector (UNVERIFIED service limits, from configuration).
 */
class MetadataBudgetSpec extends AnyFunSuite {
  private val production =
    """scholarchain.storage-loader.s3vectors {
      |  max-metadata-bytes = 40960
      |  max-filterable-metadata-bytes = 2048
      |  max-list-values = 8
      |}""".stripMargin
  private val ModelVersion =
    "embedding-model-v1|bedrock|amazon.titan-embed-text-v2:0|dim=1024|normalized|embedding-input-v1"

  private def researcher(i: Int) = s"researcher-identity:v1:${Sha256.hexOfUtf8(s"r$i")}"
  private def topic(i: Int) =
    EntityKeyId.of(IdNamespace.Topic, "openalex-topic", s"T$i").toOption.get
  private def institution(i: Int) =
    EntityKeyId.of(IdNamespace.Institution, "openalex-institution", s"I$i").toOption.get
  private def community(i: Int) = s"community:v1:2020-2026:${"%057d".format(i)}"

  private def attrs(n: Int) = FilterAttributes(
    (0 until n).toVector.map(researcher),
    (0 until n).toVector.map(community),
    (0 until n).toVector.map(topic),
    (0 until n).toVector.map(institution),
    Vector("DBLP", "OPENALEX")
  )

  private def doc(n: Int) =
    VectorFixtures.doc(subject = researcher(99), model = ModelVersion, attrs = attrs(n))

  test("the ID lengths are the production ones") {
    assert(
      researcher(1).length == 87 && StableId.isWellFormed(
        researcher(1),
        IdNamespace.researcherNamespaces
      )
    )
    assert(topic(1).length == 73 && institution(1).length == 79 && community(1).length == 80)
  }

  test("every field fits the budgets with five IDs in each of the four lists") {
    val env = new VectorEnv(production)
    val r = env.write(doc(5))
    assert(r.stored == 1, r.rejected)
    val v = env.stored("researcher-profile-v1").values.head
    assert(v.metadata.keySet == VectorMetadataSchema.AllKeys - VectorMetadataSchema.ChunkId)
    val idx = env.limits.index("researcher-profile-v1").get.spec
    val (total, filterable) = VectorMetadataSchema.sizes(v.metadata, idx.nonFilterableKeys)
    assert(filterable == 223 + 5 * (87 + 80 + 73 + 79), "the documented filterable formula")
    assert(filterable <= 2048 && total <= 40960)
    assert(v.metadata(VectorMetadataSchema.ModelVersion) == MetadataValue.Str(ModelVersion))
  }

  test("six IDs in each list exceed the filterable budget and are refused, never truncated") {
    val env = new VectorEnv(production)
    val r = env.write(doc(6))
    assert(r.stored == 0)
    assert(r.rejected.head.reason == RejectReason.TooLarge)
    assert(r.rejected.head.detail.contains("above max-filterable-metadata-bytes 2048"))
    assert(env.vectors.putCalls.isEmpty)
  }
}
