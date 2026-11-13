package scholarchain.hadoop.sources

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.hadoop.TestSupport
import scholarchain.hadoop.sources.SourceFixtures.*

/**
 * J09 `author-affiliations` derivation (pure, no Hadoop runtime): J02 `source-extras` affiliation
 * entries -> core `author-affiliation-v1` records.
 */
class AffiliationExportSpec extends AnyFunSuite {

  private val runId = TestSupport.runId('9')
  private val producer = "hadoop.j09-graph-candidate-export"

  private def extrasOf(o: SourceOutcome): SourceWorkExtras = o match {
    case SourceOutcome.Accepted(b) => b.extras.get
    case other                     => fail(other.toString)
  }
  private def derive(e: SourceWorkExtras): AffiliationExport.Derivation =
    AffiliationExport.derive(e, runId, producer)
  private def inst(k: String): String =
    EntityKeyId.of(IdNamespace.Institution, "openalex-institution", k).toOption.get
  private def mention(source: SourceType, rid: String, pos: Int): String =
    MentionId.of(source, rid, pos).toOption.get

  /** A Crossref extras record whose single author entry carries the given lists. */
  private def crossrefExtras(
      ids: Vector[String],
      raw: Vector[String],
      source: String = SourceType.Crossref.wire,
      mentionId: Option[String] = None,
      position: Int = 1
  ): SourceWorkExtras = {
    val base = extrasOf(SourceNormalizers.crossref(crossref(), ctx))
    val m = mentionId.getOrElse(
      SourceType
        .fromWire(source)
        .flatMap(s => MentionId.of(s, base.sourceRecordId, position.max(1)).toOption)
        .getOrElse(mention(SourceType.Crossref, base.sourceRecordId, 1))
    )
    base.copy(source = source, affiliations = Vector(MentionAffiliation(m, position, ids, raw)))
  }

  test("OpenAlex: institution IDs and raw strings become one valid record per affiliated mention") {
    val e = extrasOf(SourceNormalizers.openAlex(openAlex(), ctx))
    val d = derive(e)
    assert(d.invalid.isEmpty && d.unusable.isEmpty)
    assert(d.records.size == 1, "Ana has an affiliation; Bo has none")
    val a = d.records.head
    assert(a.schemaVersion == "author-affiliation-v1")
    assert(a.mentionId == mention(SourceType.OpenAlex, "W100", 1) && a.position == 1)
    assert(a.workId == e.workId && a.source == SourceType.OpenAlex && a.sourceRecordId == "W100")
    assert(a.institutionIds == Vector(inst("I10")))
    assert(a.rawAffiliations == Vector("Synthetic University, Nowhere"))
    assert(Wire.validate(a).isRight)
    val p = a.provenance
    assert(p.sourceDataset == SourceType.OpenAlex && p.sourceRecordId == "W100")
    assert(p.snapshot == snapshots.openAlex && p.runId == runId && p.producer == producer)
    assert(p.policyVersion == e.provenance.policyVersion && p.derivedFrom == Vector(e.workId))
    assert(d.withoutAffiliation == 1L)
    // The record round-trips through the core wire contract.
    assert(Wire.decode[AuthorAffiliation](Wire.encode(a)) == Right(a))
  }

  test("OpenAlex: raw strings are deduplicated and sorted, institution IDs sorted") {
    val e0 = extrasOf(SourceNormalizers.openAlex(openAlex(), ctx))
    val entry = e0.affiliations.head.copy(
      institutionIds = Vector(inst("I30"), inst("I10"), inst("I30")),
      rawAffiliations = Vector("Zeta Lab", "Alpha Lab", "Zeta Lab")
    )
    val a = derive(e0.copy(affiliations = Vector(entry))).records.head
    assert(a.institutionIds == Vector(inst("I10"), inst("I30")).sorted)
    assert(a.rawAffiliations == Vector("Alpha Lab", "Zeta Lab"))
  }

  test("Crossref: raw-only affiliations give a record with no institution IDs, cleaned") {
    val d = derive(extrasOf(SourceNormalizers.crossref(crossref(), ctx)))
    assert(d.records.size == 1 && d.invalid.isEmpty)
    val a = d.records.head
    assert(a.source == SourceType.Crossref && a.institutionIds.isEmpty)
    assert(a.rawAffiliations == Vector("Synthetic University"))
    assert(a.provenance.sourceDataset == SourceType.Crossref)
    assert(a.provenance.snapshot == snapshots.crossref)
    // Crossref names reach J09 uncleaned: the canonical form is applied here.
    val messy = derive(
      crossrefExtras(Vector.empty, Vector("  Synthetic \t University ", "Synthetic University"))
    )
    assert(messy.records.map(_.rawAffiliations) == Vector(Vector("Synthetic University")))
  }

  test("a mention without any affiliation produces no record, and is counted") {
    val d = derive(crossrefExtras(Vector.empty, Vector("   ", "")))
    assert(d.records.isEmpty && d.invalid.isEmpty)
    assert(d.withoutAffiliation == 1L)
    val malformed = derive(crossrefExtras(Vector("not-an-institution-id"), Vector.empty))
    assert(malformed.records.isEmpty && malformed.withoutAffiliation == 1L)
  }

  test("truncation to the contract bounds is counted per list, and long strings are cut") {
    val ids = (1 to 40).map(i => inst(f"I$i%03d")).toVector
    val raw = (1 to 10).map(i => s"Lab $i").toVector :+ ("x" * 600)
    val d = derive(crossrefExtras(ids, raw, source = SourceType.OpenAlex.wire))
    assert(d.invalid.isEmpty, d.invalid.toString)
    val a = d.records.head
    assert(a.institutionIds.size == AuthorAffiliation.MaxInstitutionIds)
    assert(a.institutionIds == ids.sorted.take(32))
    assert(d.institutionIdsTruncated == 8L)
    assert(a.rawAffiliations.size == AuthorAffiliation.MaxRawAffiliations)
    assert(d.rawAffiliationsTruncated == 3L, "11 distinct canonical strings, 8 kept")
    assert(d.rawAffiliationsShortened == 1L)
    val within = derive(crossrefExtras(Vector.empty, Vector("Lab 1", "Lab 1")))
    assert(within.rawAffiliationsTruncated == 0L && within.institutionIdsTruncated == 0L)
    assert(within.rawAffiliationsShortened == 0L)
  }

  test("a record that fails core validation is returned as invalid, never as a record") {
    val wrongMention = derive(
      crossrefExtras(
        Vector.empty,
        Vector("Synthetic University"),
        mentionId = Some(mention(SourceType.Crossref, "10.0000/other", 1))
      )
    )
    assert(wrongMention.records.isEmpty && wrongMention.invalid.size == 1)
    assert(wrongMention.invalid.head._2.exists(_.contains("mentionId")))
    val badPosition =
      derive(crossrefExtras(Vector.empty, Vector("Synthetic University"), position = 0))
    assert(badPosition.records.isEmpty && badPosition.invalid.size == 1)
    val scholarchain =
      derive(crossrefExtras(Vector.empty, Vector("X"), source = SourceType.ScholarChain.wire))
    assert(scholarchain.records.isEmpty && scholarchain.invalid.nonEmpty)
    val unknown = derive(crossrefExtras(Vector.empty, Vector("X"), source = "NOT-A-SOURCE"))
    assert(unknown.records.isEmpty && unknown.invalid.isEmpty && unknown.unusable.nonEmpty)
  }

  test("deterministic: entry and list order do not change the records") {
    val e = extrasOf(SourceNormalizers.openAlex(openAlex(), ctx))
    val two = e.affiliations.map(
      _.copy(institutionIds = Vector(inst("I2"), inst("I1")), rawAffiliations = Vector("B", "A"))
    )
    val forward = derive(e.copy(affiliations = two))
    val reversed = derive(
      e.copy(affiliations = two.reverse.map(m => m.copy(institutionIds = m.institutionIds.reverse)))
    )
    assert(forward.records.size == 2)
    assert(forward == reversed)
    assert(forward.records.map(_.mentionId) == forward.records.map(_.mentionId).sorted)
  }
}
