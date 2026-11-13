package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import Fixtures.ok

/**
 * Hand-checkable stable-ID cases. Every expected hashed ID below was computed outside Scala with
 * `printf '<namespace>\x1fv1\x1f<part>\x1f...' | sha256sum` (the oracle script is described in the
 * Phase 3 repair 01 report), so these tests pin the formulas, not just the implementation. Readable
 * IDs and percent-encodings are written out by hand; the UTF-8 bytes were checked with `od`.
 */
class StableIdSpec extends AnyFunSuite {

  private val Work = "work:v1:doi:10.0000/synthetic.work.1"
  private val A = "researcher:v1:orcid:0000-0000-0000-001X"
  private val B = "researcher:v1:orcid:0000-0000-0000-0028"
  private val Identity =
    "researcher-identity:v1:5f7c7205ecaa6b9bfa412a5cfd91bb42300f79fa4da1974e578d2920a5b1a317"
  private val InDigest = "sha256:a40299a37ab73d8bcc5ef0a74cbc1543781934becf82f8498abe4fe8a10734cf"
  private val CfgDigest = "sha256:c4469f28d3595855356f45e46aafff83e9326e257c94d5aab758cf25d8c40469"
  private val Fingerprint =
    "sha256:e9c64e461c5422d950fed0d627bc1ea7d175d384bcd3ffebfcc6a83f8d1f989c"
  private val Run = "run:v1:1440bea4e58c96eabba4fdba8c46c870cdaef9ee5db35d8d3359f9f08426717c"
  private val Run2 = "run:v1:b9abbdfb7ae3f1c3c79598476cf635bf31b1ad6a2f315dc42e2034098964d6f9"
  private val M1 = "mention:v1:b13905a5eee298ecd519b1a69fd0d379f02c2ff160351f5e013b5183db383f40"

  // ---- percent-encoding of readable ID values

  test("percent-encoding: unreserved bytes kept; %, space, ASCII symbols, non-ASCII as UTF-8 %XX") {
    val text = "a b%c<d>ü😀"
    val encoded = "a%20b%25c%3Cd%3E%C3%BC%F0%9F%98%80"
    assert(IdEncoding.encode(text) == Right(encoded))
    assert(IdEncoding.decode(encoded) == Right(text))
    assert(IdEncoding.encode("AZaz09._~-/:") == Right("AZaz09._~-/:"))
    assert(IdEncoding.encode("%") == Right("%25"))
  }

  test("percent-encoding: decode(encode(s)) == s for assorted text") {
    Vector(
      "",
      "plain",
      "100%",
      "%25",
      "a/b:c",
      "tab\tnew\nline",
      "é中😀",
      "(sici)<x>;[y]{z}#?&=+,@!$'\"*\\^`|"
    ).foreach { s =>
      val e = ok(IdEncoding.encode(s))
      assert(e.forall(c => c < 128), e)
      assert(IdEncoding.decode(e) == Right(s), s)
    }
  }

  test("percent-encoding: decode accepts only the canonical form") {
    Vector(
      "%c3%bc", // lowercase hex
      "%41", // escaped unreserved byte
      "%2", // truncated escape
      "%G0", // not hex
      "a b", // raw space
      "ü", // raw non-ASCII
      "%C3", // invalid UTF-8
      "%FF" // invalid UTF-8
    ).foreach(e => assert(IdEncoding.decode(e).isLeft, e))
  }

  test("percent-encoding: text that is not well-formed UTF-16 is rejected") {
    assert(IdEncoding.encode("a\uD800b").isLeft)
    assert(WorkId.of(WorkIdNamespace.DblpKey, "key\uDC00").isLeft)
  }

  // ---- work IDs (readable)

  test("work ID: work:v1:<source>:<normalized source ID>") {
    assert(ok(WorkId.of(WorkIdNamespace.Doi, "10.0000/synthetic.work.1")) == Work)
    assert(
      ok(WorkId.of(WorkIdNamespace.DblpKey, "synthetic/conf/Example1")) ==
        "work:v1:dblp:synthetic/conf/Example1"
    )
    assert(
      ok(WorkId.of(WorkIdNamespace.OpenAlexWork, "https://openalex.org/W0000000001")) ==
        "work:v1:openalex:W0000000001"
    )
    assert(
      ok(WorkId.of(WorkIdNamespace.Arxiv, "arXiv:0000.00001")) == "work:v1:arxiv:0000.00001"
    )
  }

  test("work ID: DOI resolver prefixes and case normalize to the same ID") {
    Vector(
      "https://doi.org/10.0000/SYNTHETIC.work.1",
      "http://dx.doi.org/10.0000/synthetic.work.1",
      "doi:10.0000/synthetic.WORK.1",
      "  10.0000/synthetic.work.1  "
    ).foreach(raw => assert(ok(WorkId.of(WorkIdNamespace.Doi, raw)) == Work, raw))
  }

  test("work ID: special characters are percent-encoded and the ID parses back") {
    val raw = "10.0000/(SICI)1-2(3)4:5<6::AID-7>8.0.CO;2-X"
    val id = ok(WorkId.of(WorkIdNamespace.Doi, raw))
    assert(id == "work:v1:doi:10.0000/%28sici%291-2%283%294:5%3C6::aid-7%3E8.0.co%3B2-x")
    assert(
      WorkId.parse(id) ==
        Right((WorkIdNamespace.Doi, "10.0000/(sici)1-2(3)4:5<6::aid-7>8.0.co;2-x"))
    )
    val spaced = ok(WorkId.of(WorkIdNamespace.DblpKey, "conf/x/A b%c"))
    assert(spaced == "work:v1:dblp:conf/x/A%20b%25c")
    assert(WorkId.parse(spaced) == Right((WorkIdNamespace.DblpKey, "conf/x/A b%c")))
  }

  test("work ID: rejects a non-DOI, an empty ID, and a missing namespace") {
    assert(WorkId.of(WorkIdNamespace.Doi, "not-a-doi").isLeft)
    assert(WorkId.of(WorkIdNamespace.Doi, "https://doi.org/").isLeft)
    assert(WorkId.of(WorkIdNamespace.DblpKey, "   ").isLeft)
    assert(WorkId.of(null, "x").isLeft)
  }

  test("work ID (m1): repeated prefixes and spaces after a prefix are stripped") {
    assert(
      ok(WorkId.of(WorkIdNamespace.Arxiv, "arXiv: arXiv:0000.00001")) == "work:v1:arxiv:0000.00001"
    )
    assert(
      ok(
        WorkId.of(WorkIdNamespace.Arxiv, " ARXIV:arxiv: arXiv:0000.00001 ")
      ) == "work:v1:arxiv:0000.00001"
    )
    assert(
      ok(WorkId.of(WorkIdNamespace.OpenAlexWork, "https://openalex.org/ W0000000001")) ==
        "work:v1:openalex:W0000000001"
    )
    assert(
      ok(
        WorkId.of(
          WorkIdNamespace.OpenAlexWork,
          "https://openalex.org/https://openalex.org/W0000000001"
        )
      ) ==
        "work:v1:openalex:W0000000001"
    )
    assert(
      ok(WorkId.of(WorkIdNamespace.Doi, "doi: https://doi.org/10.0000/SYNTHETIC.work.1")) == Work
    )
    assert(
      ok(WorkId.of(WorkIdNamespace.Doi, "https://doi.org/ doi:10.0000/synthetic.work.1")) == Work
    )
  }

  test("work ID (m1): every messy input gives a validator-accepted ID or a clear error") {
    val prefixes = Vector(
      "https://doi.org/",
      "HTTP://DX.DOI.ORG/",
      "doi:",
      "DOI: ",
      "https://openalex.org/",
      "https://openalex.org/ ",
      "arXiv:",
      "arXiv: ",
      "ARXIV:"
    )
    val bases = Vector(
      "10.0000/Synthetic.Work.1",
      "10.0000/(SICI)1-2<3>;x",
      "W0000000001",
      "0000.00001",
      "synthetic/conf/Example1",
      "conf/x/A b%c",
      "",
      " ",
      "\t",
      "10.0000",
      "not-a-doi",
      "x\u0000y",
      "a\uD800b",
      "%41"
    )
    val decorated = for {
      b <- bases
      p1 <- "" +: prefixes
      p2 <- "" +: prefixes
      pad <- Vector("", " ", "  \t")
    } yield pad + p1 + p2 + b + pad
    val inputs = decorated ++ prefixes ++ prefixes.map(p => p + p) ++ Vector("arXiv: arXiv:", null)
    var accepted = 0
    var rejected = 0
    for {
      ns <- WorkIdNamespace.values
      raw <- inputs
    } {
      WorkId.of(ns, raw) match {
        case Right(id) =>
          accepted += 1
          assert(WorkId.isWellFormed(id), s"$ns '$raw' -> $id")
          assert(StableId.isWellFormed(id, Vector(IdNamespace.Work)), s"$ns '$raw' -> $id")
          val record = Fixtures.work.copy(
            workId = id,
            workIdNamespace = ns,
            workIdSource = raw,
            authors = Vector.empty
          )
          val errors = WorkRecord.validator.errors(record)
          assert(errors.isEmpty, s"$ns '$raw' -> $id: $errors")
          // The ID is a fixed point: its own value maps back to the same ID.
          assert(WorkId.parse(id).flatMap { case (n, v) => WorkId.of(n, v) } == Right(id), id)
        case Left(message) =>
          rejected += 1
          assert(message.trim.nonEmpty, s"$ns '$raw'")
          assert(message.contains("work") || message.contains("DOI"), s"$ns '$raw': $message")
      }
    }
    assert(accepted > 1000 && rejected > 1000, s"accepted $accepted, rejected $rejected")
  }

  test("work ID: malformed readable forms are rejected") {
    Vector(
      "work:v1:doi:10.0000/SYNTHETIC.work.1", // not normalized (uppercase DOI)
      "work:v1:doi:https://doi.org/10.0000/synthetic.work.1", // resolver prefix kept
      "work:v1:doi:10.0000/a%2fb", // lowercase hex
      "work:v1:doi:10.0000/a%41", // escaped unreserved byte
      "work:v1:doi:10.0000/a b", // raw space
      "work:v1:doi:", // empty value
      "work:v1:doi", // no value
      "work:v1:isbn:0000", // unknown source
      "work:v1:DOI:10.0000/synthetic.work.1", // source token is case-sensitive
      "work:v2:doi:10.0000/synthetic.work.1", // wrong formula version
      "work:v1:dblp:%20conf/x", // value not trimmed
      "work:v1:openalex:https://openalex.org/W1", // OpenAlex prefix kept
      "work:v1:69dd382f731a21a664c62cf16f3b6cb319fc8b193c00fae0d77c38eae2b7be58" // old hashed form
    ).foreach { id =>
      assert(!WorkId.isWellFormed(id), id)
      assert(!StableId.isWellFormed(id), id)
    }
    assert(StableId.isWellFormed(Work, Vector(IdNamespace.Work)))
  }

  // ---- researcher IDs

  test("researcher ID from a validated ORCID iD is readable") {
    assert(ok(ResearcherId.orcid("0000-0000-0000-001X")) == A)
    assert(ok(ResearcherId.orcid("https://orcid.org/0000-0000-0000-0028")) == B)
    assert(ok(ResearcherId.orcid("0000-0000-0000-001x")) == A)
    assert(
      ok(ResearcherId.external(ExternalIdScheme.Orcid, "0000-0002-1825-0097")) ==
        "researcher:v1:orcid:0000-0002-1825-0097"
    )
    assert(ResearcherId.orcid("0000-0002-1825-0098").isLeft)
    assert(ResearcherId.orcidOf(A) == Some("0000-0000-0000-001X"))
  }

  test("only ORCID is a validated researcher ID scheme") {
    assert(ResearcherId.validatedSchemes == Vector(ExternalIdScheme.Orcid))
    assert(ResearcherId.external(ExternalIdScheme.OpenAlexAuthor, "A0000000001").isLeft)
    assert(ResearcherId.external(ExternalIdScheme.DblpPerson, "00/0000").isLeft)
    // They are still valid external IDs (stored, never a researcher ID).
    assert(ResearcherId.normalizeExternal(ExternalIdScheme.OpenAlexAuthor, "A0000000001").isRight)
    assert(ResearcherId.normalizeExternal(ExternalIdScheme.DblpPerson, "00/0000").isRight)
  }

  test("researcher ID: malformed readable forms are rejected") {
    Vector(
      "researcher:v1:orcid:0000-0000-0000-001x", // lowercase check character
      "researcher:v1:orcid:0000-0000-0000-0010", // wrong check character
      "researcher:v1:orcid:0000000000000010", // no hyphens
      "researcher:v1:orcid:https://orcid.org/0000-0000-0000-001X",
      "researcher:v1:openalex-author:A0000000001",
      "researcher:v1:dblp-person:00/0000",
      "researcher:v1:7a93639c7acfa3e5cadcfdb069f9d29bd7d40ffd35b2f0b80f3572fb668ad698"
    ).foreach(id => assert(!ResearcherId.isWellFormed(id), id))
    assert(ResearcherId.isWellFormed(A) && ResearcherId.isWellFormed(Identity))
  }

  test("researcher ID as a versioned ScholarChain identity (hashed)") {
    assert(ok(ResearcherId.identity("er-policy-1", "anchor-1")) == Identity)
    assert(
      ResearcherId.identity("er-policy-2", "anchor-1") != ResearcherId.identity(
        "er-policy-1",
        "anchor-1"
      )
    )
    assert(ResearcherId.identity("", "anchor-1").isLeft)
  }

  // ---- hashed IDs

  test("mention ID: source type, work source ID, and 1-based position") {
    assert(ok(MentionId.of(SourceType.Dblp, "synthetic/conf/Example1", 1)) == M1)
    assert(
      ok(MentionId.of(SourceType.Dblp, "synthetic/conf/Example1", 2)) ==
        "mention:v1:81682bbf9a85583abba20313f0d67472965d4c4f535a1c9e61e28d452f4b4422"
    )
    assert(MentionId.of(SourceType.Dblp, "synthetic/conf/Example1", 0).isLeft)
  }

  test("run fingerprint and run ID match the oracles") {
    assert(Fixtures.InputManifestDigest == InDigest)
    assert(Fixtures.ConfigDigest == CfgDigest)
    assert(
      ok(RunFingerprint.of("hadoop.parse-dblp", "code-0.1.0", InDigest, CfgDigest)) == Fingerprint
    )
    assert(ok(RunId.fromFingerprint(Fingerprint, Fixtures.Nonce1)) == Run)
    assert(
      ok(RunId.of("hadoop.parse-dblp", "code-0.1.0", InDigest, CfgDigest, Fixtures.Nonce1)) == Run
    )
  }

  test("two attempts with identical inputs: same fingerprint, different run and decision IDs") {
    val r1 = ok(RunId.of("hadoop.parse-dblp", "code-0.1.0", InDigest, CfgDigest, Fixtures.Nonce1))
    val r2 = ok(RunId.of("hadoop.parse-dblp", "code-0.1.0", InDigest, CfgDigest, Fixtures.Nonce2))
    assert(r1 == Run && r2 == Run2 && r1 != r2)
    val d1 = ok(MatchDecisionId.of(M1, A, "er-policy-1", r1))
    val d2 = ok(MatchDecisionId.of(M1, A, "er-policy-1", r2))
    assert(
      d1 == "match-decision:v1:adb44b0713f0e94aafead90469520d32aae1c6dad88bd7595ea2f5e163ed318f"
    )
    assert(
      d2 == "match-decision:v1:cb8687015f132a317180b689e3441d4e7dc4a05c1320c5900538e1c9eea58b2b"
    )
    val m1 = Fixtures.runManifest
    val m2 = m1.copy(
      runId = r2,
      attemptNonce = Fixtures.Nonce2,
      provenance = m1.provenance.copy(runId = r2)
    )
    assert(m1.inputFingerprint == m2.inputFingerprint)
    assert(RunManifest.validator.errors(m2).isEmpty, RunManifest.validator.errors(m2))
    // The same attempt (same nonce) reproduces its run ID.
    assert(
      RunId.of("hadoop.parse-dblp", "code-0.1.0", InDigest, CfgDigest, Fixtures.Nonce1) ==
        Right(r1)
    )
  }

  test("run ID: the attempt nonce must be 32 lowercase hex characters") {
    Vector(
      "6F1C2A9E4B7D3C5A8E0F1B2D3C4A5E6F",
      "6f1c2a9e4b7d3c5a8e0f1b2d3c4a5e6",
      "6f1c2a9e4b7d3c5a8e0f1b2d3c4a5e6f0",
      "6f1c2a9e-4b7d-3c5a-8e0f-1b2d3c4a",
      "zz1c2a9e4b7d3c5a8e0f1b2d3c4a5e6f",
      "",
      null
    ).foreach { n =>
      assert(!RunNonce.isValid(n), String.valueOf(n))
      assert(RunId.fromFingerprint(Fingerprint, n).isLeft, String.valueOf(n))
    }
  }

  test("run fingerprint: digests must be sha256 content hashes") {
    assert(RunFingerprint.of("s", "c", "input-digest-1", CfgDigest).isLeft)
    assert(RunFingerprint.of("s", "c", InDigest, "SHA256:" + CfgDigest.drop(7)).isLeft)
    assert(RunFingerprint.of("", "c", InDigest, CfgDigest).isLeft)
    assert(RunId.fromFingerprint("not-a-fingerprint", Fixtures.Nonce1).isLeft)
  }

  test("coauthor edge ID: ordered researcher IDs, window, and policy version") {
    assert(
      ok(CoauthorEdgeId.of(A, B, TimeWindow(2015, 2026), "coauthor-policy-1")) ==
        "coauthor-edge:v1:e8f9caafeffa202ab45c4e46d71aefb7ca2f4c34b8c77bfdf585a0d846518ec4"
    )
    assert(CoauthorEdgeId.of(B, A, TimeWindow(2015, 2026), "coauthor-policy-1").isLeft)
    assert(CoauthorEdgeId.of(A, A, TimeWindow(2015, 2026), "coauthor-policy-1").isLeft)
    assert(CoauthorEdgeId.of(A, B, TimeWindow(2026, 2015), "coauthor-policy-1").isLeft)
    assert(
      CoauthorEdgeId.of(A, B, TimeWindow(2015, 2020), "coauthor-policy-1") !=
        CoauthorEdgeId.of(A, B, TimeWindow(2015, 2026), "coauthor-policy-1")
    )
    assert(CoauthorEdgeId.of(Identity, A, TimeWindow(2015, 2026), "coauthor-policy-1").isRight)
  }

  test("graph edge, match decision, chunk, bundle, and entity-key IDs match the oracles") {
    assert(
      Fixtures.graphEdge.edgeId ==
        "graph-edge:v1:b38fc5863171abee4fcf6835f19f509db56c9ab6cf8ad10d74e24ef676ed635f"
    )
    assert(
      Fixtures.matchDecision.decisionId ==
        "match-decision:v1:adb44b0713f0e94aafead90469520d32aae1c6dad88bd7595ea2f5e163ed318f"
    )
    assert(
      Fixtures.chunkId ==
        "chunk:v1:088ab55f86ba338f6cc7c17242471703f938bc60bd59944665f238d5317b3b51"
    )
    assert(
      Fixtures.bundle.bundleId ==
        "evidence-bundle:v1:c84a1c27b693ca8862fd24afeeebe2219e22c175e3f763a0ea9250254e082bdb"
    )
    assert(
      Fixtures.venueId ==
        "venue:v1:9f2d7f76aeff876c9f20615f7a5df79b3bc73561fb14d9a95942b68185189dad"
    )
    assert(
      Fixtures.institution.institutionId ==
        "institution:v1:9abc599cfcb74ed8a96880be2a65e759ba9c4f44823601b22a4588dcea7f13fd"
    )
    assert(
      Fixtures.topic.topicId ==
        "topic:v1:a7ccca856f0faaedb6e1b1aceb0b7ffbd6c36c641498091204aa13bdb31dddb4"
    )
    assert(
      ok(DatasetSnapshotId.of(SourceType.Dblp, "2026-10-31")) ==
        "dataset-snapshot:v1:e5c0f1f3d8aa7ff030f5fc9f4b99a40a4009d506b3c2efbb917ef2546ba26fef"
    )
    assert(
      Fixtures.textHash ==
        "sha256:6778ec8c1d707ebe19e49d2dd60c679293691ba6358387044dd1409dce91d0be"
    )
  }

  // ---- evidence IDs

  private def evidenceIdOf(e: EvidenceItem): String = ok(EvidenceId.ofItem(e))

  test("evidence IDs match the oracles for text, metric, community, path, and source evidence") {
    assert(
      Fixtures.textEvidence.evidenceId ==
        "evidence:v1:8a4314867c09a1540f4c5c27caf4e378576c7dbe5d9b4db790849890779e8b8e"
    )
    assert(
      Fixtures.metricEvidence.evidenceId ==
        "evidence:v1:9abfe2bf3916a9f8ea477b70fa6946f28b57cccc908e03e62b7e32c0ff396054"
    )
    assert(
      Fixtures.communityEvidence.evidenceId ==
        "evidence:v1:42c6d9ed5a6f7f7bcbd36a9422bd54983021cd0bca3c407dffca58a0be6ce095"
    )
    assert(
      Fixtures.pathEvidence.evidenceId ==
        "evidence:v1:5030112fc58129b96e8fe342f6690bf655b29da1f317556a4daea4d347e69131"
    )
    assert(
      Fixtures.dblpSourceEvidence.evidenceId ==
        "evidence:v1:7e37c3fc0cd02610b406e71dad806e6b79383e7f5ab7e901af3a2ad01dd687f5"
    )
    assert(
      Fixtures.openAlexSourceEvidence.evidenceId ==
        "evidence:v1:de56ea50a82835fbce96776542ff65e7663d628aa628e49a7ac02ec570720b54"
    )
    // Phase 9 (evidence-item-v2) community-level evidence.
    assert(
      Fixtures.communitySizeEvidence.evidenceId ==
        "evidence:v1:ce803596629984f17e763b34e9212d5e66ee8dee835354e4201d53e6b56bf631"
    )
    assert(
      Fixtures.neighborCommunityEvidence.evidenceId ==
        "evidence:v1:b60b6846eb679576a17af19821e0bff4172c6e2b7fb6fe62112f8a4ad170194f"
    )
  }

  test("community ID: window and label, matching the oracle") {
    // printf 'community\x1fv1\x1f2015\x1f2026\x1fcommunity-1' | sha256sum
    assert(
      ok(CommunityId.of("community-1", TimeWindow(2015, 2026))) ==
        "community:v1:2eb84e8a97b3d692b67487d8a761300119e523b936c66134f979fb002081f519"
    )
    // printf 'community\x1fv1\x1f2015\x1f2026\x1fcommunity-2' | sha256sum
    assert(
      ok(CommunityId.of("community-2", TimeWindow(2015, 2026))) ==
        "community:v1:c57a65da677673832d2cdd4bc366de7f4cad417441f88698f5f9218d33cf046d"
    )
    assert(
      ok(CommunityId.of("community-1", TimeWindow(2015, 2020))) !=
        ok(CommunityId.of("community-1", TimeWindow(2015, 2026)))
    )
    // The label is used exactly as written.
    assert(
      ok(CommunityId.of(" community-1", TimeWindow(2015, 2026))) !=
        ok(CommunityId.of("community-1", TimeWindow(2015, 2026)))
    )
    assert(CommunityId.of(" ", TimeWindow(2015, 2026)).isLeft)
    assert(CommunityId.of(null, TimeWindow(2015, 2026)).isLeft)
    assert(CommunityId.of("community-1", TimeWindow(2026, 2015)).isLeft)
    assert(CommunityId.of("community-1", null).isLeft)
    assert(CommunityId.of("a\u001fb", TimeWindow(2015, 2026)).isLeft)
    val id = ok(CommunityId.of("community-1", TimeWindow(2015, 2026)))
    assert(StableId.isWellFormed(id, Vector(IdNamespace.Community)))
    assert(IdNamespace.hashed.contains(IdNamespace.Community))
  }

  test("community ID: a Spark community label is never a well-formed stable ID") {
    val label = "community:2015-2026:researcher:v1:orcid:0000-0000-0000-001X"
    assert(!StableId.isWellFormed(label))
    assert(CommunityId.of(label, TimeWindow(2015, 2026)).isRight)
  }

  test("evidence IDs (M1a): DBLP and OpenAlex SOURCE_RECORD items for one work, no text, differ") {
    val dblp = Fixtures.dblpSourceEvidence
    val openAlex = Fixtures.openAlexSourceEvidence
    assert(
      dblp.evidenceType == EvidenceType.SourceRecord && openAlex.evidenceType == dblp.evidenceType
    )
    assert(dblp.targetId == openAlex.targetId && dblp.workId == openAlex.workId)
    assert(dblp.provenance.runId == openAlex.provenance.runId)
    assert(dblp.text.isEmpty && dblp.textHash.isEmpty && openAlex.textHash.isEmpty)
    assert(dblp.evidenceId != openAlex.evidenceId)
    Vector(dblp, openAlex).foreach(e => assert(EvidenceItem.validator.errors(e).isEmpty, e))
    // Each distinguishing field alone changes the ID.
    val p = dblp.provenance
    assert(evidenceIdOf(dblp.copy(sourceUri = openAlex.sourceUri)) != dblp.evidenceId)
    assert(
      evidenceIdOf(dblp.copy(provenance = p.copy(sourceDataset = SourceType.OpenAlex))) !=
        dblp.evidenceId
    )
    assert(
      evidenceIdOf(dblp.copy(provenance = p.copy(sourceRecordId = "W0000000001"))) !=
        dblp.evidenceId
    )
  }

  test(
    "evidence IDs (M1b): TEXT_CHUNK items for chunks c1 and c2 of one work, no text hash, differ"
  ) {
    val c1 = Fixtures.chunkId
    val c2 = ok(ChunkId.of(Work, Fixtures.Snapshot, "abstract", 1, Fixtures.textHash))
    assert(c1 != c2)
    val base = Fixtures.textEvidence.copy(targetId = Work, text = None, textHash = None)
    val e1 = Fixtures.withEvidenceId(base.copy(chunkId = Some(c1)))
    val e2 = Fixtures.withEvidenceId(base.copy(chunkId = Some(c2)))
    assert(e1.evidenceId != e2.evidenceId)
    Vector(e1, e2).foreach(e => assert(EvidenceItem.validator.errors(e).isEmpty, e))
  }

  test("evidence IDs: every identity field changes the ID; score does not") {
    val t = Fixtures.textEvidence
    val m = Fixtures.metricEvidence
    val p = m.provenance
    val variants = Vector(
      t -> t.copy(targetId = Work),
      t -> t.copy(workId = None),
      t -> t.copy(workId = Some("work:v1:doi:10.0000/synthetic.work.2")),
      t -> t.copy(sourceUri = "urn:scholarchain:synthetic:chunk:2"),
      t -> t.copy(textHash = None, text = None),
      m -> m.copy(window = Some(TimeWindow(2015, 2020))),
      m -> m.copy(metric = Some(CollaborationMetric.WeightedDegree)),
      m -> m.copy(
        evidenceType = EvidenceType.Community,
        metric = None,
        value = None,
        communityId = Some("c")
      ),
      m -> m.copy(value = Some("4")),
      Fixtures.communitySizeEvidence -> Fixtures.communitySizeEvidence.copy(
        metric = Some(CollaborationMetric.CrossCommunityEdgeCount)
      ),
      Fixtures.neighborCommunityEvidence -> Fixtures.neighborCommunityEvidence.copy(
        relatedCommunityId = Some("community-3")
      ),
      m -> m.copy(provenance = p.copy(snapshot = "2026-11-01")),
      m -> m.copy(provenance = p.copy(runId = Run2)),
      m -> m.copy(provenance = p.copy(producer = "rag.other")),
      m -> m.copy(provenance = p.copy(policyVersion = None)),
      m -> m.copy(provenance = p.copy(policyVersion = Some("coauthor-policy-2"))),
      m -> m.copy(provenance = p.copy(derivedFrom = Vector.empty)),
      m -> m.copy(provenance = p.copy(derivedFrom = Vector(Work, Work)))
    )
    variants.foreach { case (before, after) =>
      assert(evidenceIdOf(after) != evidenceIdOf(before), after)
    }
    assert(evidenceIdOf(m.copy(score = 0.5)) == m.evidenceId)
  }

  test("evidence IDs: optional values must be absent or well-formed (no empty-string aliasing)") {
    val t = Fixtures.textEvidence
    assert(EvidenceId.ofItem(t.copy(workId = Some(""))).isLeft)
    assert(EvidenceId.ofItem(t.copy(chunkId = Some(""))).isLeft)
    assert(EvidenceId.ofItem(t.copy(chunkId = Some(Work))).isLeft)
    assert(EvidenceId.ofItem(t.copy(sourceUri = " ")).isLeft)
    assert(
      EvidenceId.ofItem(t.copy(provenance = t.provenance.copy(policyVersion = Some("")))).isLeft
    )
    assert(EvidenceId.ofItem(t.copy(provenance = null)).isLeft)
    assert(EvidenceId.ofItem(t.copy(sourceUri = "a\u001fb")).isLeft)
  }

  test("evidence IDs: one researcher's metric in two windows of one run are distinct") {
    val w1 = Fixtures.metricEvidence.evidenceId
    val w2 = evidenceIdOf(Fixtures.metricEvidence.copy(window = Some(TimeWindow(2015, 2020))))
    assert(w2 == "evidence:v1:32abe690fecc788bf00dd397764e3ccf2d578805a802e9b47c04330de75a1f61")
    assert(w1 != w2)
    val other =
      evidenceIdOf(Fixtures.metricEvidence.copy(metric = Some(CollaborationMetric.WeightedDegree)))
    assert(other != w1)
  }

  test("evidence IDs: two graph paths with the same target are distinct") {
    def pathId(path: Vector[String], window: Option[TimeWindow] = None) =
      evidenceIdOf(Fixtures.pathEvidence.copy(graphPath = Some(path), window = window))
    val p1 = pathId(Vector(A, B))
    val p2 = pathId(Vector(A, Identity, B))
    val p3 = pathId(Vector(Identity, B))
    assert(p1 == Fixtures.pathEvidence.evidenceId)
    assert(Vector(p1, p2, p3).distinct.size == 3)
    assert(pathId(Vector(A, B), Some(TimeWindow(2015, 2020))) != p1)
  }

  test("evidence IDs: two communities of one researcher are distinct") {
    val base = Fixtures.communityEvidence
    val c1 = base.evidenceId
    val c2 = evidenceIdOf(base.copy(communityId = Some("community-2")))
    assert(c1 != c2)
    assert(evidenceIdOf(base.copy(window = Some(TimeWindow(2015, 2020)))) != c1)
  }

  test("evidence IDs: type-specific inputs are required on their type and refused elsewhere") {
    val w = Some(TimeWindow(2015, 2026))
    val m = Some(CollaborationMetric.PublicationCount)
    val v = Some("4")
    val size = Some(CollaborationMetric.CommunitySize)
    val c1 = Some(Fixtures.CommunityLabel1)
    val c2 = Some(Fixtures.CommunityLabel2)
    val community = Fixtures.communityId1
    def of(
        t: EvidenceType,
        target: String,
        metric: Option[CollaborationMetric] = None,
        value: Option[String] = None,
        window: Option[TimeWindow] = None,
        community: Option[String] = None,
        related: Option[String] = None,
        path: Option[Vector[String]] = None
    ) =
      EvidenceId.of(
        t,
        target,
        None,
        "urn:scholarchain:synthetic:shape:1",
        None,
        path,
        metric,
        value,
        window,
        community,
        related,
        None,
        Fixtures.metricEvidence.provenance
      )
    assert(of(EvidenceType.Metric, A, metric = m, value = v, window = w).isRight)
    assert(of(EvidenceType.Metric, A, value = v, window = w).isLeft) // no metric
    assert(of(EvidenceType.Metric, A, metric = m, value = v).isLeft) // no window
    assert(of(EvidenceType.Metric, A, metric = m, window = w).isLeft) // no value
    assert(of(EvidenceType.Metric, A, metric = m, value = Some("04"), window = w).isLeft)
    assert(of(EvidenceType.Metric, A, metric = m, value = Some("4.5"), window = w).isLeft)
    assert(of(EvidenceType.Metric, A, metric = m, value = Some("-4"), window = w).isLeft)
    assert(of(EvidenceType.Metric, A, metric = m, value = v, window = w, community = c1).isLeft)
    assert(of(EvidenceType.Metric, A, metric = m, value = v, window = w, related = c2).isLeft)
    assert(of(EvidenceType.Metric, Work, metric = m, value = v, window = w).isLeft)
    assert(of(EvidenceType.Metric, community, metric = m, value = v, window = w).isLeft)
    // Community-level metrics target the community ID bound to the label and window.
    assert(of(EvidenceType.Metric, community, size, v, w, c1).isRight)
    assert(of(EvidenceType.Metric, community, size, v, w).isLeft) // no label
    assert(of(EvidenceType.Metric, community, size, v, w, c2).isLeft) // wrong label
    assert(of(EvidenceType.Metric, community, size, v, Some(TimeWindow(2015, 2020)), c1).isLeft)
    assert(of(EvidenceType.Metric, A, size, v, w, c1).isLeft) // researcher target
    assert(of(EvidenceType.Metric, community, size, v, w, c1, c2).isLeft) // related on METRIC
    // COMMUNITY: membership (researcher target) or neighbor (community target).
    assert(of(EvidenceType.Community, A, window = w, community = c1).isRight)
    assert(of(EvidenceType.Community, A, window = w).isLeft) // no community
    assert(of(EvidenceType.Community, A, community = Some("c")).isLeft) // no window
    assert(of(EvidenceType.Community, A, window = w, community = Some(" ")).isLeft)
    assert(of(EvidenceType.Community, A, window = w, community = c1, related = c2).isLeft)
    assert(of(EvidenceType.Community, A, m, v, w, c1).isLeft) // metric and value on COMMUNITY
    assert(of(EvidenceType.Community, community, window = w, community = c1, related = c2).isRight)
    assert(of(EvidenceType.Community, community, window = w, community = c1).isLeft) // no related
    assert(of(EvidenceType.Community, community, window = w, community = c1, related = c1).isLeft)
    assert(of(EvidenceType.Community, community, window = w, community = c2, related = c1).isLeft)
    assert(
      of(EvidenceType.Community, community, window = w, community = c1, related = Some(" ")).isLeft
    )
    assert(of(EvidenceType.Community, Work, window = w, community = c1).isLeft)
    // GRAPH_PATH and the rest.
    assert(of(EvidenceType.GraphPath, B).isLeft) // no path
    assert(of(EvidenceType.GraphPath, B, path = Some(Vector(B))).isLeft) // one node
    assert(of(EvidenceType.GraphPath, A, path = Some(Vector(A, B))).isLeft) // target != last
    assert(of(EvidenceType.GraphPath, B, path = Some(Vector("x", B))).isLeft) // malformed node
    assert(of(EvidenceType.SourceRecord, Work, metric = m, window = w).isLeft)
    assert(of(EvidenceType.SourceRecord, Work, value = v).isLeft)
    assert(of(EvidenceType.SourceRecord, Work, related = c2).isLeft)
    assert(of(EvidenceType.CoauthorEdge, A, community = Some("c"), window = w).isLeft)
    assert(of(EvidenceType.SourceRecord, B, path = Some(Vector(A, B))).isLeft)
    assert(
      of(
        EvidenceType.Metric,
        A,
        metric = m,
        value = v,
        window = Some(TimeWindow(2020, 2019))
      ).isLeft
    )
    assert(of(EvidenceType.SourceRecord, "not-an-id").isLeft)
    assert(of(EvidenceType.SourceRecord, Work).isRight)
  }

  test("bundle ID does not depend on item order") {
    val e = Vector(Fixtures.textEvidence.evidenceId, Fixtures.metricEvidence.evidenceId)
    assert(
      EvidenceBundleId.of(Fixtures.QueryId, e) == EvidenceBundleId.of(Fixtures.QueryId, e.reverse)
    )
  }

  test("derive: hashed namespaces only, and the reserved separator is rejected") {
    assert(StableId.derive(IdNamespace.Mention, Vector("DBLP", "a\u001fb")).isLeft)
    assert(StableId.derive("not-a-namespace", Vector("x")).isLeft)
    assert(StableId.derive(IdNamespace.Work, Vector("doi", "10.0000/x")).isLeft)
    assert(StableId.derive(IdNamespace.Researcher, Vector("orcid", "x")).isLeft)
    assert(IdNamespace.readable == Vector(IdNamespace.Work, IdNamespace.Researcher))
    assert(IdNamespace.hashed.size + IdNamespace.readable.size == IdNamespace.all.size)
  }

  test("well-formedness: hashed IDs need namespace, v1, and 64 lowercase hex") {
    assert(StableId.isWellFormed(Run))
    Vector(
      Run.replace(":v1:", ":v2:"),
      "run:v1:" + Run.drop(7).toUpperCase,
      Run.dropRight(1),
      "unknown:v1:" + Run.drop(7),
      " " + Run,
      "openalex:A123",
      "",
      null
    ).foreach(id => assert(!StableId.isWellFormed(id), String.valueOf(id)))
    assert(StableId.isWellFormed(A, IdNamespace.researcherNamespaces))
    assert(!StableId.isWellFormed(A, Vector(IdNamespace.Work)))
  }

  // ---- pair rule

  test("pair canonicalization: plain String order, equal IDs rejected") {
    assert(CoauthorPair.canonical(A, B) == Right((A, B)))
    assert(CoauthorPair.canonical(B, A) == Right((A, B)))
    assert(CoauthorPair.canonical(A, A).isLeft)
    assert(CoauthorPair.isCanonical(A, B))
    assert(!CoauthorPair.isCanonical(B, A))
    assert(!CoauthorPair.isCanonical(A, A))
  }

  test("pair canonicalization: identity IDs sort before ORCID-based IDs ('-' < ':')") {
    assert(CoauthorPair.canonical(A, Identity) == Right((Identity, A)))
    assert(CoauthorPair.canonical(Identity, B) == Right((Identity, B)))
    val other =
      "researcher-identity:v1:0000000000000000000000000000000000000000000000000000000000000000"
    assert(CoauthorPair.canonical(Identity, other) == Right((other, Identity)))
    // ORCID-based IDs share a prefix, so they sort exactly as their iDs do.
    assert(
      math.signum(A.compareTo(B)) ==
        math.signum("0000-0000-0000-001X".compareTo("0000-0000-0000-0028"))
    )
    val documented = ok(ResearcherId.orcid("0000-0002-1825-0097"))
    assert(CoauthorPair.canonical(documented, A) == Right((A, documented)))
    // Readable IDs are ASCII, so String order equals UTF-8 byte order.
    Vector(A, B, Identity, Work).foreach(id => assert(id.forall(_ < 128), id))
  }

  test("pair candidate builder swaps positions with researchers") {
    val c = ok(
      CoauthorPairCandidate.canonical(
        (Fixtures.researcherB, 1),
        (Fixtures.researcherA, 3),
        Fixtures.workId,
        2020,
        3,
        Fixtures.provenance
      )
    )
    assert(c.researcherA == Fixtures.researcherA && c.positionA == 3)
    assert(c.researcherB == Fixtures.researcherB && c.positionB == 1)
    assert(
      CoauthorPairCandidate
        .canonical(
          (Fixtures.researcherA, 1),
          (Fixtures.researcherA, 2),
          Fixtures.workId,
          2020,
          2,
          Fixtures.provenance
        )
        .isLeft
    )
  }

  test("time window parsing") {
    assert(TimeWindow.parse("2000-2005") == Right(TimeWindow(2000, 2005)))
    assert(TimeWindow.parse(" 2010 - 2010 ") == Right(TimeWindow(2010, 2010)))
    assert(TimeWindow.parse("2006-2005").isLeft)
    assert(TimeWindow.parse("2006").isLeft)
    assert(TimeWindow.parse(null).isLeft)
  }
}
