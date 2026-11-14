package scholarchain.rag.semantic

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.*
import scholarchain.rag.RagTestSupport
import scholarchain.rag.agents.AgentTestSupport.{W2010, W2020}
import scholarchain.rag.planner.{PlanAllowlist, PlannedStep, PlanStep}
import scholarchain.storage.ports.VectorQueryError

/**
 * SemanticContextAgent: only allowlisted vector steps, bounded, with checked TEXT_CHUNK evidence.
 */
class SemanticContextAgentSpec extends AnyFunSuite {
  import SemanticFixtures.*

  private val explain = Vector(QueryIntent.SemanticExplanation)

  test("it runs one bounded query per distinct plan index, in step order, with the plan's topK") {
    val run = completed(agent().run(plan("Wanli Chang hardware design", explain)))
    assert(
      run.queries.map(q => (q.index, q.window, q.topK, q.outcome)) == Vector(
        ("researcher-profile-v1", "2020-2026", 5, "OK"),
        ("collaboration-community-v1", "2020-2026", 5, "OK"),
        ("paper-abstract-v1", "2020-2026", 5, "OK")
      )
    )
    assert(run.agentVersion == "semantic-context-agent-v1")
    assert(run.modelVersion == rag.embedding.modelVersion)
    assert(run.missing.forall(_.code == SemanticMissingCode.HitDropped))
    // context bound: context.max-items is 5
    assert(run.context.items.size == 5 && run.evidence.size == 5)
    // round-robin merge: the first three items come from the three indexes, in step order
    assert(
      run.evidence.take(3).map(_.index) ==
        Vector("researcher-profile-v1", "collaboration-community-v1", "paper-abstract-v1")
    )
    assert(run.evidence.take(3).forall(_.queryRank == 1))
    assert(run.evidence.map(_.contextId) == Vector("S1", "S2", "S3", "S4", "S5"))
  }

  test("every item is a valid TEXT_CHUNK with score, source pointer, chunk ID, and provenance") {
    val run = completed(agent().run(plan("Wanli Chang", explain)))
    run.evidence.zip(run.context.items).foreach { case (e, ctx) =>
      val i = e.item
      assert(Wire.validate(i).isRight, Wire.validate(i))
      assert(EvidenceId.ofItem(i) == Right(i.evidenceId))
      assert(i.evidenceType == EvidenceType.TextChunk)
      assert(i.metric.isEmpty && i.value.isEmpty && i.graphPath.isEmpty && i.communityId.isEmpty)
      assert(i.chunkId.contains(i.targetId) && StableId.isWellFormed(i.targetId, Vector("chunk")))
      assert(i.sourceUri == s"s3://${ctx.text.bucket}/${ctx.text.key}")
      assert(i.textHash.contains(ctx.text.sha256), "the evidence binds exactly the embedded text")
      assert(i.text.contains(ctx.documentText))
      assert(e.distance == ctx.distance && i.score == ctx.distance.get)
      assert(i.provenance.runId == RagTestSupport.Fixture.RunId)
      assert(i.provenance.snapshot == RagTestSupport.Fixture.Snapshot)
      assert(i.provenance.sourceDataset == SourceType.ScholarChain)
      assert(i.provenance.producer == SemanticEvidence.Producer)
      assert(i.provenance.policyVersion.contains(ctx.templateId))
      assert(i.provenance.derivedFrom == Vector(ctx.vectorKey))
      assert(i.window.contains(W2020))
      assert(e.modelVersion == rag.embedding.modelVersion)
      // the text pointer leads back to exactly the cited text
      val bytes = index.read(ctx.text, Long.MaxValue).toOption.flatten.get
      assert(Sha256.contentHash(new String(bytes, "UTF-8")) == i.textHash.get)
    }
    val top = run.evidence.head
    assert(top.subjectId == WanliId && top.documentType == "RESEARCHER_PROFILE")
    // a work document names its work; a profile does not
    assert(top.item.workId.isEmpty)
    run.evidence
      .filter(_.documentType == "WORK")
      .foreach(e => assert(e.item.workId.contains(e.subjectId)))
  }

  test("each intent's vector steps pick their indexes; non-vector plans make no vector call") {
    def indexes(intents: Vector[QueryIntent], names: Vector[String] = Vector.empty) =
      completed(agent().run(plan("collaboration in hardware", intents, names))).queries.map(_.index)
    assert(
      indexes(Vector(QueryIntent.TopicFilter)) == Vector(
        "researcher-profile-v1",
        "paper-abstract-v1"
      )
    )
    assert(indexes(Vector(QueryIntent.InstitutionFilter)) == Vector("topic-institution-summary-v1"))
    assert(
      indexes(
        Vector(QueryIntent.ShortestPath, QueryIntent.SemanticExplanation),
        Vector("A", "B")
      ) ==
        Vector(
          "researcher-profile-v1",
          "collaboration-community-v1",
          "paper-abstract-v1",
          "collaboration-path-v1"
        )
    )
    // the same index asked for by two intents is queried once
    assert(
      indexes(Vector(QueryIntent.TopicFilter, QueryIntent.SemanticExplanation)) ==
        Vector("researcher-profile-v1", "paper-abstract-v1", "collaboration-community-v1")
    )
    // a private index: the shared SemanticFixtures.index is queried by suites running in parallel
    val own = indexOf()
    val none = completed(
      agent(port = own, reader = own).run(
        plan(
          "who has most coauthors",
          Vector(QueryIntent.ResearcherRanking),
          metric = Some(CollaborationMetric.DistinctCoauthorCount)
        )
      )
    )
    assert(own.queries == 0, "a plan with no vector step queries nothing")
    assert(none.queries.isEmpty && none.evidence.isEmpty && none.missing.isEmpty)
    // the private counter does count: a vector plan on the same index makes exactly its calls
    val one = completed(agent(port = own, reader = own).run(plan("Wanli Chang", explain)))
    assert(one.queries.size == 3 && own.queries == 3)
  }

  test("queries are bounded by semantic.max-vector-queries; the rest is missing evidence") {
    val run =
      completed(
        agent(overrides = "scholarchain.rag.agents.semantic.max-vector-queries = 2").run(
          plan("Wanli Chang", explain)
        )
      )
    assert(run.queries.map(_.outcome) == Vector("OK", "OK", SemanticMissingCode.QueryBound))
    assert(
      run.missing.exists(m =>
        m.code == SemanticMissingCode.QueryBound && m.operation == "vector:paper-abstract-v1"
      )
    )
    assert(run.evidence.forall(_.index != "paper-abstract-v1"))
  }

  test("comparison windows are queried separately and each query sees only its own window") {
    val run = completed(
      agent().run(
        plan(
          "Wanli Chang",
          Vector(QueryIntent.TemporalComparison, QueryIntent.SemanticExplanation),
          names = Vector("Wanli Chang"),
          comparison = Vector(W2010, W2020)
        )
      )
    )
    assert(run.windows == Vector("2010-2019", "2020-2026"))
    assert(run.queries.size == 6)
    assert(
      run.queries.filter(_.window == "2010-2019").forall(q => q.outcome == "OK" && q.hits == 0)
    )
    assert(run.missing.count(_.code == SemanticMissingCode.NoHits) == 3)
    assert(run.evidence.nonEmpty && run.evidence.forall(_.window == "2020-2026"))
  }

  test("plans that are invalid, over bounds, not allowlisted, or on unknown windows are refused") {
    val ok = plan("Wanli Chang", explain)
    val counting = new FailingVectors(None)
    def refuse(ep: scholarchain.rag.planner.ExecutionPlan) = refused(agent(port = counting).run(ep))
    assert(refuse(null) == Vector(SemanticContextAgent.PlanInvalid))
    assert(
      refuse(ok.copy(plan = ok.plan.copy(question = ""))) == Vector(
        SemanticContextAgent.PlanInvalid
      )
    )
    assert(
      refuse(plan("q", explain, vectorLimit = 21)) == Vector(SemanticContextAgent.PlanOverBounds)
    )
    // a step for an index outside the allowlist, or a step the allowlist does not derive
    val rogue = ok.copy(steps =
      ok.steps :+ PlannedStep(
        Some(QueryIntent.SemanticExplanation),
        QueryOperation.SemanticContext,
        PlanStep.VectorSearch("all-vectors")
      )
    )
    assert(refuse(rogue) == Vector(SemanticContextAgent.PlanNotAllowlisted))
    assert(
      refuse(ok.copy(allowlistVersion = "plan-allowlist-v0")) == Vector(
        SemanticContextAgent.PlanNotAllowlisted
      )
    )
    assert(
      refuse(plan("q", explain, window = Some(TimeWindow(2000, 2005)))) == Vector(
        SemanticContextAgent.WindowNotAvailable
      )
    )
    assert(counting.calls == 0, "a refused plan makes no vector call")
    assert(PlanAllowlist.VectorIndexes.size == 5)
  }

  test(
    "port errors, port exceptions, and embedding failures become missing evidence, never a throw"
  ) {
    val errs = Vector(
      VectorQueryError.UnknownIndex("x") -> SemanticMissingCode.UnknownIndex,
      VectorQueryError.InvalidQuery("x") -> SemanticMissingCode.InvalidQuery,
      VectorQueryError.MalformedResult("x") -> SemanticMissingCode.MalformedResult,
      VectorQueryError.Store(
        scholarchain.storage.ports.StorageError.Transient("q", "x")
      ) -> SemanticMissingCode.StoreError
    )
    errs.foreach { case (e, code) =>
      val run =
        completed(agent(port = new FailingVectors(Some(e))).run(plan("Wanli Chang", explain)))
      assert(run.queries.map(_.outcome).distinct == Vector(code))
      assert(run.evidence.isEmpty && run.missing.map(_.code).distinct == Vector(code))
    }
    val thrown = completed(
      agent(port = new FailingVectors(None, throwing = true)).run(plan("Wanli Chang", explain))
    )
    assert(thrown.missing.map(_.code).distinct == Vector(SemanticMissingCode.StoreException))

    val failing = new FailingEmbedder(rag.embedding.modelVersion, rag.embedding.dimensions)
    val counting = new FailingVectors(None)
    val noEmbed =
      completed(agent(port = counting, embedding = failing).run(plan("Wanli Chang", explain)))
    assert(noEmbed.missing.map(_.code) == Vector(SemanticMissingCode.EmbeddingFailed))
    assert(
      failing.calls == 1 && counting.calls == 0,
      "embedded once; nothing queried after a failure"
    )
  }

  test("the query is embedded once with the configured model version policy") {
    val other =
      new FailingEmbedder("embedding-model-v1|bedrock|m|dim=512|normalized|embedding-input-v1", 512)
    val run = completed(agent(embedding = other).run(plan("Wanli Chang", explain)))
    assert(run.missing.map(_.code) == Vector(SemanticMissingCode.EmbeddingFailed))
    assert(other.calls == 0, "a port with another model version is refused before any call")
  }

  test("hits from another model version are dropped and never become evidence") {
    val stale = new scholarchain.storage.ports.VectorQueryPort {
      def query(
          i: String,
          v: Vector[Float],
          k: Int,
          f: Option[scholarchain.storage.ports.MetadataCondition]
      ) =
        index
          .query(i, v, k, f)
          .map(
            _.map(
              _.copy(modelVersion =
                "embedding-model-v1|bedrock|m|dim=512|normalized|embedding-input-v1"
              )
            )
          )
    }
    val run = completed(agent(port = stale).run(plan("Wanli Chang", explain)))
    assert(run.evidence.isEmpty && run.context.items.isEmpty)
    assert(
      run.missing.nonEmpty && run.missing.forall(m =>
        m.code == SemanticMissingCode.HitDropped && m.detail.contains("MODEL_VERSION_MISMATCH")
      )
    )
  }

  test("the run is deterministic") {
    val a = completed(agent().run(plan("Natsue Yoshimura community", explain)))
    val b = completed(agent().run(plan("Natsue Yoshimura community", explain)))
    assert(a.evidence.map(_.item) == b.evidence.map(_.item))
    assert(a.queries == b.queries)
  }

  test("SemanticEvidence can only be built from a checked context item") {
    assertDoesNotCompile(
      "new SemanticEvidence(null, \"S1\", \"i\", \"d\", \"s\", \"w\", \"k\", 1, 1, None, \"m\", \"t\")"
    )
    assertDoesNotCompile(
      "SemanticEvidence(null, \"S1\", \"i\", \"d\", \"s\", \"w\", \"k\", 1, 1, None, \"m\", \"t\")"
    )
    val e = completed(agent().run(plan("Wanli Chang", explain))).evidence.head
    assertDoesNotCompile("e.copy(contextId = \"S9\")")
    assert(e.contextId == "S1")
  }
}
