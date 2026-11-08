package scholarchain.er.evaluation

import scala.collection.mutable

import scholarchain.core.{AuthorMention, MatchDecision, WorkRecord}
import scholarchain.core.resolution.{MatchCandidate, MatchCandidateKind}
import scholarchain.er.policy.MatchPath
import scholarchain.er.review.Stratum

/**
 * A gold pair traced to its records: the decision in the real run output, the J06 candidate, both
 * works, and both mentions; plus the adjudicated decision of the adjudication run, when the pair
 * was among the pairs sent to the adjudicator.
 */
final case class TracedPair(
    gold: GoldPair,
    decision: MatchDecision,
    candidate: MatchCandidate,
    workA: WorkRecord,
    workB: WorkRecord,
    mentionA: AuthorMention,
    mentionB: AuthorMention,
    adjudicated: Option[MatchDecision]
)

/**
 * Traces every gold pair to its J06 candidate and source records, failing on any break: the
 * decision of the candidate key must exist in the run output and equal the system-decision row
 * (decision ID, run, mentions, outcome, score, rules, reasons, path, stratum); the candidate must
 * exist with the same mentions and the labeled work IDs; each work must hold its mention with the
 * labeled source, source record ID, and name.
 */
object Trace {

  def verify(
      pairs: Vector[GoldPair],
      decisions: Map[String, MatchDecision],
      candidates: Map[String, MatchCandidate],
      works: Map[String, WorkRecord],
      adjudicated: Map[String, MatchDecision]
  ): Either[Vector[String], Vector[TracedPair]] = {
    val errors = Vector.newBuilder[String]
    val out = pairs.flatMap { g =>
      val s = g.system
      val id = g.pairId
      val problems = mutable.ArrayBuffer.empty[String]
      def check(ok: Boolean, m: => String): Unit = if (!ok) problems += m
      val decision = decisions.get(s.candidateKey)
      check(decision.isDefined, s"no decision for candidate ${s.candidateKey} in the run output")
      decision.foreach { d =>
        check(d.decisionId == s.decisionId, "decision ID differs from the run output")
        check(d.runId == s.runId, "run ID differs from the run output")
        check(d.sourceId == s.sourceId && d.targetId == s.targetId, "mentions differ")
        check(d.decision == s.outcome, "outcome differs from the run output")
        check(d.features.get("er.score") == s.score, "score differs from the run output")
        check(d.rulesFired == s.rulesFired, "rules fired differ from the run output")
        check(d.reasonCodes == s.reasonCodes, "reason codes differ from the run output")
        check(d.policyVersion == s.policyVersion, "policy version differs from the run output")
        check(
          MatchPath.fromRulesFired(d.rulesFired).map(_.token).getOrElse("") == s.matchPath,
          "match path differs from the rules fired"
        )
        check(Stratum.of(d) == s.stratum, "stratum differs from the run output")
      }
      val candidate = candidates.get(s.candidateKey)
      check(candidate.isDefined, s"candidate ${s.candidateKey} not found in the J06 input")
      candidate.foreach { c =>
        check(c.kind == MatchCandidateKind.Mention, "candidate is not a researcher candidate")
        check(c.entityA == s.sourceId && c.entityB == s.targetId, "candidate mentions differ")
        check(c.workA == g.labeled.a.workId, "candidate workA differs from a_work_id")
        check(c.workB == g.labeled.b.workId, "candidate workB differs from b_work_id")
      }
      def side(l: LabeledSide, tag: String): Option[(WorkRecord, AuthorMention)] =
        works.get(l.workId) match {
          case None => problems += s"$tag work ${l.workId} not found"; None
          case Some(w) =>
            w.authors.find(_.mentionId == l.mentionId) match {
              case None => problems += s"$tag mention ${l.mentionId} not in work ${l.workId}"; None
              case Some(m) =>
                check(m.source.wire == l.source, s"$tag source differs from the source record")
                check(
                  m.sourceRecordId == l.sourceRecordId,
                  s"$tag source record ID differs from the source record"
                )
                check(m.rawName == l.name, s"$tag name differs from the source record")
                Some((w, m))
            }
        }
      val a = side(g.labeled.a, "a")
      val b = side(g.labeled.b, "b")
      val adj = adjudicated.get(s.candidateKey)
      adj.foreach { x =>
        check(x.sourceId == s.sourceId && x.targetId == s.targetId, "adjudicated mentions differ")
        check(
          MatchPath.fromRulesFired(x.rulesFired).contains(MatchPath.LlmAdjudicated),
          "adjudicated decision does not carry the llm-adjudicated rule"
        )
      }
      if (problems.nonEmpty) { problems.foreach(p => errors += s"$id: $p"); None }
      else
        for {
          d <- decision
          c <- candidate
          (wa, ma) <- a
          (wb, mb) <- b
        } yield TracedPair(g, d, c, wa, wb, ma, mb, adj)
    }
    val found = errors.result()
    if (found.nonEmpty) Left(found) else Right(out)
  }
}
