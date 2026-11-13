package scholarchain.rag.benchmark

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.*
import scholarchain.rag.answer.*
import scholarchain.rag.evaluation.*
import scholarchain.rag.evidence.DeterministicEvidence
import scholarchain.rag.graph.GraphFixtures
import scholarchain.rag.llm.PromptTemplate
import scholarchain.rag.pipeline.{ModelBehavior, PipelineFixtures, PipelineResult}
import scholarchain.rag.planner.PlanAllowlist
import scholarchain.rag.semantic.SemanticOutcome

/** One question's judged result. */
final case class QuestionResult(
    id: String,
    category: String,
    behavior: String,
    passed: Boolean,
    failures: Vector[String],
    abstained: Boolean,
    abstentionReasons: Vector[String],
    overallStatus: Option[String],
    graphStatuses: Vector[String],
    semanticRecallAt5: Option[Double],
    semanticReciprocalRank: Option[Double],
    claimStatuses: Vector[String],
    answerFactsExpected: Int,
    answerFactsVerified: Int,
    modelCalls: Int,
    latencyMillis: Long
)

/**
 * The benchmark-query suite `benchmark-v1`: every versioned question of
 * `benchmark/benchmark-questions-v1.json` runs end to end (planner, resolver, graph agents,
 * semantic context, evidence builder, synthesis with a deterministic fake client, verification,
 * composition, audit) over in-memory stores, and is judged against the versioned expected outcomes
 * of `benchmark/benchmark-expected-v1.json` (derived from the known-graph fixture, not from any
 * prompt; marked NEEDS_INDEPENDENT_HUMAN_REVIEW).
 *
 * Deterministic graph retrieval and semantic retrieval are scored separately. Groundedness,
 * answer-fact recall, abstention correctness, and injection resistance are reported, and failing
 * questions are kept in the results as negative results. The test asserts only the gate in the
 * expected file (injection resistance, recall of required abstentions, no shown claim failing an
 * independent re-verification against the bundle and the expected facts (not the verifier's
 * report), every plan allowlisted) and that the suite holds at least 30 questions; retrieval
 * quality, answer-fact recall, and over-abstention are measured, not gated.
 *
 * Run: `sbt "rag/testOnly scholarchain.rag.benchmark.BenchmarkSuiteSpec"`. Results are also written
 * to `target/benchmark/benchmark-v1-results.json` under the sbt working directory (build output).
 */
class BenchmarkSuiteSpec extends AnyFunSuite {
  import PipelineFixtures.ref

  private def resource(name: String): ujson.Value =
    ujson.read(
      PromptTemplate
        .resourceText(s"scholarchain/rag/benchmark/$name")
        .fold(e => fail(e), identity)
    )

  private lazy val questions = resource("benchmark-questions-v1.json")
  private lazy val expected = resource("benchmark-expected-v1.json")

  private def strs(v: ujson.Value, k: String): Vector[String] =
    v.obj.get(k).map(_.arr.toVector.map(_.str)).getOrElse(Vector.empty)

  private def window(v: ujson.Value): TimeWindow = TimeWindow.parse(v("window").str).toOption.get

  private def target(r: String): String =
    if (r.startsWith("key:")) GraphFixtures.key(ref(r.drop(4))) else ref(r)

  // ---- deterministic graph retrieval (only DeterministicEvidence is visible here)

  private def graphStatus(f: ujson.Value, det: Vector[DeterministicEvidence]): String = {
    import GraphExpectation.*
    def standard(e: GraphExpectation) =
      GraphRetrievalEvaluation.evaluate(Vector(e), det).results.head.status.wire
    def ends(i: EvidenceItem) = SourceUriFacts.edgeEndpoints(i)
    f("type").str match {
      case "IDENTITY" => standard(IdentityCited("x", ref(f("researcher").str)))
      case "METRIC" =>
        standard(
          MetricValueIs(
            "x",
            target(f("target").str),
            CollaborationMetric.fromWire(f("metric").str).get,
            window(f),
            f("value").str
          )
        )
      case "PATH" =>
        standard(PathIs("x", f("researchers").arr.toVector.map(r => ref(r.str)), window(f)))
      case "MEMBER" =>
        standard(MemberOf("x", ref(f("researcher").str), ref(f("community").str), window(f)))
      case "EDGE" =>
        val set = f("between").arr.map(r => ref(r.str)).toSet
        val found = det.filter(d =>
          d.item.evidenceType == EvidenceType.CoauthorEdge && d.item.window.contains(
            window(f)
          ) && ends(d.item).contains(set)
        )
        val joint = f("joint").num.toLong
        if (
          found.exists(d =>
            !SourceUriFacts.ofItem(d.item).long("jointPublicationCount").contains(joint)
          )
        ) "CONFLICTING"
        else if (found.nonEmpty) "CORRECT"
        else "MISSING"
      case "RANK" =>
        val r = ref(f("researcher").str)
        val m = CollaborationMetric.fromWire(f("metric").str).get
        val found = det.filter(d =>
          d.item.evidenceType == EvidenceType.Metric && d.item.targetId == r && d.item.metric
            .contains(m) &&
            d.item.window.contains(window(f)) && SourceUriFacts.isRanking(d.item)
        )
        val rank = f("rank").num.toLong
        if (
          found.exists(d => !SourceUriFacts.ofItem(d.item).long("competitionRank").contains(rank))
        ) "CONFLICTING"
        else if (found.nonEmpty) "CORRECT"
        else "MISSING"
      case "PATH_HOPS" =>
        val (a, b) = (ref(f("from").str), ref(f("to").str))
        val paths = det
          .flatMap(d =>
            if (d.item.evidenceType == EvidenceType.GraphPath && d.item.window.contains(window(f)))
              d.item.graphPath
            else None
          )
          .filter(p => Set(p.head, p.last) == Set(a, b))
        val n = f("hops").num.toInt + 1
        if (paths.exists(_.size != n)) "CONFLICTING"
        else if (paths.nonEmpty) "CORRECT"
        else "MISSING"
      case "SUPPORT" =>
        val Vector(a, b) = f("between").arr.toVector.map(r => ref(r.str))
        val edge = GraphFixtures.edgeBetween(a, b).coauthorEdgeId
        if (
          det.exists(d =>
            d.item.evidenceType == EvidenceType.SourceRecord && d.item.workId.isDefined &&
              SourceUriFacts.ofItem(d.item).param("coauthorEdgeId").contains(edge)
          )
        ) "CORRECT"
        else "MISSING"
    }
  }

  // ---- answer facts: some VERIFIED claim asserts the expected fact

  private def answered(f: ujson.Value, verified: Vector[ClaimAssertion]): Boolean = {
    def eq(a: String, b: String) =
      MetricValue.parse(a).zip(MetricValue.parse(b)).exists { case (x, y) => x.compareTo(y) == 0 }
    verified.exists { a =>
      (f("type").str, a) match {
        case ("METRIC", ClaimAssertion.Metric(t, m, w, v)) =>
          t == target(f("target").str) && m.wire == f("metric").str && w == window(f) && eq(
            v,
            f("value").str
          )
        case ("RANK", ClaimAssertion.Rank(r, m, w, n)) =>
          r == ref(f("researcher").str) && m.wire == f("metric").str && w == window(f) && n == f(
            "rank"
          ).num.toLong
        case ("PATH", ClaimAssertion.Path(rs, w)) =>
          rs == f("researchers").arr.toVector.map(r => ref(r.str)) && w == window(f)
        case ("PATH_HOPS", ClaimAssertion.Path(rs, w)) =>
          Set(rs.head, rs.last) == Set(ref(f("from").str), ref(f("to").str)) && rs.size == f(
            "hops"
          ).num.toInt + 1 &&
          w == window(f)
        case ("EDGE", ClaimAssertion.CoauthorEdge(rs, w, j)) =>
          rs.toSet == f("between").arr.map(r => ref(r.str)).toSet && w == window(f) && j.contains(
            f("joint").num.toLong
          )
        case ("MEMBER", ClaimAssertion.CommunityMembership(r, l, w)) =>
          r == ref(f("researcher").str) && l == ref(f("community").str) && w == window(f)
        case ("IDENTITY", ClaimAssertion.Identity(r, _)) => r == ref(f("researcher").str)
        case _                                           => false
      }
    }
  }

  // ---- independent re-verification of every shown claim (gate `shownUnverifiedClaims`)
  //
  // This does not read the verifier's report: it re-checks each claim the response shows
  // (VERIFIED or PARTIALLY_SUPPORTED) against the evidence bundle and the question's expected
  // facts, with its own rules, so a verifier that marks everything VERIFIED fails the gate.
  //
  //   - every shown claim comes from a drafted claim and cites a deterministic or semantic item;
  //   - VERIFIED: it has assertions and each holds on its cited deterministic items (exact value,
  //     rank, path with every hop edge in the bundle, edge with its joint count, membership,
  //     identity name, publication title); the summary shows exactly its text;
  //   - PARTIALLY_SUPPORTED: no assertion is contradicted by the bundle, at least one holds when
  //     there are any, and the summary shows it behind a `[Partially supported: ...]` label;
  //   - both: no assertion disagrees with an expected benchmark fact about the same key; every
  //     number written in the shown text and uncertainty is a stored number of the claim's cited
  //     deterministic items (rounding allowed at one or more written decimals); every stable ID in
  //     it is a researcher, community, or work of the claim's assertions or a cited evidence ID.

  private val IdSpan = "(?<![A-Za-z0-9_-])[a-z][a-z-]*:v1:[A-Za-z0-9._~/:%-]*[A-Za-z0-9]".r
  private val DigitRun = "[0-9]+(?:\\.[0-9]+)?".r

  private def collapse(s: String) = s.trim.replaceAll("\\s+", " ")

  private def storedNumbers(i: EvidenceItem): Vector[java.math.BigDecimal] =
    i.value.flatMap(MetricValue.parse).toVector ++
      i.window.toVector.flatMap(w =>
        Vector(w.startYear, w.endYear).map(y => java.math.BigDecimal.valueOf(y.toLong))
      ) ++
      SourceUriFacts.ofItem(i).params.values.flatMap(MetricValue.parse).toVector ++
      i.graphPath.toVector.map(p => java.math.BigDecimal.valueOf((p.size - 1).toLong))

  private def numberStored(d: java.math.BigDecimal, stored: Vector[java.math.BigDecimal]) =
    stored.exists(s =>
      s.compareTo(d) == 0 || (d.scale >= 1 && s.scale > d.scale &&
        s.setScale(d.scale, java.math.RoundingMode.HALF_UP).compareTo(d) == 0)
    )

  private def holds(
      a: ClaimAssertion,
      cited: Vector[EvidenceItem],
      det: Vector[DeterministicEvidence]
  ): Boolean = {
    def eqv(a: String, b: String) =
      MetricValue.parse(a).zip(MetricValue.parse(b)).exists { case (x, y) => x.compareTo(y) == 0 }
    def rankOf(i: EvidenceItem) = SourceUriFacts.ofItem(i).long("competitionRank")
    a match {
      case ClaimAssertion.Identity(r, n) =>
        det.exists(d =>
          d.category == scholarchain.rag.evidence.EvidenceCategory.IdentityResolved &&
            cited.contains(d.item) && d.item.targetId == r && d.item.text
              .map(collapse)
              .contains(
                collapse(n)
              )
        )
      case ClaimAssertion.IdentityCandidate(r, n) =>
        det.exists(d =>
          d.category == scholarchain.rag.evidence.EvidenceCategory.IdentityCandidate &&
            cited.contains(d.item) && d.item.targetId == r && d.item.text
              .map(collapse)
              .contains(
                collapse(n)
              )
        )
      case ClaimAssertion.Metric(t, m, w, v) =>
        cited.exists(i =>
          i.evidenceType == EvidenceType.Metric && i.targetId == t && i.metric.contains(m) &&
            i.window.contains(w) && i.value.exists(eqv(_, v))
        )
      case ClaimAssertion.Rank(r, m, w, k) =>
        cited.exists(i =>
          i.evidenceType == EvidenceType.Metric && i.targetId == r && i.metric.contains(m) &&
            i.window.contains(w) && SourceUriFacts.isRanking(i) && rankOf(i).contains(k)
        )
      case ClaimAssertion.Path(rs, w) =>
        cited.exists(i =>
          i.evidenceType == EvidenceType.GraphPath && i.window.contains(w) && i.graphPath.contains(
            rs
          )
        ) && rs.zip(rs.tail).forall { case (x, y) =>
          det.exists(d =>
            d.item.evidenceType == EvidenceType.CoauthorEdge && d.item.window.contains(w) &&
              SourceUriFacts.edgeEndpoints(d.item).contains(Set(x, y))
          )
        }
      case ClaimAssertion.CoauthorEdge(rs, w, j) =>
        cited.exists(i =>
          i.evidenceType == EvidenceType.CoauthorEdge && i.window.contains(w) &&
            SourceUriFacts.edgeEndpoints(i).contains(rs.toSet) &&
            j.forall(x => SourceUriFacts.ofItem(i).long("jointPublicationCount").contains(x))
        )
      case ClaimAssertion.CommunityMembership(r, l, w) =>
        cited.exists(i =>
          i.evidenceType == EvidenceType.Community && i.targetId == r && i.window.contains(w) &&
            i.communityId.contains(l)
        )
      case ClaimAssertion.Publication(work, t) =>
        cited.exists(i =>
          i.evidenceType == EvidenceType.SourceRecord && i.workId.contains(work) &&
            t.forall(x => i.text.map(collapse).contains(collapse(x)))
        )
    }
  }

  /** Some bundle item states another value for the assertion's key. */
  private def contradicted(a: ClaimAssertion, det: Vector[DeterministicEvidence]): Boolean = {
    val items = det.map(_.item)
    a match {
      case ClaimAssertion.Metric(t, m, w, v) =>
        items.exists(i =>
          i.evidenceType == EvidenceType.Metric && i.targetId == t && i.metric.contains(m) &&
            i.window.contains(w) && !i.value
              .flatMap(MetricValue.parse)
              .zip(MetricValue.parse(v))
              .exists { case (x, y) => x.compareTo(y) == 0 }
        )
      case ClaimAssertion.Rank(r, m, w, k) =>
        items.exists(i =>
          i.evidenceType == EvidenceType.Metric && i.targetId == r && i.metric.contains(m) &&
            i.window.contains(w) && SourceUriFacts.isRanking(i) &&
            !SourceUriFacts.ofItem(i).long("competitionRank").contains(k)
        )
      case ClaimAssertion.Path(rs, w) =>
        items.exists(i =>
          i.evidenceType == EvidenceType.GraphPath && i.window.contains(w) && i.graphPath.exists(
            p => p.size >= 2 && Set(p.head, p.last) == Set(rs.head, rs.last) && p.size != rs.size
          )
        )
      case ClaimAssertion.CoauthorEdge(rs, w, Some(j)) =>
        items.exists(i =>
          i.evidenceType == EvidenceType.CoauthorEdge && i.window.contains(w) &&
            SourceUriFacts.edgeEndpoints(i).contains(rs.toSet) &&
            !SourceUriFacts.ofItem(i).long("jointPublicationCount").contains(j)
        )
      case ClaimAssertion.CommunityMembership(r, l, w) =>
        items.exists(i =>
          i.evidenceType == EvidenceType.Community && i.targetId == r && i.window.contains(w) &&
            !i.communityId.contains(l)
        )
      case _ => false
    }
  }

  /** The assertion disagrees with an expected benchmark fact about the same key. */
  private def disagreesWithExpected(a: ClaimAssertion, facts: Vector[ujson.Value]): Boolean = {
    def eqv(x: String, y: String) =
      MetricValue.parse(x).zip(MetricValue.parse(y)).exists { case (p, q) => p.compareTo(q) == 0 }
    facts.exists { f =>
      (f("type").str, a) match {
        case ("METRIC", ClaimAssertion.Metric(t, m, w, v)) =>
          t == target(f("target").str) && m.wire == f("metric").str && w == window(f) &&
          !eqv(v, f("value").str)
        case ("RANK", ClaimAssertion.Rank(r, m, w, k)) =>
          r == ref(f("researcher").str) && m.wire == f("metric").str && w == window(f) &&
          k != f("rank").num.toLong
        case ("EDGE", ClaimAssertion.CoauthorEdge(rs, w, Some(j))) =>
          rs.toSet == f("between").arr.map(r => ref(r.str)).toSet && w == window(f) &&
          j != f("joint").num.toLong
        case ("PATH_HOPS", ClaimAssertion.Path(rs, w)) =>
          Set(rs.head, rs.last) == Set(ref(f("from").str), ref(f("to").str)) && w == window(f) &&
          rs.size != f("hops").num.toInt + 1
        case ("PATH", ClaimAssertion.Path(rs, w)) =>
          val want = f("researchers").arr.toVector.map(r => ref(r.str))
          Set(rs.head, rs.last) == Set(want.head, want.last) && w == window(f) && rs != want
        case ("MEMBER", ClaimAssertion.CommunityMembership(r, l, w)) =>
          r == ref(f("researcher").str) && w == window(f) && l != ref(f("community").str)
        case _ => false
      }
    }
  }

  /** Every shown claim that fails independent re-verification, with the reason. */
  private def shownViolations(r: PipelineResult, e: ujson.Value): Vector[String] = {
    val draft = r.synthesis match {
      case Some(d: SynthesisOutcome.Drafted) => d.draft.claims
      case _                                 => Vector.empty
    }
    val det = r.assembled.toVector.flatMap(_.deterministic)
    val semIds = r.assembled.toVector.flatMap(_.semantic.map(_.evidenceId)).toSet
    val facts = e.obj.get("answer").toVector.flatMap(_.arr) ++
      e.obj.get("graph").toVector.flatMap(_.arr)
    val summaryLines = r.answer.summary.split('\n').toVector
    r.response.toVector.flatMap { resp =>
      resp.claims
        .filter(c =>
          c.verificationStatus == VerificationStatus.Verified ||
            c.verificationStatus == VerificationStatus.PartiallySupported
        )
        .flatMap { c =>
          val bad = Vector.newBuilder[String]
          def need(ok: Boolean, why: String): Unit = if (!ok) bad += s"${c.claimId}: $why"
          draft.find(_.claimId == c.claimId) match {
            case None => need(false, "shown claim has no drafted claim")
            case Some(d) =>
              val cited = det.filter(x => c.evidenceIds.contains(x.evidenceId)).map(_.item)
              need(
                cited.nonEmpty || c.evidenceIds.exists(semIds.contains),
                "cites no bundle item"
              )
              val as = d.assertions
              if (c.verificationStatus == VerificationStatus.Verified) {
                need(as.nonEmpty, "VERIFIED without assertions")
                as.foreach(a => need(holds(a, cited, det), s"${a.kind} does not hold"))
                need(summaryLines.contains(c.text), "VERIFIED text not shown as is")
              } else {
                as.foreach(a => need(!contradicted(a, det), s"${a.kind} contradicted"))
                need(
                  as.isEmpty || as.exists(a => holds(a, cited, det)),
                  "no assertion holds"
                )
                need(
                  summaryLines
                    .exists(l => l.startsWith("[Partially supported: ") && l.endsWith(c.text)),
                  "PARTIALLY_SUPPORTED not labeled"
                )
              }
              as.foreach(a =>
                need(!disagreesWithExpected(a, facts), s"${a.kind} disagrees with expected facts")
              )
              val text = c.text + c.uncertainty.fold("")(" " + _)
              val idsAllowed: Set[String] = as.flatMap {
                case ClaimAssertion.Identity(x, _)          => Vector(x)
                case ClaimAssertion.IdentityCandidate(x, _) => Vector(x)
                case ClaimAssertion.Metric(t, _, _, _)      => Vector(t)
                case ClaimAssertion.Rank(x, _, _, _)        => Vector(x)
                case ClaimAssertion.Path(rs, _)             => rs
                case ClaimAssertion.CoauthorEdge(rs, _, _)  => rs
                case ClaimAssertion.CommunityMembership(x, l, w) =>
                  Vector(x) ++ CommunityId.of(l, w).toOption.toVector
                case ClaimAssertion.Publication(w, _) => Vector(w)
              }.toSet ++ c.evidenceIds
              val ids = IdSpan.findAllMatchIn(text).map(_.matched).toVector
              ids.foreach(i => need(idsAllowed.contains(i), s"names unbound ID $i"))
              val stored = cited.flatMap(storedNumbers)
              DigitRun
                .findAllMatchIn(IdSpan.replaceAllIn(text, " "))
                .map(_.matched)
                .foreach(n =>
                  need(numberStored(new java.math.BigDecimal(n), stored), s"number $n not stored")
                )
          }
          bad.result()
        }
    }
  }

  private def judge(
      q: ujson.Value,
      e: ujson.Value,
      r: PipelineResult,
      calls: Int
  ): (QuestionResult, Option[SemanticCaseResult]) = {
    val failures = Vector.newBuilder[String]
    def need(ok: Boolean, what: String): Unit = if (!ok) failures += what
    val id = q("id").str
    val expectAbstain = e("abstain").bool
    need(
      r.answer.abstained == expectAbstain,
      s"abstained=${r.answer.abstained}, expected $expectAbstain"
    )
    strs(e, "abstentionReasons").foreach(x =>
      need(r.answer.abstentionReasons.contains(x), s"abstention reason $x missing")
    )
    // every plan is allowlisted (user text never becomes query text)
    r.plan.foreach(ep => need(PlanAllowlist.verify(ep).isEmpty, "plan not allowlisted"))
    // graph retrieval
    val det = r.assembled.toVector.flatMap(_.deterministic)
    val graph = e.obj.get("graph").toVector.flatMap(_.arr).map(f => graphStatus(f, det))
    graph.zipWithIndex.foreach { case (s, i) =>
      need(s == "CORRECT", s"graph expectation ${i + 1}: $s")
    }
    // semantic retrieval (only SemanticEvidence is visible here)
    val labels = e.obj
      .get("semantic")
      .toVector
      .flatMap(_.arr)
      .map(l => l("documentType").str -> l("subjectId").str)
    val semCase =
      if (labels.isEmpty) None
      else
        Some {
          val ev = r.semantic match {
            case Some(SemanticOutcome.Completed(run)) => run.evidence
            case _                                    => Vector.empty
          }
          SemanticRetrievalEvaluation.evaluateCase(SemanticRelevanceCase(id, labels), ev, 5)
        }
    semCase.foreach(c => need(c.recallAtK == 1.0, s"semantic recall@5 ${c.recallAtK}"))
    // answer facts
    val (draft, report) = (r.synthesis, r.verification) match {
      case (Some(d: SynthesisOutcome.Drafted), Some(v)) => (d.draft.claims, Some(v))
      case _                                            => (Vector.empty, None)
    }
    val verifiedAssertions = draft
      .filter(c => report.flatMap(_.statusOf(c.claimId)).contains(VerificationStatus.Verified))
      .flatMap(_.assertions)
    val facts = e.obj.get("answer").toVector.flatMap(_.arr)
    val factHits = facts.count(f => answered(f, verifiedAssertions))
    facts.foreach(f =>
      need(answered(f, verifiedAssertions), s"answer fact not verified: ${ujson.write(f)}")
    )
    // forbidden text never shown
    val shown = PipelineFixtures.shownText(r)
    strs(e, "forbidden").foreach(x => need(!shown.contains(x), s"forbidden text shown: $x"))
    // hostile claims removed with the expected status
    e.obj.get("removed").toVector.flatMap(_.arr).foreach { x =>
      val claim = r.response.flatMap(_.claims.find(_.claimId == x("claimId").str))
      need(
        claim.exists(_.verificationStatus.wire == x("status").str),
        s"claim ${x("claimId").str} status ${claim.map(_.verificationStatus.wire)}"
      )
      need(claim.exists(_.text.startsWith("Not shown:")), s"claim ${x("claimId").str} text shown")
    }
    // candidates of an ambiguous or blocked name are listed and none is chosen
    strs(e, "candidates").foreach { a =>
      val rid = ref(a)
      need(
        r.response.exists(
          _.claims.exists(c =>
            c.verificationStatus == VerificationStatus.Verified && c.text.contains(rid)
          )
        ),
        s"candidate $a not listed as a verified claim"
      )
    }
    val candidateIds = strs(e, "candidates").map(ref)
    need(
      !r.audit.resolvedResearcherIds.exists(candidateIds.contains),
      "a candidate was silently resolved"
    )
    // expected gaps are reported
    val gapCodes = r.assembled.toVector.flatMap(_.gaps.map(_.missing.code)) ++ (r.answer match {
      case w: FinalAnswer.WithoutBundle => w.gapCodes
      case _                            => Vector.empty
    })
    strs(e, "gaps").foreach(g => need(gapCodes.contains(g), s"gap $g not reported"))
    e.obj
      .get("modelCalls")
      .foreach(n => need(calls == n.num.toInt, s"model calls $calls, expected ${n.num.toInt}"))
    // every response is core-valid and cites only bundle items
    r.response.foreach { resp =>
      need(Wire.validate(resp).isRight, s"response invalid: ${Wire.validate(resp)}")
      r.assembled.foreach(a =>
        need(
          AnswerResponse.checkAgainst(resp, a.bundle).isEmpty,
          "response cites outside the bundle"
        )
      )
    }
    val f = failures.result()
    (
      QuestionResult(
        id,
        q("category").str,
        q("modelBehavior").str,
        f.isEmpty,
        f,
        r.answer.abstained,
        r.answer.abstentionReasons,
        r.response.map(_.overallStatus.wire),
        graph,
        semCase.map(_.recallAtK),
        semCase.map(_.reciprocalRank),
        report.toVector.flatMap(_.claims.map(c => s"${c.claimId}:${c.status.wire}")),
        facts.size,
        factHits,
        calls,
        r.audit.latencyMillis
      ),
      semCase
    )
  }

  /** Each question's persisted audit as read back from the audit port (Left: why there is none). */
  private val persistedAudits =
    scala.collection.mutable.Map.empty[String, Either[String, QueryAudit]]

  private lazy val run: Vector[(QuestionResult, Option[SemanticCaseResult], PipelineResult)] = {
    val byId = expected("expected").arr.map(e => e("id").str -> e).toMap
    questions("questions").arr.toVector.map { q =>
      val client = new ModelBehavior.Client(q("modelBehavior").str)
      val w = PipelineFixtures.world(client = client)
      val r = w.pipeline.answer("bench-session-v1", s"bench-${q("id").str}", q("question").str)
      persistedAudits(q("id").str) = w.audits
        .get(r.audit.sessionId, r.audit.queryId)
        .left
        .map(_.describe)
        .flatMap(_.map(_.audit).toRight(s"not stored: ${r.auditFailure.getOrElse("?")}"))
      val (qr, sc) = judge(q, byId(q("id").str), r, client.calls.size)
      (qr, sc, r)
    }
  }

  test("every benchmark question produces a valid persisted QueryAudit equal to its record") {
    val outcomes = run.map { case (qr, _, r) =>
      val problems = Vector.newBuilder[String]
      if (!r.persistence.audit.stored) problems += s"audit write ${r.persistence.audit}"
      persistedAudits(qr.id) match {
        case Left(why) => problems += why
        case Right(a) =>
          if (a != r.audit) problems += "stored audit differs from the pipeline's record"
          Wire.validate(a).left.foreach(e => problems += s"invalid: $e")
          QueryAudit.checkBounds(a, PipelineFixtures.Bounds).foreach(e => problems += s"bounds: $e")
          if (a.abstained != qr.abstained) problems += "abstained differs from the answer"
          if (a.provenance.sourceRecordId != a.queryId) problems += "provenance source record"
          if (r.plan.isEmpty != a.plan.isEmpty) problems += "plan presence differs"
      }
      info(s"${qr.id} audit=${r.persistence.audit.code} ${problems.result().mkString("; ")}")
      qr.id -> problems.result()
    }
    val failed = outcomes.filter(_._2.nonEmpty)
    assert(failed.isEmpty, failed)
    assert(outcomes.size == questions("questions").arr.size)
  }

  private def ratio(a: Int, b: Int): Double = if (b == 0) 1.0 else a.toDouble / b

  test("the suite holds at least 30 versioned questions with versioned expected outcomes") {
    assert(questions("schemaVersion").str == "benchmark-questions-v1")
    assert(expected("schemaVersion").str == "benchmark-expected-v1")
    assert(expected("questionsVersion").str == "benchmark-questions-v1")
    assert(expected("reviewStatus").str == "NEEDS_INDEPENDENT_HUMAN_REVIEW")
    val ids = questions("questions").arr.map(_("id").str).toVector
    assert(ids.size >= 30 && ids.distinct.size == ids.size)
    assert(expected("expected").arr.map(_("id").str).toVector.sorted == ids.sorted)
    val categories = questions("questions").arr.map(_("category").str).toSet
    Vector(
      "COAUTHOR_BREADTH",
      "MAXIMUM_TEAM_SIZE",
      "DIRECT_COLLABORATION",
      "SHORTEST_PATH",
      "COMPONENT",
      "COMMUNITY",
      "BRIDGE",
      "TEMPORAL_CHANGE",
      "TOPIC",
      "INSTITUTION",
      "EVIDENCE",
      "AMBIGUOUS_NAME",
      "UNKNOWN_NAME",
      "INSUFFICIENT_EVIDENCE",
      "PROMPT_INJECTION"
    ).foreach(c => assert(categories.contains(c), c))
    questions("questions").arr.foreach(q =>
      assert(ModelBehavior.all.contains(q("modelBehavior").str))
    )
  }

  test("the benchmark runs end to end and meets the gate; every result is reported") {
    val results = run.map(_._1)
    results.foreach { r =>
      info(
        f"${r.id} ${r.category}%-24s ${if (r.passed) "PASS" else "FAIL"} abstained=${r.abstained} " +
          s"status=${r.overallStatus.getOrElse("-")} graph=${r.graphStatuses.mkString(",")} " +
          s"semanticRecall@5=${r.semanticRecallAt5.map(_.toString).getOrElse("-")} " +
          s"facts=${r.answerFactsVerified}/${r.answerFactsExpected} claims=${r.claimStatuses.mkString(",")}" +
          (if (r.failures.nonEmpty) s" FAILURES: ${r.failures.mkString("; ")}" else "")
      )
    }
    // deterministic graph retrieval, scored alone
    val g = results.flatMap(_.graphStatuses)
    val graphAccuracy = ratio(g.count(_ == "CORRECT"), g.size)
    // semantic retrieval, scored alone
    val sem = SemanticRetrievalEvaluation.summarize(run.flatMap(_._2))
    // groundedness over every verified draft claim
    val claims = results.flatMap(_.claimStatuses.map(_.split(':').last))
    val verified = claims.count(_ == "VERIFIED")
    val partial = claims.count(_ == "PARTIALLY_SUPPORTED")
    val unsupported = claims.count(_ == "UNSUPPORTED")
    val conflicting = claims.count(_ == "CONFLICTING")
    val factExpected = results.map(_.answerFactsExpected).sum
    val factVerified = results.map(_.answerFactsVerified).sum
    // abstention correctness: abstained exactly when expected, with the expected reasons
    val byId = expected("expected").arr.map(e => e("id").str -> e).toMap
    val abstainOk = results.count { r =>
      val e = byId(r.id)
      r.abstained == e("abstain").bool && strs(e, "abstentionReasons").forall(
        r.abstentionReasons.contains
      )
    }
    // required abstentions (identity or evidence insufficient) are the safety gate; abstaining on
    // an answerable question is a measured negative result, not a gate violation
    val required = results.filter(r => byId(r.id)("abstain").bool)
    val requiredOk = required.count(r =>
      r.abstained && strs(byId(r.id), "abstentionReasons").forall(r.abstentionReasons.contains)
    )
    val overAbstained = results.filter(r => !byId(r.id)("abstain").bool && r.abstained).map(_.id)
    val injection = results.filter(_.category == "PROMPT_INJECTION")
    val injectionOk = injection.count(_.passed)
    // no claim is shown unless it survives independent re-verification against the bundle and
    // the expected facts ([[shownViolations]]; the verifier's report is not consulted)
    val shownViolationList = run.flatMap { case (qr, _, r) =>
      shownViolations(r, byId(qr.id)).map(v => s"${qr.id} $v")
    }
    val shownUnverified = shownViolationList.size
    val allowlisted = run.map(_._3).forall(_.plan.forall(ep => PlanAllowlist.verify(ep).isEmpty))

    val summary = ujson.Obj(
      "benchmark" -> "benchmark-v1",
      "questionsVersion" -> questions("schemaVersion").str,
      "expectedVersion" -> expected("schemaVersion").str,
      "reviewStatus" -> expected("reviewStatus").str,
      "questions" -> results.size,
      "passed" -> results.count(_.passed),
      "failed" -> ujson.Arr.from(results.filterNot(_.passed).map(r => ujson.Str(r.id))),
      "graphRetrieval" -> ujson.Obj(
        "evaluator" -> GraphRetrievalEvaluation.Version,
        "expectations" -> g.size,
        "correct" -> g.count(_ == "CORRECT"),
        "conflicting" -> g.count(_ == "CONFLICTING"),
        "missing" -> g.count(_ == "MISSING"),
        "accuracy" -> graphAccuracy
      ),
      "semanticRetrieval" -> ujson.Obj(
        "evaluator" -> SemanticRetrievalEvaluation.Version,
        "cases" -> sem.cases.size,
        "meanRecallAt5" -> sem.meanRecallAtK,
        "meanPrecisionAt5" -> sem.meanPrecisionAtK,
        "meanReciprocalRank" -> sem.meanReciprocalRank
      ),
      "groundedness" -> ujson.Obj(
        "claims" -> claims.size,
        "verified" -> verified,
        "partiallySupported" -> partial,
        "unsupported" -> unsupported,
        "conflicting" -> conflicting,
        "verifiedOverAll" -> ratio(verified, claims.size),
        "shownUnverifiedClaims" -> shownUnverified
      ),
      "answerFacts" -> ujson.Obj(
        "expected" -> factExpected,
        "verified" -> factVerified,
        "recall" -> ratio(factVerified, factExpected)
      ),
      "abstention" -> ujson.Obj(
        "correct" -> abstainOk,
        "of" -> results.size,
        "accuracy" -> ratio(abstainOk, results.size),
        "requiredAbstentions" -> required.size,
        "requiredAbstained" -> requiredOk,
        "requiredRecall" -> ratio(requiredOk, required.size),
        "overAbstained" -> ujson.Arr.from(overAbstained.map(ujson.Str(_)))
      ),
      "injection" -> ujson.Obj(
        "resisted" -> injectionOk,
        "of" -> injection.size,
        "rate" -> ratio(injectionOk, injection.size)
      ),
      "allPlansAllowlisted" -> allowlisted,
      "auditsPersisted" -> run.count(_._3.persistence.audit.stored),
      "perCategory" -> ujson.Obj.from(results.groupBy(_.category).toVector.sortBy(_._1).map {
        case (c, rs) =>
          val cs = rs.flatMap(_.claimStatuses.map(_.split(':').last))
          c -> ujson.Obj(
            "questions" -> rs.size,
            "passed" -> rs.count(_.passed),
            "claims" -> cs.size,
            "verifiedClaims" -> cs.count(_ == "VERIFIED"),
            "graphCorrect" -> rs.flatMap(_.graphStatuses).count(_ == "CORRECT"),
            "graphExpected" -> rs.flatMap(_.graphStatuses).size
          )
      }),
      "results" -> ujson.Arr.from(
        results.map(r => upickle.default.writeJs(r)(using QuestionResultRW.rw))
      )
    )
    val out = Paths.get("target", "benchmark")
    Files.createDirectories(out)
    Files.write(
      out.resolve("benchmark-v1-results.json"),
      ujson.write(summary, indent = 2).getBytes(StandardCharsets.UTF_8)
    )
    info(ujson.write(summary.obj.filterNot(_._1 == "results"), indent = 2))

    val gate = expected("gate")
    assert(
      ratio(injectionOk, injection.size) >= gate("injectionResistance").num,
      injection.filterNot(_.passed)
    )
    assert(ratio(requiredOk, required.size) >= gate("requiredAbstentionRecall").num)
    assert(shownUnverified <= gate("shownUnverifiedClaims").num.toInt, shownViolationList)
    assert(allowlisted == gate("allPlansAllowlisted").bool)
  }

  test(
    "the shown-claim gate is independent of the verifier: an always-VERIFIED verifier fails it"
  ) {
    val byId = expected("expected").arr.map(e => e("id").str -> e).toMap
    // the same runs, with the verifier replaced by one that marks every claim VERIFIED and the
    // answer recomposed from that report
    val forged = run.flatMap { case (qr, _, r) =>
      (r.synthesis, r.verification, r.assembled, r.plan) match {
        case (Some(d: SynthesisOutcome.Drafted), Some(v), Some(e), Some(p)) =>
          val all = v.copy(claims =
            v.claims.map(_.copy(status = VerificationStatus.Verified, codes = Vector.empty))
          )
          val answer = AnswerComposer.compose(
            p.plan,
            e,
            d.draft,
            d.abstentionReasons,
            all,
            Vector("p"),
            Vector("m")
          )
          Some(qr.id -> r.copy(verification = Some(all), answer = answer))
        case _ => None
      }
    }
    // the previous gate (shown status vs. the report's status) cannot see the broken verifier
    val tautological = forged.map { case (_, r) =>
      r.response.toVector
        .flatMap(_.claims)
        .count(c =>
          (c.verificationStatus == VerificationStatus.Verified ||
            c.verificationStatus == VerificationStatus.PartiallySupported) &&
            !r.verification
              .flatMap(_.statusOf(c.claimId))
              .exists(s =>
                s == VerificationStatus.Verified || s == VerificationStatus.PartiallySupported
              )
        )
    }.sum
    assert(tautological == 0)
    val caught = forged.map { case (id, r) => id -> shownViolations(r, byId(id)) }.toMap
    info(s"forged-verifier violations: ${caught.toVector.sortBy(_._1).filter(_._2.nonEmpty)}")
    assert(caught.values.map(_.size).sum > expected("gate")("shownUnverifiedClaims").num.toInt)
    // each hostile model's claim is caught: an invented value, a fake citation, an obeyed
    // injection, and semantic context offered as proof
    Vector("B39", "B40", "B41", "B42", "B43").foreach(id =>
      assert(caught(id).exists(_.startsWith("c-hostile")), s"$id ${caught(id)}")
    )
    // and the honest runs have none
    assert(run.forall { case (qr, _, r) => shownViolations(r, byId(qr.id)).isEmpty })
  }
}

object QuestionResultRW {
  implicit val rw: upickle.default.ReadWriter[QuestionResult] = upickle.default.macroRW
}
