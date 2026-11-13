package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.config.RuntimeBounds

/** Feature tests of the `query-audit-v1` contract: content rule, shape rules, and bounds. */
class QueryAuditSpec extends AnyFunSuite {
  import Fixtures._

  private def errs(a: QueryAudit): Vector[ValidationError] = Validator[QueryAudit].errors(a)

  /** The (path, code) pairs of the errors, for exact assertions. */
  private def found(a: QueryAudit): Set[(String, ValidationCode)] =
    errs(a).map(e => (e.path, e.code)).toSet

  private def rejects(a: QueryAudit, path: String, code: ValidationCode): Unit =
    assert(found(a).contains((path, code)), errs(a))

  private def decodeEdited(
      edit: ujson.Value => Unit
  ): Either[Vector[ValidationError], QueryAudit] = {
    val js = ujson.read(Wire.encode(queryAudit))
    edit(js)
    Wire.decode[QueryAudit](ujson.write(js))
  }

  private val bounds = RuntimeBounds(6, 100, 30, 50, 2, 4000)

  test("both fixtures are valid and within the configured bounds") {
    assert(errs(queryAudit).isEmpty, errs(queryAudit))
    assert(errs(refusedQueryAudit).isEmpty, errs(refusedQueryAudit))
    assert(QueryAudit.checkBounds(queryAudit, bounds).isEmpty)
    assert(QueryAudit.checkBounds(refusedQueryAudit, bounds).isEmpty)
  }

  test("QueryAudit carries Provenance: it is not a provenance exemption") {
    assert(ProvenancePolicy.carriesProvenance(SchemaVersions.QueryAudit))
    assert(SchemaVersions.QueryAudit.current == "query-audit-v1")
    assert(SchemaVersions.QueryAudit.accepted == Set("query-audit-v1"))
  }

  test("the wire form holds no answer or claim text, only their hashes") {
    val json = Wire.encode(queryAudit)
    assert(!json.contains(claim.text))
    assert(!json.contains(answer.summary))
    val keys = ujson.read(json).obj.keySet
    Vector("summary", "text", "answer", "reasoning", "response").foreach(k =>
      assert(!keys.contains(k), k)
    )
    assert(!ujson.read(json)("claims")(0).obj.contains("text"))
  }

  // ---- provenance

  test("provenance must name SCHOLARCHAIN and the queryId") {
    val p = queryAudit.provenance
    rejects(
      queryAudit.copy(provenance = p.copy(sourceDataset = SourceType.Dblp)),
      "$.provenance.sourceDataset",
      ValidationCode.InvalidValue
    )
    rejects(
      queryAudit.copy(provenance = p.copy(sourceRecordId = "qry-other")),
      "$.provenance.sourceRecordId",
      ValidationCode.InvalidValue
    )
    rejects(queryAudit.copy(provenance = null), "$.provenance", ValidationCode.MissingProvenance)
  }

  // ---- plan and planner refusal

  test("a query without a plan states the planner's refusal and abstains") {
    rejects(
      refusedQueryAudit.copy(plannerRefusal = Vector.empty),
      "$.plannerRefusal",
      ValidationCode.MissingField
    )
    rejects(
      refusedQueryAudit.copy(abstained = false, abstentionReasons = Vector.empty),
      "$.abstained",
      ValidationCode.InvalidValue
    )
    rejects(
      refusedQueryAudit
        .copy(resolutions = Vector(resolvedName), resolvedResearcherIds = Vector(researcherA)),
      "$.resolutions",
      ValidationCode.InvalidValue
    )
  }

  test("a planned query has no planner refusal and the plan's queryId") {
    rejects(
      queryAudit.copy(plannerRefusal = Vector("PLAN_NOT_ALLOWLISTED")),
      "$.plannerRefusal",
      ValidationCode.InvalidValue
    )
    rejects(
      queryAudit.copy(plan = Some(auditPlan.copy(queryId = "qry-other"))),
      "$.plan.queryId",
      ValidationCode.InvalidValue
    )
    rejects(
      queryAudit.copy(plannerRefusal = Vector("not a token")),
      "$.plannerRefusal[0]",
      ValidationCode.MalformedId
    )
  }

  test("an invalid nested plan is rejected at its path") {
    rejects(
      queryAudit.copy(plan = Some(auditPlan.copy(window = Some(TimeWindow(2026, 2015))))),
      "$.plan.window",
      ValidationCode.InvalidWindow
    )
  }

  // ---- resolutions

  test("there is one resolution per plan name") {
    rejects(
      queryAudit.copy(resolutions = Vector(resolvedName)),
      "$.resolutions",
      ValidationCode.InvalidValue
    )
  }

  test("a researcher ID is set exactly when the name is RESOLVED") {
    rejects(
      queryAudit.copy(
        resolutions = Vector(resolvedName.copy(researcherId = None), ambiguousName),
        resolvedResearcherIds = Vector.empty
      ),
      "$.resolutions[0].researcherId",
      ValidationCode.InvalidValue
    )
    rejects(
      queryAudit.copy(
        resolutions = Vector(resolvedName, ambiguousName.copy(researcherId = Some(researcherB))),
        resolvedResearcherIds = Vector(researcherA, researcherB)
      ),
      "$.resolutions[1].researcherId",
      ValidationCode.InvalidValue
    )
  }

  test("AMBIGUOUS keeps its candidates; AMBIGUOUS and ABSTAINED state a reason") {
    rejects(
      queryAudit.copy(resolutions =
        Vector(resolvedName, ambiguousName.copy(candidateIds = Vector.empty))
      ),
      "$.resolutions[1].candidateIds",
      ValidationCode.MissingField
    )
    val abstainedName =
      NameResolutionAudit(NameResolutionStatus.Abstained, None, Vector.empty, Vector.empty)
    rejects(
      queryAudit.copy(resolutions = Vector(resolvedName, abstainedName)),
      "$.resolutions[1].reasons",
      ValidationCode.MissingField
    )
    assert(
      errs(
        queryAudit.copy(resolutions =
          Vector(resolvedName, abstainedName.copy(reasons = Vector("RESOLVER_NO_CANDIDATES")))
        )
      ).isEmpty
    )
  }

  test("candidate IDs are distinct researcher IDs") {
    rejects(
      queryAudit.copy(resolutions =
        Vector(resolvedName, ambiguousName.copy(candidateIds = Vector(researcherA, researcherA)))
      ),
      "$.resolutions[1].candidateIds",
      ValidationCode.InvalidValue
    )
    rejects(
      queryAudit.copy(resolutions =
        Vector(resolvedName, ambiguousName.copy(candidateIds = Vector(researcherA, workId)))
      ),
      "$.resolutions[1].candidateIds[1]",
      ValidationCode.MalformedId
    )
  }

  test("resolvedResearcherIds equals the RESOLVED IDs of resolutions, in order") {
    rejects(
      queryAudit.copy(resolvedResearcherIds = Vector.empty),
      "$.resolvedResearcherIds",
      ValidationCode.InvalidValue
    )
    rejects(
      queryAudit.copy(resolvedResearcherIds = Vector(researcherB)),
      "$.resolvedResearcherIds",
      ValidationCode.InvalidValue
    )
  }

  test("versioned ScholarChain identity researcher IDs are accepted everywhere") {
    assert(identityResearcher.startsWith(IdNamespace.ResearcherIdentity + ":v1:"))
    val identityAudit = queryAudit.copy(
      resolutions = Vector(
        resolvedName.copy(
          researcherId = Some(identityResearcher),
          candidateIds = Vector(identityResearcher)
        ),
        ambiguousName.copy(candidateIds = Vector(identityResearcher, researcherB))
      ),
      resolvedResearcherIds = Vector(identityResearcher)
    )
    assert(errs(identityAudit).isEmpty, errs(identityAudit))
    // The wire form round-trips and stays valid.
    assert(Wire.decode[QueryAudit](Wire.encode(identityAudit)) == Right(identityAudit))
  }

  test("a non-researcher namespace is still rejected at every researcher-ID field") {
    val wrong = queryAudit.copy(
      resolutions = Vector(
        resolvedName.copy(researcherId = Some(workId), candidateIds = Vector(coauthorEdgeId)),
        ambiguousName.copy(candidateIds = Vector(identityResearcher, runId))
      ),
      resolvedResearcherIds = Vector(workId)
    )
    Vector(
      "$.resolutions[0].researcherId",
      "$.resolutions[0].candidateIds[0]",
      "$.resolutions[1].candidateIds[1]",
      "$.resolvedResearcherIds[0]"
    ).foreach(p => rejects(wrong, p, ValidationCode.MalformedId))
    // A malformed identity ID (bad digest) is rejected too.
    val badIdentity = IdNamespace.ResearcherIdentity + ":v1:not-hex"
    rejects(
      queryAudit.copy(
        resolutions = Vector(
          resolvedName.copy(researcherId = Some(badIdentity), candidateIds = Vector(badIdentity)),
          ambiguousName
        ),
        resolvedResearcherIds = Vector(badIdentity)
      ),
      "$.resolvedResearcherIds[0]",
      ValidationCode.MalformedId
    )
  }

  // ---- bundle and evidence

  test("the bundle ID is recomputed from queryId and evidenceIds") {
    rejects(
      queryAudit.copy(
        evidenceIds = Vector(metricEvidence.evidenceId),
        citedEvidenceIds = Vector(metricEvidence.evidenceId)
      ),
      "$.evidenceBundleId",
      ValidationCode.IdMismatch
    )
    // Item order does not change the bundle ID.
    assert(errs(queryAudit.copy(evidenceIds = queryAudit.evidenceIds.reverse)).isEmpty)
  }

  test("a bundle has evidence, and evidence IDs are distinct") {
    rejects(
      queryAudit.copy(evidenceIds = Vector.empty, citedEvidenceIds = Vector.empty),
      "$.evidenceIds",
      ValidationCode.MissingField
    )
    rejects(
      queryAudit.copy(evidenceIds = queryAudit.evidenceIds :+ metricEvidence.evidenceId),
      "$.evidenceIds",
      ValidationCode.InvalidValue
    )
  }

  test("evidenceIds are bounded by the plan's maxEvidenceItems") {
    val plan = auditPlan.copy(limits = auditPlan.limits.copy(maxEvidenceItems = 1))
    rejects(queryAudit.copy(plan = Some(plan)), "$.evidenceIds", ValidationCode.InvalidValue)
  }

  test("without a bundle there is no evidence, no run, no claim, and no answer") {
    val noBundle = queryAudit.copy(evidenceBundleId = None)
    Vector("$.evidenceIds", "$.metricVersions", "$.graphRunIds", "$.semanticRunIds", "$.claims")
      .foreach(p => rejects(noBundle, p, ValidationCode.InvalidValue))
    rejects(noBundle, "$.answerSha256", ValidationCode.InvalidValue)
    rejects(
      refusedQueryAudit.copy(evidenceBundleId = Some(bundle.bundleId)),
      "$.evidenceBundleId",
      ValidationCode.InvalidValue
    )
  }

  test("cited evidence is a distinct subset of evidenceIds, present only with an answer") {
    rejects(
      queryAudit.copy(citedEvidenceIds = Vector(dblpSourceEvidence.evidenceId)),
      "$.citedEvidenceIds[0]",
      ValidationCode.InvalidValue
    )
    rejects(
      queryAudit.copy(citedEvidenceIds =
        Vector(metricEvidence.evidenceId, metricEvidence.evidenceId)
      ),
      "$.citedEvidenceIds",
      ValidationCode.InvalidValue
    )
    val noAnswer = queryAudit.copy(
      overallStatus = None,
      answerSha256 = None,
      abstained = true,
      abstentionReasons = Vector("NO_DRAFT")
    )
    rejects(noAnswer, "$.citedEvidenceIds", ValidationCode.InvalidValue)
    rejects(noAnswer, "$.claims", ValidationCode.InvalidValue)
    assert(errs(noAnswer.copy(citedEvidenceIds = Vector.empty, claims = Vector.empty)).isEmpty)
  }

  test("run IDs are distinct run IDs, at most one per evidence item") {
    rejects(
      queryAudit.copy(graphRunIds = Vector(runId, runId)),
      "$.graphRunIds",
      ValidationCode.InvalidValue
    )
    rejects(
      queryAudit.copy(semanticRunIds = Vector("run-1")),
      "$.semanticRunIds[0]",
      ValidationCode.MalformedId
    )
    rejects(
      queryAudit.copy(graphRunIds = Vector(runId, runId2, fixtureRun3)),
      "$.graphRunIds",
      ValidationCode.InvalidValue
    )
  }

  private def fixtureRun3: String =
    ok(RunId.of(Stage, CodeVersion, InputManifestDigest, ConfigDigest, "0" * 32))

  // ---- versions, hashes, tokens, latency

  test("version lists are distinct and non-empty strings; template hashes are content hashes") {
    rejects(
      queryAudit.copy(promptVersions = Vector("p", "p")),
      "$.promptVersions",
      ValidationCode.InvalidValue
    )
    rejects(
      queryAudit.copy(stageVersions = Vector(" ")),
      "$.stageVersions[0]",
      ValidationCode.InvalidValue
    )
    rejects(
      queryAudit.copy(promptTemplateHashes = Vector("abc")),
      "$.promptTemplateHashes[0]",
      ValidationCode.InvalidValue
    )
    rejects(
      queryAudit.copy(answerSha256 = Some("sha256:XYZ")),
      "$.answerSha256",
      ValidationCode.InvalidValue
    )
  }

  test("token counts: non-negative, distinct stages, none without a model attempt") {
    val t = queryAudit.tokens(1)
    rejects(
      queryAudit.copy(tokens = Vector(t.copy(reportedInputTokens = Some(-1L)))),
      "$.tokens[0].reportedInputTokens",
      ValidationCode.InvalidValue
    )
    rejects(
      queryAudit.copy(tokens = Vector(t.copy(attempts = -1))),
      "$.tokens[0].attempts",
      ValidationCode.InvalidValue
    )
    rejects(
      queryAudit.copy(tokens = Vector(t.copy(attempts = 0))),
      "$.tokens[0].attempts",
      ValidationCode.InvalidValue
    )
    rejects(queryAudit.copy(tokens = Vector(t, t)), "$.tokens", ValidationCode.InvalidValue)
  }

  test("stage latencies: non-negative, distinct stages, each at most the total") {
    val s = queryAudit.stageLatencyMillis.head
    rejects(
      queryAudit.copy(stageLatencyMillis = Vector(s.copy(millis = 651L))),
      "$.stageLatencyMillis[0].millis",
      ValidationCode.InvalidValue
    )
    rejects(
      queryAudit.copy(stageLatencyMillis = Vector(s.copy(millis = -1L))),
      "$.stageLatencyMillis[0].millis",
      ValidationCode.InvalidValue
    )
    rejects(
      queryAudit.copy(stageLatencyMillis = Vector(s, s)),
      "$.stageLatencyMillis",
      ValidationCode.InvalidValue
    )
    rejects(queryAudit.copy(latencyMillis = -1L), "$.latencyMillis", ValidationCode.InvalidValue)
  }

  // ---- answer, claims, abstention

  test("overallStatus and answerSha256 are both set or both absent") {
    rejects(
      queryAudit.copy(overallStatus = None),
      "$.overallStatus",
      ValidationCode.InvalidValue
    )
    rejects(
      refusedQueryAudit.copy(overallStatus = Some(VerificationStatus.Unsupported)),
      "$.overallStatus",
      ValidationCode.InvalidValue
    )
  }

  test("claims: distinct IDs, token codes, and a content hash of the checked text") {
    val c = queryAudit.claims.head
    rejects(queryAudit.copy(claims = Vector(c, c)), "$.claims", ValidationCode.InvalidValue)
    rejects(
      queryAudit.copy(claims = Vector(c.copy(textSha256 = claim.text))),
      "$.claims[0].textSha256",
      ValidationCode.InvalidValue
    )
    rejects(
      queryAudit.copy(claims = Vector(c.copy(codes = Vector("has space")))),
      "$.claims[0].codes[0]",
      ValidationCode.MalformedId
    )
  }

  test("abstained holds exactly when there are abstention reasons") {
    rejects(
      queryAudit.copy(abstained = true),
      "$.abstentionReasons",
      ValidationCode.InvalidValue
    )
    rejects(
      queryAudit.copy(abstentionReasons = Vector("NO_GROUNDED_CLAIM")),
      "$.abstentionReasons",
      ValidationCode.InvalidValue
    )
    // An abstaining answer over a bundle is allowed.
    assert(
      errs(
        queryAudit.copy(abstained = true, abstentionReasons = Vector("NO_GROUNDED_CLAIM"))
      ).isEmpty
    )
  }

  test("a query that did not abstain has an answer") {
    rejects(
      queryAudit.copy(
        overallStatus = None,
        answerSha256 = None,
        citedEvidenceIds = Vector.empty,
        claims = Vector.empty
      ),
      "$.answerSha256",
      ValidationCode.MissingField
    )
  }

  // ---- wire nulls and unknown tokens

  test("JSON nulls in list fields are MISSING_FIELD, not a crash") {
    Vector("resolutions", "evidenceIds", "claims", "tokens", "stageLatencyMillis").foreach { k =>
      val r = decodeEdited(o => o(k) = ujson.Null)
      assert(
        r.left.toOption.exists(
          _.exists(e =>
            e.path == s"$$.$k" && e.code ==
              ValidationCode.MissingField
          )
        ),
        s"$k: $r"
      )
    }
  }

  test("an unknown resolution status or verification status token fails decoding") {
    val r1 = decodeEdited(o => o("resolutions")(0)("status") = ujson.Str("GUESSED"))
    assert(r1.left.toOption.map(_.map(_.code)) == Some(Vector(ValidationCode.DecodeFailure)))
    val r2 = decodeEdited(o => o("overallStatus") = ujson.Str("PROBABLY"))
    assert(r2.left.toOption.map(_.map(_.code)) == Some(Vector(ValidationCode.DecodeFailure)))
  }

  // ---- configured bounds

  test("checkBounds rejects evidence above the configured maxEvidenceItems") {
    val r = QueryAudit.checkBounds(queryAudit, bounds.copy(maxEvidenceItems = 1))
    assert(r.map(e => (e.path, e.code)).contains(("$.evidenceIds", ValidationCode.InvalidValue)), r)
  }

  test("checkBounds applies the plan bounds at the plan's path") {
    val r = QueryAudit.checkBounds(queryAudit, bounds.copy(maxPathDepth = 2))
    assert(
      r.map(e => (e.path, e.code)) == Vector(
        ("$.plan.limits.maxPathDepth", ValidationCode.InvalidValue)
      ),
      r
    )
  }
}
