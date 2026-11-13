package scholarchain.rag.answer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.*
import scholarchain.rag.evidence.AssembledEvidence
import scholarchain.rag.graph.GraphFixtures
import scholarchain.rag.pipeline.PipelineFixtures

/**
 * `claim-verification-v2` text rules: numbers fail closed (`claim-numbers-v2`: scaled and suffixed
 * forms, ordinals, tens and compound number words, `one`, and `zero` are read or rejected, never
 * ignored), and the text is bound to the supported assertions (`claim-binding-v1`: researcher names
 * and IDs, path hops in order, comparative and superlative wording). Codes are written as literals
 * so that these tests state the rule independently of the implementation's constants.
 */
class ClaimTextBindingSpec extends AnyFunSuite {
  import ClaimAssertion.*
  import GraphFixtures.{edgeBetween, A1, B, H, TW, X1}

  private val verifier = new ClaimVerificationAgent(PipelineFixtures.settings().verification)

  private def evidenceFor(question: String, id: String): AssembledEvidence =
    PipelineFixtures
      .world()
      .pipeline
      .answer("s", id, question)
      .assembled
      .getOrElse(fail("no bundle"))

  private lazy val coauthors =
    evidenceFor("How many distinct coauthors does \"Hub Researcher\" have in 2020-2026?", "q-b-1")
  private lazy val path =
    evidenceFor("What is the shortest path between \"Hub Researcher\" and \"Xavier One\"?", "q-b-2")
  private lazy val bridges = evidenceFor("Who are the bridge researchers in 2020-2026?", "q-b-3")

  private val D = CollaborationMetric.DistinctCoauthorCount
  private val BS = CollaborationMetric.BridgeScore

  private def one(e: AssembledEvidence, text: String, ids: Vector[String], as: ClaimAssertion*) =
    verifier.verify(Vector(DraftClaim("c1", text, ids, as.toVector, None)), e).claims.head

  private def hubMetric =
    coauthors.deterministic
      .find(d =>
        d.item.evidenceType == EvidenceType.Metric && d.item.targetId == H && d.item.metric
          .contains(D) && !SourceUriFacts.isRanking(d.item)
      )
      .getOrElse(fail("no hub metric"))

  private def pathItem = path.deterministic.find(_.item.evidenceType == EvidenceType.GraphPath).get

  private def hubAdaEdge =
    path.deterministic
      .find(d =>
        d.item.evidenceType == EvidenceType.CoauthorEdge && d.item.targetId == edgeBetween(
          H,
          A1
        ).graphEdgeId
      )
      .get

  private val V = VerificationStatus.Verified
  private val U = VerificationStatus.Unsupported

  // ---- finding 1: numbers fail closed

  test("an ordinal word that is not the stored rank makes a rank claim UNSUPPORTED") {
    // a stored BRIDGE_SCORE ranking position below the top (the reviewer's case: stored rank 3)
    val r = bridges.deterministic
      .filter(d =>
        d.item.evidenceType == EvidenceType.Metric && d.item.metric.contains(BS) &&
          SourceUriFacts.isRanking(d.item) &&
          SourceUriFacts.ofItem(d.item).long("competitionRank").exists(_ > 1L)
      )
      .sortBy(d => -SourceUriFacts.ofItem(d.item).long("competitionRank").get)
      .headOption
      .getOrElse(fail("no BRIDGE_SCORE ranking item below rank 1"))
    val rank = SourceUriFacts.ofItem(r.item).long("competitionRank").get
    val t = r.item.targetId
    val first = one(
      bridges,
      s"Researcher $t ranks first by BRIDGE_SCORE in 2020-2026.",
      Vector(r.evidenceId),
      Rank(t, BS, TW, rank)
    )
    assert(first.status == U, first)
    assert(
      first.codes.contains("NUMBER_NOT_IN_EVIDENCE") && first.uncoveredNumbers == Vector("first")
    )
    // the stored rank written as digits or digits with an ordinal suffix verifies
    Vector(s"$rank", s"${rank}${if (rank == 2) "nd" else if (rank == 3) "rd" else "th"}").foreach {
      w =>
        val ok = one(
          bridges,
          s"Researcher $t ranks $w by BRIDGE_SCORE in 2020-2026.",
          Vector(r.evidenceId),
          Rank(t, BS, TW, rank)
        )
        assert(ok.status == V, ok)
    }
  }

  test("scaled, suffixed, and decade forms are rejected, never ignored") {
    val m = hubMetric
    Vector("42k", "4k", "10M", "1.5bn", "3x", "4x", "1990s", "4s", "v4", "4:1", "4/4", ".4")
      .foreach { tok =>
        val c = one(
          coauthors,
          s"Hub Researcher has $tok coauthors in 2020-2026.",
          Vector(m.evidenceId),
          Metric(H, D, TW, "4")
        )
        assert(c.status == U, s"$tok: $c")
        assert(c.codes.contains("NUMBER_NOT_IN_EVIDENCE"), s"$tok: $c")
      }
    val pct = one(
      coauthors,
      "Hub Researcher has 4% of the coauthors in 2020-2026.",
      Vector(m.evidenceId),
      Metric(H, D, TW, "4")
    )
    assert(pct.status == U, pct)
  }

  test("tens, compound, ordinal, multiplicative, one, and zero number words are read") {
    val m = hubMetric
    Vector(
      "thirty",
      "Ninety",
      "twenty-one",
      "forty four",
      "one",
      "zero",
      "second",
      "twenty-first",
      "1st",
      "twice",
      "hundreds of"
    ).foreach { w =>
      val c = one(
        coauthors,
        s"Hub Researcher has 4 distinct coauthors in 2020-2026 and $w papers.",
        Vector(m.evidenceId),
        Metric(H, D, TW, "4")
      )
      assert(c.status == U, s"$w: $c")
      assert(c.uncoveredNumbers.nonEmpty, s"$w: $c")
    }
    // the stored value written as a word is covered
    val four = one(
      coauthors,
      "Hub Researcher has four distinct coauthors in 2020-2026.",
      Vector(m.evidenceId),
      Metric(H, D, TW, "4")
    )
    assert(four.status == V, four)
  }

  test("TextNumbers v2 reads exact values and rejects every other numeric token") {
    def read(t: String) = TextNumbers.in(t).map(f => f.text -> f.value.map(_.toPlainString))
    assert(read("in 2020-2026.") == Vector("2020" -> Some("2020"), "2026" -> Some("2026")))
    assert(read("1,234 and 0.67") == Vector("1,234" -> Some("1234"), "0.67" -> Some("0.67")))
    assert(read("twenty-one") == Vector("twenty-one" -> Some("21")))
    assert(read("the 3rd") == Vector("3rd" -> Some("3")))
    assert(read("a -3 change") == Vector("-3" -> Some("-3")))
    assert(read("42k") == Vector("42k" -> None))
    assert(read("thousands") == Vector("thousands" -> None))
    // metric names and stable IDs are identifiers, not numbers
    assert(read(s"MAXIMUM_COAUTHORS_ON_ONE_PAPER of $H") == Vector.empty)
    assert(TextNumbers.Version == "claim-numbers-v2")
  }

  // ---- finding 2: text bound to the assertions

  test("a path claim whose text does not name the stored hops in order is UNSUPPORTED") {
    val p = pathItem
    val hops = Path(Vector(H, A1, B, X1), TW)
    val through = one(
      path,
      "Hub Researcher reaches Xavier One in 3 hops through Zed Unknown.",
      Vector(p.evidenceId),
      hops
    )
    assert(through.status == U, through)
    assert(through.codes.contains("PATH_HOPS_NOT_NAMED"), through)
    val reversed = one(
      path,
      s"Hub Researcher reaches Xavier One in 3 hops: Xavier One, $B, $A1, Hub Researcher.",
      Vector(p.evidenceId),
      hops
    )
    assert(reversed.status == U && reversed.codes.contains("PATH_HOPS_NOT_NAMED"), reversed)
    val named = one(
      path,
      s"Hub Researcher reaches Xavier One in 3 hops, the shortest path: Hub Researcher, $A1, $B, Xavier One.",
      Vector(p.evidenceId),
      hops
    )
    assert(named.status == V, named)
  }

  test(
    "a stored researcher named in the text but in none of the claim's assertions is UNSUPPORTED"
  ) {
    val e = hubAdaEdge
    val edge = CoauthorEdge(Vector(H, A1), TW, Some(3L))
    val byName = one(
      path,
      "Hub Researcher and Xavier One share 3 joint publications in 2020-2026.",
      Vector(e.evidenceId),
      edge
    )
    assert(byName.status == U && byName.codes.contains("MENTION_NOT_BOUND"), byName)
    // case and whitespace do not hide a stored name
    val spaced = one(
      path,
      s"$A1 and Hub Researcher share 3 joint publications in 2020-2026, as did xavier   one.",
      Vector(e.evidenceId),
      edge
    )
    assert(spaced.status == U && spaced.codes.contains("MENTION_NOT_BOUND"), spaced)
    val byId = one(
      path,
      s"Hub Researcher and $X1 share 3 joint publications in 2020-2026.",
      Vector(e.evidenceId),
      edge
    )
    assert(byId.status == U && byId.codes.contains("MENTION_NOT_BOUND"), byId)
    val ok = one(
      path,
      s"Hub Researcher and $A1 share 3 joint publications in 2020-2026.",
      Vector(e.evidenceId),
      edge
    )
    assert(ok.status == V, ok)
  }

  test(
    "comparative and superlative wording is not VERIFIED unless a rank-1 or path assertion binds it"
  ) {
    val e = hubAdaEdge
    val central = one(
      path,
      "Ada One is the most central bridge.",
      Vector(e.evidenceId),
      CoauthorEdge(Vector(H, A1), TW, None)
    )
    assert(central.status == U && central.codes.contains("COMPARISON_NOT_VERIFIED"), central)
    val more = one(
      path,
      s"Hub Researcher has more joint publications with $A1 than anyone, 3 in 2020-2026.",
      Vector(e.evidenceId),
      CoauthorEdge(Vector(H, A1), TW, Some(3L))
    )
    assert(more.status == U && more.codes.contains("COMPARISON_NOT_VERIFIED"), more)
    // a top-of-ranking word is bound by a verified rank 1
    val top = bridges.deterministic
      .find(d =>
        d.item.evidenceType == EvidenceType.Metric && d.item.metric.contains(BS) &&
          SourceUriFacts.isRanking(d.item) &&
          SourceUriFacts.ofItem(d.item).long("competitionRank").contains(1L)
      )
      .getOrElse(fail("no rank-1 bridge item"))
    val t = top.item.targetId
    val highest = one(
      bridges,
      s"$t has the highest BRIDGE_SCORE in 2020-2026 (rank 1).",
      Vector(top.evidenceId),
      Rank(t, BS, TW, 1L)
    )
    assert(highest.status == V, highest)
    val lowest = one(
      bridges,
      s"$t has the lowest BRIDGE_SCORE in 2020-2026 (rank 1).",
      Vector(top.evidenceId),
      Rank(t, BS, TW, 1L)
    )
    assert(lowest.status == U && lowest.codes.contains("COMPARISON_NOT_VERIFIED"), lowest)
  }

  test("the verifier rule version is claim-verification-v2") {
    assert(ClaimVerificationAgent.Version == "claim-verification-v2")
    assert(verifier.verify(Vector.empty, coauthors).version == "claim-verification-v2")
  }
}
