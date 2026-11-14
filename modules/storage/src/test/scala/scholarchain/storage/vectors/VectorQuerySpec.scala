package scholarchain.storage.vectors

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{SourceType, TimeWindow}
import scholarchain.storage.fakes._
import scholarchain.storage.fakes.VectorFixtures._
import scholarchain.storage.ports._
import scholarchain.storage.ports.MetadataCondition._

class VectorFiltersSpec extends AnyFunSuite {
  private def rendered(c: MetadataCondition) = VectorFilters.render(c, maxListValues = 8)

  test("each supported field renders to the S3 Vectors filter syntax") {
    import VectorFilters._
    val cases: Vector[(MetadataCondition, String)] = Vector(
      researcher(A) -> s"""{"researcherIds":{"$$in":["$A"]}}""",
      researcher(A, B) -> s"""{"researcherIds":{"$$in":["$A","$B"]}}""",
      community("community-7") -> """{"communityIds":{"$in":["community-7"]}}""",
      topic(Topic) -> s"""{"topicIds":{"$$in":["$Topic"]}}""",
      institution(Institution) -> s"""{"institutionIds":{"$$in":["$Institution"]}}""",
      source(SourceType.Dblp, SourceType.OpenAlex) -> """{"sources":{"$in":["DBLP","OPENALEX"]}}""",
      documentType("RESEARCHER_PROFILE") -> """{"docType":{"$eq":"RESEARCHER_PROFILE"}}""",
      subject(A) -> s"""{"subjectId":{"$$eq":"$A"}}""",
      windowWithin(TimeWindow(2001, 2004)) ->
        """{"$and":[{"windowStart":{"$gte":2001}},{"windowEnd":{"$lte":2004}}]}""",
      windowOverlapping(TimeWindow(2002, 2003)) ->
        """{"$and":[{"windowStart":{"$lte":2003}},{"windowEnd":{"$gte":2002}}]}""",
      all(
        researcher(A),
        documentType("RESEARCHER_PROFILE"),
        windowWithin(TimeWindow(2001, 2002))
      ) ->
        (s"""{"$$and":[{"researcherIds":{"$$in":["$A"]}},{"docType":{"$$eq":"RESEARCHER_PROFILE"}},""" +
          """{"windowStart":{"$gte":2001}},{"windowEnd":{"$lte":2002}}]}""")
    )
    cases.foreach { case (c, expected) =>
      assert(rendered(c).map(ujson.write(_)) == Right(expected), c)
    }
  }

  test("conditions that the schema does not allow are refused") {
    assert(rendered(Equals("textKey", MetadataValue.Str("k"))).isLeft, "non-filterable key")
    assert(rendered(Equals("researcherIds", MetadataValue.Str(A))).isLeft, "$eq on a list key")
    assert(rendered(AnyOf("windowStart", Vector("2001"))).isLeft, "$in on a number key")
    assert(rendered(AtLeast("docType", 1)).isLeft, "$gte on a string key")
    assert(rendered(AnyOf("researcherIds", Vector.empty)).isLeft)
    assert(rendered(AnyOf("researcherIds", Vector(" "))).isLeft)
    assert(
      rendered(AnyOf("researcherIds", (1 to 9).map(_.toString).toVector)).left
        .exists(_.contains("max-list-values"))
    )
    assert(rendered(AllOf(Vector.empty)).isLeft)
    assert(rendered(Equals("anything", MetadataValue.Str("\"} , {\"$or\""))).isLeft)
  }
}

class BoundedVectorQuerySpec extends AnyFunSuite {
  private def seeded(): VectorEnv = {
    val env = new VectorEnv
    val r = env.write(
      doc(subject = A, text = "A works on graphs", window = TimeWindow(2001, 2002)),
      doc(
        subject = B,
        text = "B works on databases",
        window = TimeWindow(2003, 2004),
        attrs = attributes(Vector(B))
      ),
      doc(
        subject = GraphFixtures.C,
        text = "C works on graphs too",
        window = TimeWindow(2001, 2004),
        attrs = attributes(Vector(GraphFixtures.C)).copy(sources = Vector("ORCID"))
      )
    )
    assert(r.stored == 3, r.outcomes)
    env
  }

  test("results carry the text reference, model version, and subject, and honour filters") {
    val env = seeded()
    val q = embed("A works on graphs")
    val all =
      env.query.query("researcher-profile-v1", q, 5, None).fold(e => fail(e.message), identity)
    assert(all.size == 3)
    assert(all.head.subjectId == A && all.head.distance.exists(_ < 1e-6))
    assert(
      all.head.text.bucket == TestSupport.buckets.curated && all.head.text.key
        .contains("/semantic-context/")
    )
    assert(env.objects.objects.keySet.exists(l => l.key == all.head.text.key))
    assert(all.forall(_.modelVersion == Model))
    def subjects(c: MetadataCondition) =
      env.query.query("researcher-profile-v1", q, 5, Some(c)).map(_.map(_.subjectId).toSet)
    assert(subjects(VectorFilters.researcher(B)) == Right(Set(B)))
    assert(subjects(VectorFilters.source(SourceType.Orcid)) == Right(Set(GraphFixtures.C)))
    assert(subjects(VectorFilters.windowWithin(TimeWindow(2001, 2002))) == Right(Set(A)))
    assert(
      subjects(VectorFilters.windowOverlapping(TimeWindow(2002, 2003))) == Right(
        Set(A, B, GraphFixtures.C)
      )
    )
    assert(
      subjects(VectorFilters.all(VectorFilters.topic(Topic), VectorFilters.subject(B))) == Right(
        Set(B)
      )
    )
    assert(subjects(VectorFilters.community("community-8")) == Right(Set.empty))
    assert(subjects(VectorFilters.institution(Institution)).map(_.size) == Right(3))
    assert(subjects(VectorFilters.documentType("RESEARCHER_PROFILE")).map(_.size) == Right(3))
  }

  test("topK is bounded by the configured maximum") {
    val env = seeded()
    val q = embed("x")
    assert(env.query.query("researcher-profile-v1", q, 2, None).map(_.size) == Right(2))
    Vector(0, -1, 6).foreach { k =>
      val r = env.query.query("researcher-profile-v1", q, k, None)
      assert(r.left.exists(_.isInstanceOf[VectorQueryError.InvalidQuery]), k)
      assert(r.left.exists(_.message.contains("outside [1, 5]")))
    }
    assert(env.vectors.searches.map(_._2) == Vector(2), "refused queries never reach the store")
  }

  test("an unknown index, a wrong dimension, and a non-finite vector are refused") {
    val env = seeded()
    assert(
      env.query
        .query("researcher-profile-v9", embed("x"), 1, None)
        .left
        .exists(_.isInstanceOf[VectorQueryError.UnknownIndex])
    )
    assert(
      env.query
        .query("researcher-profile-v1", Vector(1f, 2f), 1, None)
        .left
        .exists(_.message.contains("dimension"))
    )
    assert(env.query.query("researcher-profile-v1", Vector(1f, Float.NaN, 1f, 1f), 1, None).isLeft)
    assert(env.vectors.searches.isEmpty)
  }

  test("a result with malformed metadata, or too many results, is refused") {
    val env = seeded()
    val name = "test-researcher-profile-v1"
    val (k, v) = env.vectors.vectors(name).head
    env.vectors.vectors(name)(k) = v.copy(metadata = v.metadata - VectorMetadataSchema.TextKey)
    val r = env.query.query("researcher-profile-v1", embed("x"), 5, None)
    assert(
      r.left.exists(e =>
        e.isInstanceOf[VectorQueryError.MalformedResult] && e.message.contains("textKey: missing")
      )
    )
    val flooding = new VectorSearchExecutor {
      def search(i: String, vec: Vector[Float], topK: Int, f: Option[ujson.Obj]) =
        Right(Vector.fill(topK + 1)(RawVectorHit("k", None, Map.empty)))
    }
    val q = new BoundedVectorQuery(flooding, env.limits, "b")
    assert(
      q.query("researcher-profile-v1", embed("x"), 2, None)
        .left
        .exists(_.message.contains("3 results for topK 2"))
    )
  }

  test("a result that names the same vector key twice is refused, even with valid metadata") {
    val env = seeded()
    val valid = env.vectors.vectors("test-researcher-profile-v1").toVector.sortBy(_._1)
    val (k0, v0) = valid(0)
    val (k1, v1) = valid(1)
    def executor(hits: Vector[RawVectorHit]) = new VectorSearchExecutor {
      def search(i: String, vec: Vector[Float], topK: Int, f: Option[ujson.Obj]) = Right(hits)
    }
    val dup = Vector(
      RawVectorHit(k0, Some(0.1), v0.metadata),
      RawVectorHit(k0, Some(0.1), v0.metadata),
      RawVectorHit(k1, Some(0.2), v1.metadata)
    )
    val r = new BoundedVectorQuery(executor(dup), env.limits, "b")
      .query("researcher-profile-v1", embed("x"), 5, None)
    assert(
      r.left.exists(e =>
        e.isInstanceOf[VectorQueryError.MalformedResult] && e.message.contains(k0) &&
          !e.message.contains(k1)
      ),
      r
    )
    // The control: the same hits without the repeat decode to one hit per key.
    val distinct = new BoundedVectorQuery(executor(dup.distinctBy(_.key)), env.limits, "b")
      .query("researcher-profile-v1", embed("x"), 5, None)
    assert(distinct.map(_.map(_.key)) == Right(Vector(k0, k1)), distinct)
  }
}
