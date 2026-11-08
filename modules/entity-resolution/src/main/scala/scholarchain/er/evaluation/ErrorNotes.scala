package scholarchain.er.evaluation

import java.util.Locale

import scholarchain.core.MatchOutcome
import scholarchain.er.policy.MatchPath

/**
 * The kind of a gold-set error: a false positive, a decided false negative, or an unresolved one.
 */
sealed abstract class ErrorKind(val id: String, val title: String)

object ErrorKind {
  case object FalsePositive
      extends ErrorKind("false-positive", "False positives (gold different, ACCEPTED)")
  case object FalseNegativeDecided
      extends ErrorKind(
        "false-negative-decided",
        "False negatives, decided (gold same, REJECTED or CONFLICT)"
      )
  case object FalseNegativeUnresolved
      extends ErrorKind(
        "false-negative-unresolved",
        "False negatives under the headline treatment (gold same, UNRESOLVED)"
      )

  val values: Vector[ErrorKind] =
    Vector(FalsePositive, FalseNegativeDecided, FalseNegativeUnresolved)

  def of(l: GoldLabel, o: MatchOutcome): Option[ErrorKind] = (l, o) match {
    case (GoldLabel.Different, MatchOutcome.Accepted) => Some(FalsePositive)
    case (GoldLabel.Same, MatchOutcome.Rejected | MatchOutcome.Conflict) =>
      Some(FalseNegativeDecided)
    case (GoldLabel.Same, MatchOutcome.Unresolved) => Some(FalseNegativeUnresolved)
    case _                                         => None
  }
}

/** A cause category and a short factual note for one error, built from the recorded decision. */
final case class ErrorNote(category: String, note: String)

/**
 * Deterministic error notes. The facts are the recorded decision's features, rules, and reason
 * codes; the "likely cause" is a fixed reading of those facts, not a model output.
 */
object ErrorNotes {

  private def fmt(d: Double): String = String.format(Locale.ROOT, "%.2f", Double.box(d))

  def facts(t: TracedPair): String = {
    val f = t.decision.features
    def v(k: String): String = f.get(k).map(fmt).getOrElse("n/a")
    val shared = f.get("j06.coauthorOverlap").map(x => x.toLong.toString).getOrElse("n/a")
    val venue = f.get("er.venueCompatibility") match {
      case Some(1.0) => "same venue"
      case Some(_)   => "different venues"
      case None      => "venue unknown"
    }
    val gap = f.get("j06.yearGap").map(_.toLong.toString).getOrElse("n/a")
    s"score ${v("er.score")}; name similarity ${v("er.nameSimilarity")}, initials " +
      s"${v("er.initialsCompatibility")}, shared coauthors $shared, title similarity " +
      s"${v("er.titleSimilarity")}, $venue, year gap $gap"
  }

  def of(t: TracedPair): ErrorNote = {
    val d = t.decision
    val reasons = d.reasonCodes.toSet
    val f = d.features
    val path = MatchPath.fromRulesFired(d.rulesFired)
    val shared = f.getOrElse("j06.coauthorOverlap", 0.0)
    val name = f.getOrElse("er.nameSimilarity", 0.0)
    val initials = f.get("er.initialsCompatibility")
    val dblpSplit = reasons.contains("SOURCE_ID_DISAGREES_DBLP_PERSON")
    val facts = this.facts(t)
    def n(category: String, lead: String, cause: String): ErrorNote =
      ErrorNote(category, s"$lead ($facts). Likely cause: $cause.")
    (t.gold.label, d.decision, path) match {
      case (GoldLabel.Different, MatchOutcome.Accepted, Some(MatchPath.ExactId)) =>
        if (reasons.contains("SOURCE_ID_MATCH_DBLP_PERSON"))
          n(
            "fp-same-dblp-person-key",
            "Accepted by the source-ID rule: both mentions carry the same dblp person key",
            "the dblp person record groups two people of the same name, or the label and dblp's " +
              "disambiguation disagree"
          )
        else
          n(
            "fp-same-identifier",
            s"Accepted by an exact-ID rule (${d.reasonCodes.filter(_.contains("MATCH")).mkString(", ")})",
            "an identifier attached to the wrong person in a source record"
          )
      case (
            GoldLabel.Different,
            MatchOutcome.Accepted,
            Some(MatchPath.DeterministicBibliographic)
          ) =>
        n(
          "fp-same-work-same-slot",
          "Accepted by the deterministic rule: same title key, year, family name, and author slot " +
            s"in ${t.candidate.sourceA.wire} and ${t.candidate.sourceB.wire}",
          "two sources list different people in the same slot of one work, or the label disagrees " +
            "with the shared work record"
        )
      case (GoldLabel.Different, MatchOutcome.Accepted, _) =>
        if (shared > 0.0 && name < 0.9)
          n(
            "fp-score-coauthors-outweigh-given-name",
            "Accepted by score at or above the accept threshold although the given names differ",
            "two people with the same family name and first initial share coauthors (one " +
              "collaboration circle), and the coauthor evidence outweighs the given-name mismatch"
          )
        else if (shared > 0.0)
          n(
            "fp-score-shared-coauthors-same-name",
            "Accepted by score at or above the accept threshold",
            "two people with the same or nearly the same name share coauthors"
          )
        else
          n(
            "fp-score-name-and-context",
            "Accepted by score at or above the accept threshold without a shared coauthor",
            "an identical or near-identical name plus venue, topic, or year agreement carries the score"
          )
      case (GoldLabel.Same, MatchOutcome.Conflict, _) =>
        val support =
          if (reasons.contains("CONFLICT_SUPPORTED_BY_OTHER_EVIDENCE")) "supported"
          else "not supported"
        n(
          "fn-orcid-conflict",
          s"CONFLICT: the two mentions carry different ORCIDs (${d.reasonCodes.filter(_.startsWith("ID_CONFLICT")).mkString(", ")}); " +
            s"other evidence $support a merge; a CONFLICT is never merged (scope decision 7)",
          "one person with two ORCID iDs, or a wrong ORCID on one source record"
        )
      case (GoldLabel.Same, MatchOutcome.Rejected, _) =>
        if (initials.contains(0.0))
          n(
            "fn-rejected-initials-differ",
            "Rejected by score at or below the reject threshold; the first initials differ",
            "a name variant (nickname, second given name used first, or transliteration)"
          )
        else if (dblpSplit)
          n(
            "fn-rejected-dblp-split",
            "Rejected by score at or below the reject threshold; the dblp person keys differ",
            "dblp lists this person under two person keys (a homonym split in the source)"
          )
        else if (name < 0.7)
          n(
            "fn-rejected-name-variant",
            "Rejected by score at or below the reject threshold; low name similarity",
            "a name variant that the name features score as a mismatch"
          )
        else
          n(
            "fn-rejected-sparse-evidence",
            "Rejected by score at or below the reject threshold",
            "no shared coauthor and distant years or topics outweigh the name evidence"
          )
      case (GoldLabel.Same, MatchOutcome.Unresolved, _) =>
        if (reasons.contains("SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT"))
          n(
            "fn-unresolved-source-id-blocked",
            "UNRESOLVED: the score reached the accept threshold, but a source ID disagrees " +
              "(SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT)",
            "the source (dblp homonym numbers) splits this person, and the guard keeps the split"
          )
        else if (reasons.contains("LLM_BAND_ELIGIBLE"))
          n(
            "fn-unresolved-llm-band",
            "UNRESOLVED in the LLM band; the all-abstain fake adjudicator adds no evidence",
            if (shared > 0.0) "the evidence is positive but short of the accept threshold"
            else "no shared coauthor, so name and context evidence stays below the accept threshold"
          )
        else
          n(
            "fn-unresolved-below-band",
            "UNRESOLVED below the LLM band",
            if (dblpSplit) "different dblp person keys pull the score down"
            else "sparse positive evidence (no shared coauthor, different topics or venues)"
          )
      case _ => ErrorNote("not-an-error", s"Not an error ($facts).")
    }
  }
}
