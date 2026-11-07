package scholarchain.hadoop.sources

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.core.resolution.OrcidProfile
import scholarchain.hadoop.jobs.SourceNormalizeJob
import scholarchain.hadoop.sources.SourceFixtures.*

class SourceNormalizersSpec extends AnyFunSuite {

  private def accepted(o: SourceOutcome): SourceBundle = o match {
    case SourceOutcome.Accepted(b) => b
    case other                     => fail(other.toString)
  }
  private def rejected(o: SourceOutcome): String = o match {
    case SourceOutcome.Rejected(code, _, _) => code
    case other                              => fail(other.toString)
  }

  // ---- OpenAlex

  test(
    "OpenAlex: a work becomes a valid WorkRecord keyed by its W id, with mentions and IDs kept"
  ) {
    val b = accepted(SourceNormalizers.openAlex(openAlex(), ctx))
    val w = b.work.get
    assert(Wire.validate(w).isRight)
    assert(
      w.workId == "work:v1:openalex:W100" && w.sourceRecordId == "W100" && w.source == SourceType.OpenAlex
    )
    assert(w.doi.contains("10.0000/synth.alpha"))
    assert(w.year.contains(2020))
    assert(w.arxivId.contains("0000.00001"))
    assert(w.authors.map(_.rawName) == Vector("Ana Synth", "Bo Example"))
    assert(w.authors.head.orcid.contains(orcidFor(1)))
    assert(w.authors.head.sourcePersonKey.contains("A1"), "the OpenAlex author ID is kept")
    assert(
      w.authors.forall(m =>
        m.mentionId == MentionId.of(SourceType.OpenAlex, "W100", m.position).toOption.get
      )
    )
    assert(w.provenance.snapshot == "oa-snap" && w.provenance.sourceDataset == SourceType.OpenAlex)
  }

  test(
    "OpenAlex: affiliations, topics, venue, and abstract are preserved as core and side records"
  ) {
    val b = accepted(SourceNormalizers.openAlex(openAlex(), ctx))
    assert(
      b.institutions.map(i => (i.sourceNamespace, i.sourceKey, i.countryCode)) == Vector(
        ("openalex-institution", "I10", Some("BR"))
      )
    )
    assert(b.topics.map(t => (t.sourceKey, t.label)) == Vector(("T7", "Synthetic Topics")))
    assert(
      b.venues.map(v => (v.sourceNamespace, v.sourceKey, v.name)) == Vector(
        ("openalex-source", "S5", "Synth. J.")
      )
    )
    val e = b.extras.get
    assert(e.affiliations.head.institutionIds == b.institutions.map(_.institutionId))
    assert(e.affiliations.head.rawAffiliations == Vector("Synthetic University, Nowhere"))
    assert(e.topics.map(_.score) == Vector(0.75))
    assert(b.abstractText.map(_.text).contains("A synthetic abstract."))
    assert(b.work.get.abstractTextRef == b.abstractText.map(_.textHash))
    (b.institutions ++ b.topics ++ b.venues).foreach {
      case i: Institution => assert(Wire.validate(i).isRight)
      case t: Topic       => assert(Wire.validate(t).isRight)
      case v: Venue       => assert(Wire.validate(v).isRight)
    }
  }

  test(
    "OpenAlex: the requested DOI is the join key when the returned DOI differs (doi_match=false)"
  ) {
    val b = accepted(
      SourceNormalizers.openAlex(openAlex(returned = Some("https://doi.org/10.0000/alias.1")), ctx)
    )
    assert(b.work.get.doi.contains("10.0000/synth.alpha"))
    assert(b.extras.get.returnedDoi.contains("10.0000/alias.1"))
    assert(!b.extras.get.doiMatch)
    assert(b.issues.contains(SourceIssue.DoiMismatch))
    val none = accepted(SourceNormalizers.openAlex(openAlex(returned = None), ctx))
    assert(none.issues.contains(SourceIssue.ReturnedDoiMissing))
  }

  test("OpenAlex rejects: malformed JSON, non-200 envelope, no id, no title, nameless author") {
    assert(rejected(SourceNormalizers.openAlex("{broken", ctx)) == SourceReject.MalformedJson)
    assert(
      rejected(
        SourceNormalizers.openAlex(openAlex(httpStatus = 404), ctx)
      ) == SourceReject.UnsupportedEnvelope
    )
    assert(
      rejected(
        SourceNormalizers.openAlex(openAlex(id = "not-an-id"), ctx)
      ) == SourceReject.MissingKey
    )
    assert(
      rejected(SourceNormalizers.openAlex(openAlex(title = " "), ctx)) == SourceReject.MissingTitle
    )
    val nameless = Seq(ujson.Obj("author" -> ujson.Obj("id" -> "https://openalex.org/A9")))
    assert(
      rejected(
        SourceNormalizers.openAlex(openAlex(authors = nameless), ctx)
      ) == SourceReject.MissingAuthorName
    )
    assert(
      rejected(
        SourceNormalizers.openAlex(openAlex(requested = "nope"), ctx)
      ) == SourceReject.MissingKey
    )
  }

  test("OpenAlex partial record: no authors, no venue, invalid ORCID are kept with issues") {
    val bad = Seq(
      ujson.Obj(
        "raw_author_name" -> "Cy Partial",
        "author" -> ujson.Obj("orcid" -> "https://orcid.org/0000-0000-0000-0000")
      )
    )
    val b = accepted(SourceNormalizers.openAlex(openAlex(authors = bad), ctx))
    assert(b.work.get.authors.head.orcid.isEmpty)
    assert(b.issues.contains(SourceIssue.OrcidInvalidDropped))
    assert(
      accepted(SourceNormalizers.openAlex(openAlex(authors = Nil), ctx)).issues
        .contains(SourceIssue.NoAuthors)
    )
  }

  test("abstract inverted index is rebuilt by word position") {
    val idx = ujson.read("""{"b":[1,3],"a":[0],"c":[2]}""")
    assert(SourceNormalizers.invertedAbstract(Some(idx)).contains("a b c b"))
    assert(SourceNormalizers.invertedAbstract(None).isEmpty)
  }

  // ---- Crossref

  test(
    "Crossref: keyed by its own DOI (normalized), requested DOI as join key, ORCID and affiliations kept"
  ) {
    val b = accepted(SourceNormalizers.crossref(crossref(), ctx))
    val w = b.work.get
    assert(Wire.validate(w).isRight)
    assert(
      w.workId == "work:v1:doi:10.0000/synth.alpha" && w.sourceRecordId == "10.0000/synth.alpha"
    )
    assert(w.doi.contains("10.0000/synth.alpha") && w.year.contains(2020))
    assert(w.authors.map(_.rawName) == Vector("Ana Synth", "Bo Example"))
    assert(w.authors.head.orcid.contains(orcidFor(1)))
    assert(b.extras.get.affiliations.head.rawAffiliations == Vector("Synthetic University"))
    assert(
      b.venues.map(v => (v.sourceNamespace, v.sourceKey)) == Vector(("crossref-issn", "0000-000X"))
    )
    assert(b.abstractText.map(_.text).contains("A synthetic abstract ."))
    assert(b.extras.get.doiMatch && !b.issues.contains(SourceIssue.DoiMismatch))
  }

  test(
    "Crossref: a returned DOI that differs from the requested one is recorded and the request kept"
  ) {
    val b = accepted(SourceNormalizers.crossref(crossref(doi = "10.0000/OTHER.1"), ctx))
    assert(b.work.get.sourceRecordId == "10.0000/other.1")
    assert(b.work.get.doi.contains("10.0000/synth.alpha"))
    assert(b.issues.contains(SourceIssue.DoiMismatch))
    assert(!b.extras.get.doiMatch)
  }

  test("Crossref rejects: no DOI, no title, nameless author; consortium names are used") {
    assert(rejected(SourceNormalizers.crossref(crossref(doi = ""), ctx)) == SourceReject.MissingKey)
    assert(
      rejected(SourceNormalizers.crossref(crossref(title = Nil), ctx)) == SourceReject.MissingTitle
    )
    assert(
      rejected(
        SourceNormalizers.crossref(crossref(authors = Seq(ujson.Obj("sequence" -> "first"))), ctx)
      ) == SourceReject.MissingAuthorName
    )
    val consortium = accepted(
      SourceNormalizers.crossref(
        crossref(authors = Seq(ujson.Obj("name" -> "Synthetic Consortium"))),
        ctx
      )
    )
    assert(consortium.work.get.authors.map(_.rawName) == Vector("Synthetic Consortium"))
  }

  // ---- ORCID

  test(
    "ORCID: a minimized record becomes a profile with ROR and name-keyed institutions and self DOIs"
  ) {
    val b = accepted(SourceNormalizers.orcid(orcid(), ctx))
    val p = b.profile.get
    assert(p.orcid == orcidFor(1) && p.researcherId == s"researcher:v1:orcid:${orcidFor(1)}")
    assert(p.normalizedName == "ana synth")
    assert(
      p.workDois == Vector("10.0000/synth.alpha"),
      "only self DOIs, normalized; part-of and invalid dropped"
    )
    assert(b.issues.contains(SourceIssue.WorkDoiInvalidDropped))
    assert(
      b.institutions.map(i => (i.sourceNamespace, i.sourceKey)).toSet == Set(
        ("ror", "00synth00"),
        ("orcid-organization", "example lab")
      )
    )
    assert(p.employments.map(_.rorId) == Vector(Some("00synth00"), None))
    assert(p.provenance.snapshot == "orcid-snap")
  }

  // Review repair: J02 provenance names the text-normalization rules behind its keys and IDs.
  private def provenances(b: SourceBundle): Vector[Provenance] =
    b.work.toVector.flatMap(w => w.provenance +: w.authors.map(_.provenance)) ++
      b.extras.map(_.provenance) ++ b.abstractText.map(_.provenance) ++
      b.venues.map(_.provenance) ++ b.institutions.map(_.provenance) ++
      b.topics.map(_.provenance) ++ b.profile.map(_.provenance) ++
      b.request.map(_.provenance) ++ b.gap.map(_.provenance)

  test("review repair: every J02 record states the source and text normalization versions") {
    val expected = "hadoop-source-normalization-v2+hadoop-normalization-v2"
    assert(SourceNormalizers.PolicyVersion == expected)
    val bundles = Vector(
      accepted(SourceNormalizers.openAlex(openAlex(), ctx)),
      accepted(SourceNormalizers.crossref(crossref(), ctx)),
      accepted(SourceNormalizers.orcid(orcid(), ctx)),
      accepted(SourceNormalizers.doiRequest(doiRequest(), ctx))
    )
    bundles.foreach { b =>
      val ps = provenances(b)
      assert(ps.nonEmpty)
      ps.foreach(p => assert(p.policyVersion.contains(expected), b.recordKey))
    }
    assert(provenances(bundles(0)).size > 3, "OpenAlex work, mentions, extras, side entities")
  }

  test(
    "review repair: invisible characters do not change J02 names or name-keyed institution IDs"
  ) {
    // OpenAlex raw author name with a zero width space.
    val oa = openAlex(authors =
      Seq(
        ujson.Obj(
          "author_position" -> "first",
          "raw_author_name" -> "Ana Syn​th",
          "author" -> ujson.Obj("id" -> "https://openalex.org/A1")
        )
      )
    )
    val w = accepted(SourceNormalizers.openAlex(oa, ctx)).work.get
    assert(w.authors.map(_.normalizedName) == Vector("ana synth"))
    assert(w.authors.head.rawName == "Ana Syn​th", "the raw name stays lossless")

    // ORCID employment without ROR: the institution ID is keyed by the normalized name.
    def withOrg(name: String): String = {
      val j = ujson.read(orcid())
      j("record")("employments")(1)("organization_name") = name
      ujson.write(j)
    }
    def nameKeyed(line: String) =
      accepted(SourceNormalizers.orcid(line, ctx)).institutions
        .filter(_.sourceNamespace == "orcid-organization")
        .map(i => (i.institutionId, i.sourceKey))
    val plain = nameKeyed(withOrg("Example Lab"))
    assert(plain.map(_._2) == Vector("example lab"))
    assert(nameKeyed(withOrg("Exam­ple Lab")) == plain, "soft hyphen")
    assert(nameKeyed(withOrg("Example​ Lab")) == plain, "zero width space")
  }

  test("ORCID rejects: requested iD differs from the record, invalid iD, missing record") {
    assert(
      rejected(
        SourceNormalizers.orcid(orcid(recordOrcid = orcidFor(2)), ctx)
      ) == SourceReject.OrcidMismatch
    )
    assert(
      rejected(
        SourceNormalizers.orcid(orcid(requested = "0000-0000-0000-0000"), ctx)
      ) == SourceReject.MissingKey
    )
    assert(
      rejected(
        SourceNormalizers.orcid(
          """{"requested_orcid":"%s","http_status":200}""".format(orcidFor(1)),
          ctx
        )
      ) == SourceReject.UnsupportedEnvelope
    )
  }

  // ---- TSV rows

  test("DOI requests: header skipped, rows parsed with DBLP provenance, bad rows rejected") {
    assert(
      SourceNormalizers.doiRequest(doiRequestHeader, ctx) == SourceOutcome.Skipped("HEADER_ROW")
    )
    val r =
      accepted(SourceNormalizers.doiRequest(doiRequest("10.0000/SYNTH.Alpha"), ctx)).request.get
    assert(
      r.doi == "10.0000/synth.alpha" && r.dblpWorkId == "work:v1:dblp:journals/synth/Alpha20" && r.year
        .contains(2020)
    )
    assert(r.provenance.sourceDataset == SourceType.Dblp)
    assert(rejected(SourceNormalizers.doiRequest("a\tb", ctx)) == SourceReject.MalformedRow)
    assert(
      rejected(SourceNormalizers.doiRequest(doiRequest("nope"), ctx)) == SourceReject.MissingKey
    )
  }

  test("fetch status: ok rows are counted only; misses and errors become fetch gaps") {
    assert(
      SourceNormalizers.fetchStatus(
        "10.0000/a\tok\t200\t1\tt",
        SourceType.OpenAlex,
        ctx
      ) == SourceOutcome.Skipped("FETCH_OK")
    )
    val g = accepted(
      SourceNormalizers.fetchStatus("10.0000/a\tmiss\t404\t1\tt", SourceType.OpenAlex, ctx)
    ).gap.get
    assert((g.source, g.item, g.state, g.httpStatus) == ("OPENALEX", "10.0000/a", "miss", "404"))
    val e = accepted(
      SourceNormalizers.fetchStatus(
        s"${orcidFor(3)}\terror-too-large\t000\t1\tt",
        SourceType.Orcid,
        ctx
      )
    ).gap.get
    assert(e.state == "error-too-large" && e.provenance.snapshot == "orcid-snap")
    assert(
      rejected(
        SourceNormalizers.fetchStatus("only-one", SourceType.Orcid, ctx)
      ) == SourceReject.MalformedRow
    )
  }

  test("normalization is deterministic") {
    assert(
      SourceNormalizers.openAlex(openAlex(), ctx) == SourceNormalizers.openAlex(openAlex(), ctx)
    )
  }

  // ---- Core contracts (Phase 5, chunk A2): J02 writes only records its core validator accepts.

  test("ORCID: the profile is core's OrcidProfile and passes the core validator") {
    val p = accepted(SourceNormalizers.orcid(orcid(), ctx)).profile.get
    assert(p.schemaVersion == SchemaVersions.OrcidProfile.current)
    assert(p.schemaVersion == "orcid-profile-v1")
    val json = SourceNormalizeJob.encodeProfile(p).fold(e => fail(e.toString), identity)
    assert(Wire.decode[OrcidProfile](json) == Right(p))
  }

  test("J02 encodeProfile refuses a profile the core validator rejects") {
    val p = accepted(SourceNormalizers.orcid(orcid(), ctx)).profile.get
    val bad = Vector(
      p.copy(workDois = Vector("10.0000/b", "10.0000/a")) -> "workDois",
      p.copy(researcherId = "researcher:v1:orcid:0000-0000-0000-0099") -> "researcherId",
      p.copy(provenance =
        p.provenance.copy(sourceDataset = SourceType.OpenAlex)
      ) -> "sourceDataset",
      p.copy(employments = p.employments.map(_.copy(organizationName = ""))) -> "organizationName"
    )
    bad.foreach { case (q, field) =>
      val r = SourceNormalizeJob.encodeProfile(q)
      assert(r.left.exists(_.exists(_.path.contains(field))), s"$field: $r")
    }
  }

  test("J02 encodeWork writes a valid work and its mentions; any invalid record is a Left") {
    val w = accepted(SourceNormalizers.openAlex(openAlex(), ctx)).work.get
    val (wj, ms) = SourceNormalizeJob.encodeWork(w).fold(e => fail(e.toString), identity)
    assert(Wire.decode[WorkRecord](wj) == Right(w))
    assert(ms.map(Wire.decode[AuthorMention](_)) == w.authors.map(Right(_)))
    val badWork = SourceNormalizeJob.encodeWork(w.copy(schemaVersion = "work-record-v0"))
    assert(badWork.left.exists(_.exists(_.path == "$.schemaVersion")), badWork.toString)
    val badMention = w.copy(authors =
      w.authors.updated(0, w.authors.head.copy(schemaVersion = "author-mention-v0"))
    )
    val r = SourceNormalizeJob.encodeWork(badMention)
    assert(r.left.exists(_.exists(_.path.startsWith("authors[0]:"))), r.toString)
  }
}
