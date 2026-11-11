package scholarchain.storage.vectors

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{Sha256, TimeWindow}
import scholarchain.storage.fakes.{SparkRunFixture, TestSupport}
import scholarchain.storage.fakes.VectorFixtures._
import scholarchain.storage.ports.MetadataValue
import scholarchain.storage.vectors.VectorMetadataSchema._

class VectorMetadataSpec extends AnyFunSuite {
  private val limits = TestSupport.settings().s3vectors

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
    None
  )

  test("metadata round-trips through its encoded form") {
    val encoded = encode(sample)
    assert(decode(encoded, limits) == Right(sample))
    assert(
      encoded(WindowStart) == MetadataValue.Num(2001) && encoded(WindowEnd) == MetadataValue.Num(
        2002
      )
    )
    assert(encoded(Schema) == MetadataValue.Str(Version))
    assert(!encoded.contains(ChunkId))
    val noLists = sample.copy(researcherIds = Vector.empty, communityIds = Vector.empty)
    assert(!encode(noLists).contains(ResearcherIds), "an empty optional list is omitted")
    assert(decode(encode(noLists), limits) == Right(noLists))
  }

  test("the keys partition into the declared filterable and non-filterable sets") {
    assert(FilterableKeys.intersect(NonFilterableKeys).isEmpty)
    assert(encode(sample).keySet.subsetOf(AllKeys))
    assert(NonFilterableKeys == limits.indexes.head.spec.nonFilterableKeys)
    // The text reference and provenance are non-filterable; filters use only compact keys.
    Vector(TextKey, TextSha256, ModelVersion, RunIdKey, SourceKey).foreach(k =>
      assert(NonFilterableKeys(k))
    )
  }

  test("each missing required key is named") {
    val encoded = encode(sample)
    Vector(
      DocType,
      SubjectId,
      WindowStart,
      WindowEnd,
      Sources,
      Schema,
      TextKey,
      TextSha256,
      ModelVersion,
      RunIdKey,
      Snapshot,
      SourceKey,
      SourceVersion
    ).foreach { k =>
      val r = decode(encoded - k, limits)
      assert(r.left.exists(_.contains(s"$k: missing")), (k, r))
    }
  }

  test("malformed values, wrong types, and unknown keys are refused") {
    val e = encode(sample)
    def errors(m: Map[String, MetadataValue]) = decode(m, limits).left.getOrElse(Vector.empty)
    assert(
      errors(e.updated(TextSha256, MetadataValue.Str("md5:abc")))
        .exists(_.contains("not a content hash"))
    )
    assert(
      errors(e.updated(RunIdKey, MetadataValue.Str("run:v2:x"))).exists(_.contains("not a run ID"))
    )
    assert(
      errors(e.updated(WindowStart, MetadataValue.Str("2001")))
        .exists(_.contains("expected a number"))
    )
    assert(
      errors(e.updated(WindowStart, MetadataValue.Num(2005))).exists(_.contains("not a window"))
    )
    assert(errors(e.updated(DocType, MetadataValue.Str("lower"))).exists(_.contains("malformed")))
    assert(
      errors(e.updated(Sources, MetadataValue.Str("DBLP")))
        .exists(_.contains("expected a string list"))
    )
    assert(
      errors(e.updated(Sources, MetadataValue.StrList(Vector("DBLP", "DBLP"))))
        .exists(_.contains("not distinct"))
    )
    assert(
      errors(e.updated(InstitutionIds, MetadataValue.StrList(Vector(Topic))))
        .exists(_.contains("malformed value"))
    )
    assert(
      errors(e.updated(ChunkId, MetadataValue.Str("chunk:v1:zz")))
        .exists(_.contains("not a chunk ID"))
    )
    assert(
      errors(e.updated(Schema, MetadataValue.Str("vector-metadata-v0")))
        .exists(_.contains("unsupported"))
    )
    assert(
      errors(e.updated(SubjectId, MetadataValue.Str("a\u0000b")))
        .exists(_.contains("control character"))
    )
    assert(
      errors(e.updated(SubjectId, MetadataValue.Str("x" * 513)))
        .exists(_.contains("max-value-bytes"))
    )
    assert(
      errors(e + ("text" -> MetadataValue.Str("the whole profile")))
        .exists(_.contains("text: unknown key"))
    )
  }

  test("budgets count total and filterable bytes and the number of keys") {
    val e = encode(sample)
    val (total, filterable) = sizes(e, NonFilterableKeys)
    assert(total > filterable && filterable > 0)
    val expectedFilterable = e
      .filter { case (k, _) => FilterableKeys(k) }
      .map { case (k, v) =>
        k.length + valueBytes(v)
      }
      .sum
    assert(filterable == expectedFilterable)
    assert(budgetProblems(e, NonFilterableKeys, limits).isEmpty)
    val tight =
      limits.copy(maxFilterableMetadataBytes = filterable - 1, maxMetadataKeys = e.size - 1)
    val problems = budgetProblems(e, NonFilterableKeys, tight)
    assert(
      problems.exists(_.contains("filterable metadata")) && problems.exists(
        _.contains("metadata keys")
      )
    )
  }
}

class VectorKeysSpec extends AnyFunSuite {
  test("keys are deterministic, 70 characters, and change with every identifying part") {
    val base =
      VectorKeys.of("researcher-profile-v1", "RESEARCHER_PROFILE", A, "2001-2002", "s1", None)
    assert(
      base == VectorKeys.of(
        "researcher-profile-v1",
        "RESEARCHER_PROFILE",
        A,
        "2001-2002",
        "s1",
        None
      )
    )
    assert(base.exists(k => k.length == VectorKeys.KeyLength && VectorKeys.isWellFormed(k)))
    val variants = Vector(
      VectorKeys.of("paper-abstract-v1", "RESEARCHER_PROFILE", A, "2001-2002", "s1", None),
      VectorKeys.of("researcher-profile-v1", "COMMUNITY", A, "2001-2002", "s1", None),
      VectorKeys.of("researcher-profile-v1", "RESEARCHER_PROFILE", B, "2001-2002", "s1", None),
      VectorKeys.of("researcher-profile-v1", "RESEARCHER_PROFILE", A, "2003-2004", "s1", None),
      VectorKeys.of("researcher-profile-v1", "RESEARCHER_PROFILE", A, "2001-2002", "s2", None),
      VectorKeys.of("researcher-profile-v1", "RESEARCHER_PROFILE", A, "2001-2002", "s1", Some("c"))
    )
    assert(variants.forall(_.isRight) && (variants :+ base).distinct.size == 7)
    // The fixed formula: a hand-computable SHA-256 over the U+001F-joined parts.
    val parts = Vector(
      "vector-key",
      "v1",
      "researcher-profile-v1",
      "RESEARCHER_PROFILE",
      A,
      "2001-2002",
      "s1",
      ""
    )
    assert(base == Right("vk-v1-" + Sha256.hexOfUtf8(parts.mkString("\u001f"))))
  }

  test("blank parts and the reserved separator are refused") {
    assert(VectorKeys.of("i", "T", " ", "w", "s", None).isLeft)
    assert(VectorKeys.of("i", "T", "a\u001fb", "w", "s", None).isLeft)
    assert(VectorKeys.of("i", "T", "a", "w", null, None).isLeft)
  }
}
