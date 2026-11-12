package scholarchain.storage.ports

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{Sha256, TimeWindow}
import scholarchain.storage.config.S3VectorsSettings
import scholarchain.storage.fakes.{EmbeddingFixtures, SparkRunFixture, TestSupport}
import scholarchain.storage.fakes.VectorFixtures._
import scholarchain.storage.vectors.{VectorMetadata, VectorMetadataSchema}

/**
 * The port surface that consumers outside storage use (rag, services): [[VectorMetadataKeys]],
 * [[VectorStoreLimits]], [[VectorIndexView]], and [[EmbeddingLimits]]. These tests pin the port to
 * the stored wire format and to the internals, so renaming or retyping a key on either side fails
 * here before it can silently break a consumer's window filter or context check.
 */
class StoragePortSurfaceSpec extends AnyFunSuite {
  private val storage = TestSupport.settings(EmbeddingFixtures.S3Overrides)
  private val vectors = storage.s3vectors

  private val sample = VectorMetadata(
    "RESEARCHER_PROFILE",
    A,
    TimeWindow(2001, 2002),
    Vector(A, B),
    Vector("community-7"),
    Vector(Topic),
    Vector(Institution),
    Vector("DBLP"),
    "scholarchain/test/semantic-context/researcher-profile-v1/x/sha256-aa.txt",
    Sha256.contentHash("text"),
    Model,
    SparkRunFixture.RunIdValue,
    SparkRunFixture.Snapshot,
    Sha256.contentHash("summary"),
    SummaryVersion,
    Some("chunk:v1:" + Sha256.hexOfUtf8("chunk"))
  )

  test("the port keys are exactly the vector-metadata-v1 wire names") {
    val K = VectorMetadataKeys
    assert(K.Version == "vector-metadata-v1")
    val wire = Vector(
      K.DocType -> "docType",
      K.SubjectId -> "subjectId",
      K.WindowStart -> "windowStart",
      K.WindowEnd -> "windowEnd",
      K.Sources -> "sources",
      K.ResearcherIds -> "researcherIds",
      K.CommunityIds -> "communityIds",
      K.TopicIds -> "topicIds",
      K.InstitutionIds -> "institutionIds",
      K.Schema -> "schema",
      K.TextKey -> "textKey",
      K.TextSha256 -> "textSha256",
      K.ModelVersion -> "modelVersion",
      K.RunIdKey -> "runId",
      K.Snapshot -> "snapshot",
      K.SourceKey -> "sourceKey",
      K.SourceVersion -> "sourceVersion",
      K.ChunkId -> "chunkId"
    )
    wire.foreach { case (port, expected) => assert(port == expected) }
    assert(K.NumberKeys == Set("windowStart", "windowEnd"))
    assert(K.StringKeys == Set("docType", "subjectId"))
    assert(
      K.ListKeys == Set("sources", "researcherIds", "communityIds", "topicIds", "institutionIds")
    )
    assert(K.FilterableKeys.intersect(K.NonFilterableKeys).isEmpty)
    assert(K.AllKeys == wire.map(_._2).toSet)
  }

  test("the internal schema and the port share every key, set, and the version") {
    val S = VectorMetadataSchema
    val K = VectorMetadataKeys
    val pairs = Vector(
      S.Version -> K.Version,
      S.DocType -> K.DocType,
      S.SubjectId -> K.SubjectId,
      S.WindowStart -> K.WindowStart,
      S.WindowEnd -> K.WindowEnd,
      S.Sources -> K.Sources,
      S.ResearcherIds -> K.ResearcherIds,
      S.CommunityIds -> K.CommunityIds,
      S.TopicIds -> K.TopicIds,
      S.InstitutionIds -> K.InstitutionIds,
      S.Schema -> K.Schema,
      S.TextKey -> K.TextKey,
      S.TextSha256 -> K.TextSha256,
      S.ModelVersion -> K.ModelVersion,
      S.RunIdKey -> K.RunIdKey,
      S.Snapshot -> K.Snapshot,
      S.SourceKey -> K.SourceKey,
      S.SourceVersion -> K.SourceVersion,
      S.ChunkId -> K.ChunkId
    )
    pairs.foreach { case (s, k) => assert(s == k) }
    assert(S.StringKeys == K.StringKeys && S.NumberKeys == K.NumberKeys)
    assert(S.ListKeys == K.ListKeys && S.FilterableKeys == K.FilterableKeys)
    assert(S.NonFilterableKeys == K.NonFilterableKeys && S.AllKeys == K.AllKeys)
  }

  test("what the encoder writes is described by the port keys, with the port's value types") {
    val K = VectorMetadataKeys
    val encoded = VectorMetadataSchema.encode(sample)
    assert(encoded.keySet == K.AllKeys, "the full sample sets every key")
    assert(encoded(K.Schema) == MetadataValue.Str(K.Version))
    assert(encoded(K.WindowStart) == MetadataValue.Num(2001L))
    assert(encoded(K.WindowEnd) == MetadataValue.Num(2002L))
    K.StringKeys.foreach(k => assert(encoded(k).isInstanceOf[MetadataValue.Str], k))
    K.NumberKeys.foreach(k => assert(encoded(k).isInstanceOf[MetadataValue.Num], k))
    K.ListKeys.foreach(k => assert(encoded(k).isInstanceOf[MetadataValue.StrList], k))
    assert(VectorMetadataSchema.decode(encoded, vectors) == Right(sample))
  }

  test("a window filter on the port keys selects the stored window") {
    val K = VectorMetadataKeys
    val encoded = VectorMetadataSchema.encode(sample)
    val window = (encoded.get(K.WindowStart), encoded.get(K.WindowEnd)) match {
      case (Some(MetadataValue.Num(s)), Some(MetadataValue.Num(e))) => Some(s"$s-$e")
      case _                                                        => None
    }
    assert(window == Some("2001-2002"))
  }

  test("the port size estimate is the schema's, so consumers budget what storage enforces") {
    val encoded = VectorMetadataSchema.encode(sample)
    val nf = VectorMetadataKeys.NonFilterableKeys
    assert(VectorMetadataKeys.sizes(encoded, nf) == VectorMetadataSchema.sizes(encoded, nf))
    assert(
      VectorMetadataKeys.sizes(encoded, Set.empty) ==
        VectorMetadataSchema.sizes(encoded, Set.empty)
    )
    val (total, filterable) = VectorMetadataKeys.sizes(
      Map(
        VectorMetadataKeys.WindowStart -> MetadataValue.Num(2001L),
        VectorMetadataKeys.Sources -> MetadataValue.StrList(Vector("DBLP", "é")),
        VectorMetadataKeys.Schema -> MetadataValue.Str(VectorMetadataKeys.Version)
      ),
      Set(VectorMetadataKeys.Schema)
    )
    // windowStart 11 + 8; sources 7 + 4 + 2 (UTF-8); schema 6 + 18.
    assert(filterable == 11 + 8 + 7 + 4 + 2)
    assert(total == filterable + 6 + 18)
  }

  test("the vector-store limits view reports exactly the configured S3 Vectors bounds") {
    val view: VectorStoreLimits = vectors
    assert(view.maxMetadataBytes == vectors.maxMetadataBytes)
    assert(view.maxFilterableMetadataBytes == vectors.maxFilterableMetadataBytes)
    assert(view.maxMetadataKeys == vectors.maxMetadataKeys)
    assert(view.maxListValues == vectors.maxListValues)
    assert(view.maxValueBytes == vectors.maxValueBytes)
    assert(view.maxTextBytes == vectors.maxTextBytes)
    assert(view.maxTopK == vectors.maxTopK)
    assert(view.indexes.map(_.logicalName) == S3VectorsSettings.RequiredIndexes)
    view.indexes.zip(vectors.indexes).foreach { case (v, i) =>
      assert(v.logicalName == i.logicalName)
      assert(v.documentTypes == i.documentTypes && v.documentTypes.nonEmpty)
      assert(v.dimension == i.spec.dimension)
    }
  }

  test("the embedding limits view reports exactly the configured Bedrock bounds") {
    val s = EmbeddingFixtures
      .ingestion(storage, EmbeddingFixtures.S3Overrides, "")
      .fold(e => fail(e.mkString("; ")), identity)
    val view: EmbeddingLimits = s.bedrock
    assert(view.maxInputChars == 50000 && view.maxInputChars == s.bedrock.maxInputChars)
    assert(view.allowedDimensions == Set(4, 1024))
  }
}
