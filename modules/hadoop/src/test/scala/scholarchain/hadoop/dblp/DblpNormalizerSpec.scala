package scholarchain.hadoop.dblp

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.hadoop.TestSupport

class DblpNormalizerSpec extends AnyFunSuite {

  private val parser = new DblpRecordParser(TestSupport.entities)
  private val ctx = TestSupport.context()

  private def outcome(i: Int): DblpOutcome =
    DblpNormalizer.normalize(parser.parse(TestSupport.mainRecords(i)).toOption.get, ctx)

  private def accepted(i: Int): DblpOutcome.Accepted = outcome(i) match {
    case a: DblpOutcome.Accepted => a
    case other                   => fail(s"record $i: $other")
  }

  test("a well-formed article becomes a valid WorkRecord with ordered AuthorMentions") {
    val a = accepted(0)
    val w = a.work
    assert(Wire.validate(w).isRight)
    assert(w.workId == WorkId.of(WorkIdNamespace.DblpKey, "journals/synth/Alpha20").toOption.get)
    assert(w.workIdNamespace == WorkIdNamespace.DblpKey)
    assert(w.sourceRecordId == "journals/synth/Alpha20")
    assert(w.source == SourceType.Dblp)
    assert(w.title == "A Synthetic Study of Multiline Titles.")
    assert(w.normalizedTitle == "a synthetic study of multiline titles")
    assert(w.year.contains(2020))
    assert(w.doi.contains("10.0000/synth.alpha"))
    assert(w.arxivId.isEmpty)
    assert(w.authors.map(_.position) == Vector(1, 2, 3))
    assert(w.authors.map(_.rawName) == Vector("Ana Synth", "Jürgen Müller 0001", "Bo Example"))
    assert(w.authors.map(_.normalizedName) == Vector("ana synth", "jurgen muller", "bo example"))
    assert(w.authors.head.orcid.contains("0000-0000-0000-001X"))
    w.authors.foreach { m =>
      assert(m.workId == w.workId)
      assert(
        m.mentionId == MentionId.of(SourceType.Dblp, w.sourceRecordId, m.position).toOption.get
      )
      assert(Wire.validate(m).isRight)
    }
    assert(a.issues.isEmpty)
  }

  test("every produced record carries provenance with run ID, snapshot, producer, and version") {
    val a = accepted(1)
    val provs = a.work.provenance +: (a.work.authors.map(_.provenance) ++ a.venue.map(_.provenance))
    provs.foreach { p =>
      assert(p.sourceDataset == SourceType.Dblp)
      assert(p.runId == ctx.runId)
      assert(p.snapshot == TestSupport.Snapshot)
      assert(p.producer == "hadoop.j01-dblp-extract")
      assert(p.policyVersion.contains("hadoop-normalization-v2"))
      assert(Wire.validate(p).isRight)
    }
    assert(a.work.provenance.sourceRecordId == "conf/synth/Beta21")
    assert(a.venue.map(_.provenance.sourceRecordId).contains("conf/synth"))
  }

  test("venue: dblp-venue namespace, key from the record key, name from booktitle or journal") {
    val v = accepted(1).venue.get
    assert(v.sourceNamespace == "dblp-venue")
    assert(v.sourceKey == "conf/synth")
    assert(v.name == "SYNTHCONF")
    assert(v.venueId == EntityKeyId.of(IdNamespace.Venue, "dblp-venue", "conf/synth").toOption.get)
    assert(accepted(1).work.venueId.contains(v.venueId))
    assert(accepted(0).venue.map(_.name).contains("Synth. J."))
    assert(Wire.validate(v).isRight)
  }

  test("stored title, raw names, and venue name keep every character; only keys are folded") {
    val r = parser.parse(
      "<article key=\"journals/synth/Fold20\"><author>Zoë 𝔘nicode</author>" +
        "<title>Eﬃcient 𝔘 x² Study.</title><journal>Journal 𝔘</journal></article>"
    )
    val a = DblpNormalizer.normalize(r.toOption.get, ctx).asInstanceOf[DblpOutcome.Accepted]
    assert(a.work.title == "Eﬃcient 𝔘 x² Study.")
    assert(a.work.normalizedTitle == "efficient u x2 study")
    assert(a.work.authors.head.rawName == "Zoë 𝔘nicode")
    assert(a.work.authors.head.normalizedName == "zoe unicode")
    assert(a.venue.map(_.name).contains("Journal 𝔘"))
  }

  test("links side record keeps every ee and url, the record type, publtype, and mdate") {
    val r = parser.parse(
      "<article mdate=\"2024-02-02\" publtype=\"informal\" key=\"journals/synth/Links24\">" +
        "<title>T.</title><ee>https://doi.org/10.0000/a</ee><ee>https://example.org/x</ee>" +
        "<url>db/journals/synth/s.html#L</url></article>"
    )
    val a = DblpNormalizer.normalize(r.toOption.get, ctx).asInstanceOf[DblpOutcome.Accepted]
    val l = a.links
    assert(l.schemaVersion == "dblp-work-links-v1")
    assert(l.workId == a.work.workId && l.dblpKey == "journals/synth/Links24")
    assert(l.recordType == "article")
    assert(l.publtype.contains("informal") && l.mdate.contains("2024-02-02"))
    assert(l.ees == Vector("https://doi.org/10.0000/a", "https://example.org/x"))
    assert(l.urls == Vector("db/journals/synth/s.html#L"))
    assert(l.inputFiles.isEmpty, "the J01 reducer fills inputFiles")
    assert(l.provenance == a.work.provenance)
  }

  test("year 0000 is below core's minimum: the work is kept with no year and YEAR_OUT_OF_RANGE") {
    val r = parser.parse(
      "<article key=\"journals/synth/Zero00\"><author>Z Person</author><title>T.</title>" +
        "<year>0000</year></article>"
    )
    val a = DblpNormalizer.normalize(r.toOption.get, ctx).asInstanceOf[DblpOutcome.Accepted]
    assert(a.work.year.isEmpty)
    assert(a.issues.contains(FieldIssue.YearOutOfRange))
  }

  test("arXiv IDs come from ee links") {
    assert(accepted(1).work.arxivId.contains("0000.00001"))
  }

  test("repeated author names stay separate mentions; field issues are reported, not hidden") {
    val a = accepted(8)
    assert(a.work.authors.map(_.rawName) == Vector("Same Person", "Other Person", "Same Person"))
    assert(a.work.authors.map(_.mentionId).distinct.size == 3)
    assert(a.work.year.isEmpty)
    assert(a.work.authors.head.orcid.isEmpty)
    assert(
      a.issues.toSet == Set(
        FieldIssue.DuplicateAuthorName,
        FieldIssue.YearMalformed,
        FieldIssue.OrcidInvalidDropped,
        FieldIssue.VenueMissing
      )
    )
  }

  test("a work with no authors is accepted and flagged") {
    val a = accepted(10)
    assert(a.work.authors.isEmpty)
    assert(a.issues.contains(FieldIssue.NoAuthors))
  }

  test("missing key and missing title reject the record with a reason") {
    assert(
      outcome(5) == DblpOutcome.Rejected(RejectReason.MissingKey, None, Vector("no key attribute"))
    )
    outcome(6) match {
      case DblpOutcome.Rejected(code, key, _) =>
        assert(code == RejectReason.MissingTitle)
        assert(key.contains("journals/synth/NoTitle20"))
      case other => fail(other.toString)
    }
  }

  test("element and key-prefix filters skip records instead of rejecting them") {
    assert(outcome(4) == DblpOutcome.Skipped(SkipReason.ElementNotSelected))
    assert(outcome(9) == DblpOutcome.Skipped(SkipReason.KeyPrefixNotSelected))
    val all = TestSupport.context(prefixes = Vector.empty)
    val r = parser.parse(TestSupport.mainRecords(9)).toOption.get
    assert(DblpNormalizer.normalize(r, all).isInstanceOf[DblpOutcome.Accepted])
  }

  test("an author with an empty name fails core validation and rejects the whole record") {
    val r = parser.parse(
      "<article key=\"journals/synth/Empty20\"><author> </author><title>T.</title></article>"
    )
    DblpNormalizer.normalize(r.toOption.get, ctx) match {
      case DblpOutcome.Rejected(code, _, reasons) =>
        assert(code == RejectReason.SchemaFailure)
        assert(reasons.exists(_.contains("rawName")))
      case other => fail(other.toString)
    }
  }

  test("several distinct DOIs keep the first and flag MULTIPLE_DOIS; a bad DOI link is dropped") {
    val r = parser.parse(
      "<article key=\"journals/synth/Dois20\"><title>T.</title>" +
        "<ee>https://doi.org/not-a-doi</ee><ee>https://doi.org/10.0000/one</ee>" +
        "<ee>https://doi.org/10.0000/two</ee></article>"
    )
    val a = DblpNormalizer.normalize(r.toOption.get, ctx).asInstanceOf[DblpOutcome.Accepted]
    assert(a.work.doi.contains("10.0000/one"))
    assert(a.issues.contains(FieldIssue.MultipleDois))
    assert(a.issues.contains(FieldIssue.DoiInvalidDropped))
  }

  test("normalization is deterministic: the same record gives the same JSON") {
    assert(Wire.encode(accepted(0).work) == Wire.encode(accepted(0).work))
  }
}
