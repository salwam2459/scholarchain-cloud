package scholarchain.tests.adversarial.metadata

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.rag.answer.{AbstentionReason, AnswerComposer, AnswerSynthesisAgent, FinalAnswer}
import scholarchain.rag.evidence.{IdentityCandidateFact, IdentityFact}
import scholarchain.rag.render.{DocumentCodec, DocumentTemplate, PreparedDocument}
import scholarchain.rag.resolver.ResolutionStatus
import scholarchain.storage.ports.CellValue
import scholarchain.tests.adversarial.RagAdversarialKit
import scholarchain.tests.adversarial.RagAdversarialKit.*
import scholarchain.tests.embedding.RagKit.*
import scholarchain.tests.storage.StorageKit

/**
 * Phase 11 adversarial category 10: missing topic, institution, abstract, and researcher-profile
 * metadata (owner of the code under test: rag-engineer).
 *
 * Requirement under test (spec Phase 11; CLAUDE.md "Provenance everywhere", "Untrusted text is
 * data"): when a semantic-summary row or a runtime evidence bundle lacks metadata, rendering,
 * chunking, evidence assembly, and answers degrade explicitly (a refusal with a reason, or a
 * document/answer without the missing part) and never invent the missing value.
 *
 *   - R-ADV10-PROFILE: a profile without a display name is refused naming the fact; a profile whose
 *     representative works have no stored title gets no invented title line; a name made only of
 *     invisible characters never becomes a name line.
 *   - R-ADV10-WORK: a work without a venue renders no venue line; an abstract without a permitted
 *     abstract source, or with no visible text, produces no abstract chunk; a work without a title
 *     is refused.
 *   - R-ADV10-INST: an institution without a name is refused; one without a source dataset gets no
 *     invented source and no topic filter.
 *   - R-ADV10-COMM: community members without stored labels get no invented member names.
 *   - R-ADV10-ANS: with no graph facts the answer abstains with the fixed reason; candidates
 *     without identity evidence are never listed as claims; a missing item text is sent to the
 *     model as JSON null, never as invented text.
 */
class MissingMetadataSpec extends AnyFunSuite {

  private val r1 = researcher("adv10-1")
  private val r2 = researcher("adv10-2")
  private val w1 = work("adv10-1")
  private val inst = institution("adv10-inst")

  private def docs(e: Either[String, Vector[PreparedDocument]]): Vector[PreparedDocument] =
    e.fold(m => fail(s"expected a rendered document, got refusal: $m"), identity)

  private def canonical(d: PreparedDocument): Unit =
    assert(DocumentCodec.decode(d.text) == Right(d.document), "document is not canonical")

  // ------------------------------------------------------------------ researcher profiles

  test("R-ADV10-PROFILE: a profile without a display name is refused, naming the fact") {
    val row = summary(
      "summary-adv10-p0",
      "RESEARCHER_PROFILE",
      r1,
      Vector(fact("coreness", "5", false, "researcher-coreness", r1, "coreness"))
    )
    val out = render(row, "researcher-profile-v1", "RESEARCHER_PROFILE", r1)
    assert(out.isLeft, out)
    assert(out.left.exists(_.contains("displayName")), out)
  }

  test("R-ADV10-PROFILE: representative works with no stored title get no invented title") {
    val row = profile("summary-adv10-p1", r1, "Ada Tenth", Vector(w1))
    // The label index knows the researcher but no title for w1.
    val d = docs(
      render(row, "researcher-profile-v1", "RESEARCHER_PROFILE", r1, names = Map(r1 -> "Ada Tenth"))
    )
    assert(d.size == 1)
    canonical(d.head)
    assert(d.head.document.semantic.map(_.role) == Vector("name"), d.head.document.semantic)
    assert(d.head.document.semantic.head.value == "Ada Tenth")
    // The store fact still quotes exactly what Spark wrote: the ID, not a title.
    val works = d.head.document.facts.find(_.name == "maximumCoauthorsWorkIds")
    assert(works.map(_.value).contains(s"[$w1]"), works)
    assert(!d.head.embeddingInput.contains("representative-work"))
  }

  test("R-ADV10-PROFILE: a name of only invisible characters never becomes a name line") {
    val invisible = "​‎﻿­  "
    val row = profile("summary-adv10-p2", r1, invisible)
    render(row, "researcher-profile-v1", "RESEARCHER_PROFILE", r1, names = Map(r2 -> "Other One"))
      .fold(
        reason => assert(reason.nonEmpty), // an explicit refusal is an acceptable degradation
        ds => {
          assert(ds.size == 1)
          canonical(ds.head)
          assert(ds.head.document.semantic.isEmpty, ds.head.document.semantic)
          assert(!ds.head.text.contains("Other One"), "another researcher's name was used")
          assert(ds.head.embeddingInput.split("\n", -1).length == 1, ds.head.embeddingInput)
        }
      )
  }

  // ------------------------------------------------------------------ works and abstracts

  private def workFacts(
      title: Option[String],
      venueName: Option[String],
      abstractText: Option[String],
      abstractSource: Option[String]
  ): Vector[CellValue] =
    title.toVector.map(t => fact("title", t, untrusted = true, "works", w1, "title")) ++
      Vector(
        fact("year", "2001", false, "works", w1, "year"),
        fact("source", "OPENALEX", false, "works", w1, "source")
      ) ++
      venueName.toVector.map(v =>
        fact("venueName", v, untrusted = true, "venues", venue("v1"), "name")
      ) ++
      abstractText.toVector.map(a =>
        fact("abstract", a, untrusted = true, "works", w1, "abstract")
      ) ++
      abstractSource.toVector.map(s =>
        fact("abstractSource", s, false, "works", w1, "abstractSource")
      ) ++
      Vector(fact("author[0].researcherId", r1, false, "authored", s"$r1|$w1", "researcherId"))

  private def renderWork(facts: Vector[CellValue]) =
    render(summary("summary-adv10-w", "WORK", w1, facts), "paper-abstract-v1", "WORK", w1)

  private val Abstract =
    "We study bounded graph analytics. Results hold on synthetic data. Nothing else is claimed."

  test("R-ADV10-WORK: a work without a venue renders a title document with no venue line") {
    val d = docs(renderWork(workFacts(Some("Bounded Analytics"), None, None, None)))
    assert(d.size == 1)
    canonical(d.head)
    assert(d.head.template == DocumentTemplate.PaperTitleVenue)
    assert(d.head.document.semantic.map(_.role) == Vector("title"))
    // No venue line in the document or the embedding input (the template ID itself says "venue").
    assert(!d.head.embeddingInput.split("\n").exists(_.startsWith("venue:")), d.head.embeddingInput)
    assert(d.head.document.facts.map(_.name) == Vector("year", "source", "author[0].researcherId"))
  }

  test("R-ADV10-WORK: an abstract without an abstract source is not rendered or chunked") {
    val d =
      docs(renderWork(workFacts(Some("Bounded Analytics"), Some("ADV"), Some(Abstract), None)))
    assert(d.size == 1)
    assert(d.head.template == DocumentTemplate.PaperTitleVenue && d.head.chunkId.isEmpty)
    assert(!d.head.document.semantic.exists(_.role == "abstract"))
    assert(!d.head.text.contains("bounded graph analytics"))
    assert(!d.head.embeddingInput.contains("bounded graph analytics"))
  }

  test("R-ADV10-WORK: an abstract from a source that is not permitted is not rendered") {
    val d = docs(
      renderWork(workFacts(Some("Bounded Analytics"), Some("ADV"), Some(Abstract), Some("DBLP")))
    )
    assert(d.size == 1 && d.head.template == DocumentTemplate.PaperTitleVenue)
    assert(!d.head.text.contains("bounded graph analytics"))
  }

  test("R-ADV10-WORK: a permitted abstract with no visible text produces no empty chunk") {
    val blank = "​ ­\t  ﻿"
    val d = docs(
      renderWork(workFacts(Some("Bounded Analytics"), Some("ADV"), Some(blank), Some("OPENALEX")))
    )
    assert(d.size == 1, d.map(_.template))
    assert(d.head.template == DocumentTemplate.PaperTitleVenue && d.head.chunkId.isEmpty)
    assert(!d.head.document.semantic.exists(_.role == "abstract"))
  }

  test("R-ADV10-WORK: the control case: a permitted abstract is chunked with chunk IDs") {
    val d = docs(
      renderWork(
        workFacts(Some("Bounded Analytics"), Some("ADV"), Some(Abstract), Some("OPENALEX"))
      )
    )
    assert(d.nonEmpty && d.forall(_.template == DocumentTemplate.PaperAbstract))
    assert(d.forall(_.chunkId.isDefined) && d.flatMap(_.chunkId).distinct.size == d.size)
    assert(d.forall(_.document.semantic.exists(_.role == "abstract")))
  }

  test("R-ADV10-WORK: a work without a title is refused, naming the fact") {
    val out = renderWork(workFacts(None, Some("ADV"), Some(Abstract), Some("OPENALEX")))
    assert(out.left.exists(_.contains("title")), out)
  }

  // ------------------------------------------------------------------ institutions, topics

  private def renderInstitution(facts: Vector[CellValue]) =
    render(
      summary("summary-adv10-i", "INSTITUTION", inst, facts),
      "topic-institution-summary-v1",
      "INSTITUTION",
      inst
    )

  test("R-ADV10-INST: an institution without a name is refused, naming the fact") {
    val out = renderInstitution(
      Vector(fact("countryCode", "SG", false, "institutions", inst, "countryCode"))
    )
    assert(out.left.exists(_.contains("name")), out)
  }

  test("R-ADV10-INST: no source dataset and no topics: none is invented in the filters") {
    val d = docs(
      renderInstitution(
        Vector(fact("name", "Synthetic Institute", untrusted = true, "institutions", inst, "name"))
      )
    )
    assert(d.size == 1)
    canonical(d.head)
    val a = d.head.attributes
    assert(a.sources == Vector(SourceType.ScholarChain.wire), a)
    assert(a.topicIds.isEmpty && a.researcherIds.isEmpty, a)
    assert(a.institutionIds == Vector(inst), a)
    assert(d.head.document.semantic.map(_.role) == Vector("institution"))
  }

  // ------------------------------------------------------------------ communities

  test("R-ADV10-COMM: members without stored labels get no invented names") {
    val c = community(r1)
    val row = summary(
      "summary-adv10-c",
      "COMMUNITY",
      c,
      Vector(
        fact("size", "2", false, "communities", c, "size"),
        fact(
          "representativeResearcherId",
          r1,
          false,
          "communities",
          c,
          "representativeResearcherId"
        ),
        fact("member[0].researcherId", r2, false, "researcher-communities", r2, "communityId")
      )
    )
    val d = docs(render(row, "collaboration-community-v1", "COMMUNITY", c))
    assert(d.size == 1)
    canonical(d.head)
    assert(d.head.document.semantic.isEmpty, d.head.document.semantic)
    assert(d.head.attributes.researcherIds.toSet == Set(r1, r2))
    assert(d.head.document.facts.map(_.value).contains(r2), "the stored member ID is quoted")
  }

  // ------------------------------------------------------------------ answers

  test("R-ADV10-ANS: no graph facts abstains with the fixed reason, for graph and text intents") {
    val chunk = chunkItem(r1, "Synthetic descriptive text.")
    val e = assembled(Vector.empty, extra = Vector(chunk))
    val graphPlan = StorageKit.plan("q-adv-c")
    assert(
      AnswerSynthesisAgent.abstention(graphPlan, e) ==
        Vector(AbstentionReason.InsufficientGraphEvidence)
    )
    val topicPlan = graphPlan.copy(intents = Vector(QueryIntent.TopicFilter))
    assert(
      AnswerSynthesisAgent.abstention(topicPlan, e) == Vector(AbstentionReason.InsufficientEvidence)
    )
    // Control: one stored metric is a graph fact, so the model may be asked.
    val withMetric = assembled(Vector(deterministic(metricItem(r1, D, "4"))))
    assert(AnswerSynthesisAgent.abstention(graphPlan, withMetric).isEmpty)
  }

  test("R-ADV10-ANS: a candidate without identity evidence is never listed as a claim") {
    val withEvidence = IdentityCandidateFact(
      r1,
      "Ada Tenth",
      0.81,
      "CLEAN",
      "identity-v1",
      "researcher-identity-v1",
      Vector.empty,
      Some(recordItem(r1).evidenceId)
    )
    val withoutEvidence =
      withEvidence.copy(researcherId = r2, displayName = "Ada Ten", evidenceId = None)
    val idFact = IdentityFact(
      "Ada T.",
      ResolutionStatus.Ambiguous,
      None,
      Vector(withEvidence, withoutEvidence),
      truncated = false,
      Vector("AMBIGUOUS_NAME")
    )
    val e = assembled(Vector.empty, extra = Vector(recordItem(r1)), identities = Vector(idFact))
    val reasons = AnswerSynthesisAgent.abstention(StorageKit.plan("q-adv-c"), e)
    assert(reasons.contains(AbstentionReason.IdentityAmbiguous), reasons)
    val draft = AnswerSynthesisAgent.abstentionDraft(e)
    assert(draft.claims.size == 1, draft)
    assert(draft.claims.head.evidenceIds == Vector(recordItem(r1).evidenceId))
    assert(draft.claims.head.text.contains(r1) && !draft.claims.exists(_.text.contains(r2)))
  }

  test("R-ADV10-ANS: an abstention without a bundle states the fixed reason and has no claim") {
    val a = AnswerComposer.withoutBundle(
      "q-adv-c",
      Vector(AbstentionReason.EvidenceEmpty, "NOT_A_REASON_CODE"),
      Vector.empty,
      Vector.empty
    )
    assert(a.isInstanceOf[FinalAnswer.WithoutBundle] && a.abstained)
    assert(a.summary.startsWith("Abstained: "))
    assert(a.summary.contains(AbstentionReason.describe(AbstentionReason.EvidenceEmpty)))
    assert(!a.summary.contains("NOT_A_REASON_CODE"), "unknown codes are never echoed")
  }

  test("R-ADV10-ANS: a missing item text and work reach the model as JSON null, not invented") {
    val m = metricItem(r1, D, "4")
    val e = assembled(Vector(deterministic(m)))
    val data =
      AnswerSynthesisAgent.requestData(StorageKit.plan("q-adv-c"), e, RagAdversarialKit.Synthesis)
    val item = data("deterministic").arr.head
    assert(item("evidenceId").str == m.evidenceId)
    assert(item("text") == ujson.Null && item("workId") == ujson.Null)
    assert(item("textTruncated") == ujson.False)
    assert(item("value").str == "4" && item("window").str == "2001-2002")
    assert(data("semantic").arr.isEmpty)
  }
}
