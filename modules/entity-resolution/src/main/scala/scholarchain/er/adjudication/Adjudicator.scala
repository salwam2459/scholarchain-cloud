package scholarchain.er.adjudication

import scala.util.Try

import scholarchain.core.{
  MatchDecision,
  MatchDecisionId,
  MatchOutcome,
  SchemaVersions,
  Sha256,
  Wire
}
import scholarchain.core.config.EntityResolutionSettings
import scholarchain.core.resolution.{MatchCandidate, MatchCandidateKind}
import scholarchain.er.context.EntityContext
import scholarchain.er.policy.{Decided, DecisionEngine, ErPolicy, MatchPath, RunStamp, Thresholds}

/** A decided candidate offered to the adjudication stage. */
final case class AdjudicationItem(candidate: MatchCandidate, decided: Decided)

/** One pair in the band, with its selection rank. */
final case class BandEntry(candidateKey: String, score: Double, rank: String)

/**
 * The recorded selection of one run: the cap, every eligible pair with its rank, the selected ones,
 * the ones beyond the cap, and how many items were excluded for each reason.
 */
final case class Selection(
    version: String,
    cap: Int,
    selected: Vector[BandEntry],
    overCap: Vector[BandEntry],
    excluded: Vector[(String, Int)]
) {
  def eligible: Int = selected.size + overCap.size
}

/**
 * Band selection `er-adjudication-selection-v2` (v2 adds the given-name rule,
 * `GIVEN_NAME_BLOCKED`).
 *
 * An item is eligible only when all hold (otherwise it is excluded with the first failing reason):
 *
 *   1. it is a researcher pair: candidate kind and decided kind are `mention` (`WORK_CANDIDATE`);
 *   1. the decision names the candidate's two entities (`DECISION_CANDIDATE_MISMATCH`) and was made
 *      under the same policy version (`POLICY_VERSION_MISMATCH`);
 *   1. it was not adjudicated before: no model or prompt version (`ALREADY_ADJUDICATED`);
 *   1. the outcome is UNRESOLVED: ACCEPTED, REJECTED, and CONFLICT never go (`OUTCOME_<OUTCOME>`);
 *   1. it is on the probabilistic path (`NOT_PROBABILISTIC`);
 *   1. no source ID disagrees (`SOURCE_ID_BLOCKED`): the decision carries neither
 *      `SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT` nor any `SOURCE_ID_DISAGREES_*` code. The source-ID
 *      rule also applies to the LLM path: a source that separated the two people is never overruled
 *      by a model answer, so such a pair is never sent and stays UNRESOLVED with its base reason
 *      codes;
 *   1. the given names do not conflict (`GIVEN_NAME_BLOCKED`): the decision carries neither
 *      `GIVEN_NAME_CONFLICT_BLOCKS_ACCEPT` nor `GIVEN_NAMES_DIFFER` (er-rules-v2). A model answer
 *      never overrules the given-name guard either;
 *   1. its `er.score` exists and lies in [llmBandMin, llmBandMax], both inclusive (`NO_SCORE`,
 *      `OUTSIDE_BAND`).
 *
 * Eligible pairs are ordered by rank = hex SHA-256 of `er-adjudication-selection-v2|<candidate
 * key>`, then by candidate key; the first `maxAdjudicationsPerRun` are selected and the rest are
 * recorded as over the cap. The order depends only on the candidate keys, not on input order or
 * scores. A candidate key offered twice fails the run.
 */
object BandSelection {
  val Version = "er-adjudication-selection-v2"

  /** Reason code of the base guard: a score accept held because a source ID disagrees. */
  val SourceIdBlocksAccept = "SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT"

  /** Prefix of the reason codes that record a disagreeing source ID (dblp person, OpenAlex). */
  val SourceIdDisagreesPrefix = "SOURCE_ID_DISAGREES_"

  /** Reason codes of the given-name guard of the base decision (er-rules-v2). */
  val GivenNameCodes: Set[String] =
    Set(DecisionEngine.GivenNameBlocksAccept, DecisionEngine.GivenNamesDiffer)

  def rank(candidateKey: String): String = Sha256.hexOfUtf8(Version + "|" + candidateKey)

  def eligibility(item: AdjudicationItem, s: EntityResolutionSettings): Either[String, Double] = {
    val c = item.candidate
    val d = item.decided.decision
    if (c.kind != MatchCandidateKind.Mention || item.decided.kind != MatchCandidateKind.Mention)
      Left("WORK_CANDIDATE")
    else if (d.sourceId != c.entityA || d.targetId != c.entityB) Left("DECISION_CANDIDATE_MISMATCH")
    else if (d.policyVersion != s.policyVersion) Left("POLICY_VERSION_MISMATCH")
    else if (d.modelVersion.isDefined || d.promptVersion.isDefined) Left("ALREADY_ADJUDICATED")
    else if (d.decision != MatchOutcome.Unresolved) Left("OUTCOME_" + d.decision.wire)
    else if (item.decided.path != MatchPath.Probabilistic) Left("NOT_PROBABILISTIC")
    else if (
      d.reasonCodes.exists(r => r == SourceIdBlocksAccept || r.startsWith(SourceIdDisagreesPrefix))
    )
      Left("SOURCE_ID_BLOCKED")
    else if (d.reasonCodes.exists(GivenNameCodes.contains)) Left("GIVEN_NAME_BLOCKED")
    else
      d.features.get("er.score") match {
        case None                                   => Left("NO_SCORE")
        case Some(x) if !Thresholds.inLlmBand(x, s) => Left("OUTSIDE_BAND")
        case Some(x)                                => Right(x)
      }
  }

  def select(
      items: Vector[AdjudicationItem],
      s: EntityResolutionSettings
  ): Either[Vector[String], Selection] = {
    val keys = items.map(_.candidate.candidateKey)
    val dup = keys.diff(keys.distinct).distinct
    if (s.maxAdjudicationsPerRun < 1) Left(Vector("max-adjudications-per-run must be >= 1"))
    else if (dup.nonEmpty) Left(dup.map(k => s"candidate $k offered more than once"))
    else {
      val checked = items.map(i => i -> eligibility(i, s))
      val band = checked
        .collect { case (i, Right(score)) =>
          val k = i.candidate.candidateKey
          BandEntry(k, score, rank(k))
        }
        .sortBy(e => (e.rank, e.candidateKey))
      val excluded = checked
        .collect { case (_, Left(r)) => r }
        .groupBy(identity)
        .map { case (r, v) => r -> v.size }
        .toVector
        .sortBy(_._1)
      val (sel, over) = band.splitAt(s.maxAdjudicationsPerRun)
      Right(Selection(Version, s.maxAdjudicationsPerRun, sel, over, excluded))
    }
  }
}

/** The audit record of one adjudicated pair (everything needed to replay it). */
final case class AdjudicationRecord(
    candidateKey: String,
    inputHash: String,
    cacheKey: String,
    promptVersion: String,
    promptTemplateHash: String,
    declaredModelVersion: String,
    respondedModelVersion: Option[String],
    cacheHit: Boolean,
    clientCalled: Boolean,
    responseText: Option[String],
    verdict: Option[LlmVerdict],
    invalidCodes: Vector[String],
    decision: MatchDecision
)

/** The result of one adjudication stage: the selection and one record per selected pair. */
final case class AdjudicationRun(selection: Selection, records: Vector[AdjudicationRecord]) {
  def decisions: Vector[MatchDecision] = records.map(_.decision)
}

/**
 * LLM adjudication of the bounded unresolved band (`er-adjudication-v1`).
 *
 * For each pair chosen by [[BandSelection]], in selection order: build the request, render the
 * prompt, look up the cache, call the client on a miss, validate the response strictly, and map it
 * to a new core MatchDecision on the `llm-adjudicated` path. Source records (candidates, works,
 * mentions, profiles) are only read. The base decision is not changed; the result is a new
 * `match-decision-v2` record that supersedes it. Its ID is core's `MatchDecisionId.adjudicated`
 * (pair, policy version, run ID, model version, prompt version), so it never shares an ID with its
 * base decision; the base is found by `(sourceId, targetId)` or by recomputing `MatchDecisionId.of`
 * from the same fields. Every base decision must come from the adjudication run itself (`base.runId ==
 * stamp.runId`); otherwise the run is refused with [[Adjudicator.BaseRunIdMismatch]] before any
 * model call.
 *
 * Outcome rule (no threshold beyond core's accept and reject thresholds):
 *
 *   - The model's `confidence` c is its confidence in its own outcome. The match confidence is m =
 *     c for `accept` and m = 1 - c for `reject`.
 *   - `accept` gives ACCEPTED when m >= acceptThreshold, otherwise UNRESOLVED.
 *   - `reject` gives REJECTED when m <= rejectThreshold, otherwise UNRESOLVED.
 *   - `abstain`, an invalid response, a model-version mismatch, or a failed call give UNRESOLVED.
 *   - The decision confidence is m for ACCEPTED and REJECTED, and the base probabilistic score for
 *     UNRESOLVED. An answer never moves a pair against its own outcome.
 */
object Adjudicator {
  val Producer = "entity-resolution.adjudicate"

  val ModelVersionMismatch = "LLM_MODEL_VERSION_MISMATCH"
  val CallFailed = "LLM_CALL_FAILED"

  /**
   * Error code of a refused run: a base decision was made in another run than the adjudication run.
   * The adjudicated decision takes the run ID of the stamp, and core's decision IDs and the storage
   * supersedes rule hold only within one run, so mixing runs is refused before any selection or
   * model call, and no decision is emitted.
   */
  val BaseRunIdMismatch = "BASE_DECISION_RUN_ID_MISMATCH"

  /** Every base decision must carry the run ID of the adjudication stamp. */
  def sameRun(items: Vector[AdjudicationItem], stamp: RunStamp): Either[Vector[String], Unit] = {
    val foreign = items.filter(_.decided.decision.runId != stamp.runId)
    if (foreign.isEmpty) Right(())
    else
      Left(foreign.map { i =>
        val d = i.decided.decision
        s"$BaseRunIdMismatch: base decision ${d.decisionId} of candidate " +
          s"${i.candidate.candidateKey} is from run ${d.runId}, the adjudication run is ${stamp.runId}"
      })
  }

  def run(
      items: Vector[AdjudicationItem],
      ctx: EntityContext,
      policy: ErPolicy,
      config: AdjudicationConfig,
      prompt: AdjudicationPrompt,
      client: LlmClient,
      cache: AdjudicationCache,
      stamp: RunStamp
  ): Either[Vector[String], AdjudicationRun] =
    for {
      _ <-
        if (config.policyVersion != policy.policyVersion)
          Left(Vector("adjudication config is for another policy version"))
        else if (prompt.promptVersion != config.promptVersion)
          Left(Vector("prompt template version differs from the configured prompt version"))
        else Right(())
      _ <- sameRun(items, stamp)
      selection <- BandSelection.select(items, policy.settings)
      byKey = items.map(i => i.candidate.candidateKey -> i).toMap
      builder = new AdjudicationRequestBuilder(ctx, config)
      records <- selection.selected.foldLeft[Either[Vector[String], Vector[AdjudicationRecord]]](
        Right(Vector.empty)
      ) { (acc, e) =>
        acc.flatMap(done =>
          one(byKey(e.candidateKey), builder, policy, config, prompt, client, cache, stamp)
            .map(done :+ _)
        )
      }
    } yield AdjudicationRun(selection, records)

  private def one(
      item: AdjudicationItem,
      builder: AdjudicationRequestBuilder,
      policy: ErPolicy,
      config: AdjudicationConfig,
      prompt: AdjudicationPrompt,
      client: LlmClient,
      cache: AdjudicationCache,
      stamp: RunStamp
  ): Either[Vector[String], AdjudicationRecord] = {
    val base = item.decided.decision
    val request = builder.build(item.candidate, base)
    val declared = client.modelVersion
    AdjudicationCache
      .key(request.inputHash, config.promptVersion, declared, policy.provenanceVersion)
      .left
      .map(Vector(_))
      .flatMap(key => complete(request, key, base, policy, config, prompt, client, cache, stamp))
  }

  private def complete(
      request: AdjudicationRequest,
      key: String,
      base: MatchDecision,
      policy: ErPolicy,
      config: AdjudicationConfig,
      prompt: AdjudicationPrompt,
      client: LlmClient,
      cache: AdjudicationCache,
      stamp: RunStamp
  ): Either[Vector[String], AdjudicationRecord] = {
    val declared = client.modelVersion
    val cached = cache.get(key).filter(_.modelVersion == declared)
    val called = cached.isEmpty
    val response: Either[String, LlmResponse] = cached match {
      case Some(h) => Right(LlmResponse(h.responseText, h.modelVersion))
      case None =>
        val meta = LlmRequestMetadata(
          key,
          request.inputHash,
          request.candidateKey,
          config.promptVersion,
          AdjudicationResponse.SchemaVersion,
          policy.provenanceVersion,
          stamp.runId,
          config.maxResponseChars
        )
        Try(client.complete(LlmRequest(prompt.render(request), meta))).toEither.left
          .map(e => e.getClass.getSimpleName)
          .flatMap(identity)
    }
    val parsed: Either[Vector[String], LlmVerdict] = response match {
      case Left(_)                                => Left(Vector(CallFailed))
      case Right(r) if r.modelVersion != declared => Left(Vector(ModelVersionMismatch))
      case Right(r) => AdjudicationResponse.parse(r.text, request, config)
    }
    (response, parsed) match {
      case (Right(r), Right(_)) if called => cache.put(key, CachedAdjudication(r.text, declared))
      case _                              => ()
    }
    decide(base, parsed, policy, config, declared, stamp).map(decision =>
      AdjudicationRecord(
        request.candidateKey,
        request.inputHash,
        key,
        config.promptVersion,
        prompt.templateHash,
        declared,
        response.toOption.map(_.modelVersion),
        !called,
        called,
        response.toOption.map(_.text),
        parsed.toOption,
        parsed.left.toOption.getOrElse(Vector.empty),
        decision
      )
    )
  }

  private def decide(
      base: MatchDecision,
      parsed: Either[Vector[String], LlmVerdict],
      policy: ErPolicy,
      config: AdjudicationConfig,
      modelVersion: String,
      stamp: RunStamp
  ): Either[Vector[String], MatchDecision] = {
    val s = policy.settings
    val baseScore = base.features.getOrElse("er.score", base.confidence)
    val (outcome, confidence, rules, reasons, extra) = parsed match {
      case Left(codes) =>
        (
          MatchOutcome.Unresolved,
          baseScore,
          Vector("llm-adjudication.response.invalid"),
          "LLM_RESPONSE_INVALID" +: codes,
          Map.empty[String, Double]
        )
      case Right(v) =>
        val common = v.reasonCodes.map("LLM_REASON_" + _) ++
          v.citedFields.map("LLM_CITED_FIELD:" + _)
        val features = Map("llm.confidence" -> v.confidence)
        v.outcome match {
          case LlmOutcome.Abstain =>
            (
              MatchOutcome.Unresolved,
              baseScore,
              Vector("llm-adjudication.response.abstain"),
              "LLM_ABSTAIN" +: common,
              features
            )
          case LlmOutcome.Accept =>
            val m = v.confidence
            val ok = m >= s.acceptThreshold
            (
              if (ok) MatchOutcome.Accepted else MatchOutcome.Unresolved,
              if (ok) m else baseScore,
              Vector(
                "llm-adjudication.response.accept",
                if (ok) "llm-adjudication.threshold.accept"
                else "llm-adjudication.threshold.insufficient"
              ),
              Vector(
                "LLM_ACCEPT",
                if (ok) "LLM_CONFIDENCE_AT_OR_ABOVE_ACCEPT" else "LLM_CONFIDENCE_INSUFFICIENT"
              ) ++ common,
              features + ("llm.matchConfidence" -> m)
            )
          case LlmOutcome.Reject =>
            val m = 1.0 - v.confidence
            val ok = m <= s.rejectThreshold
            (
              if (ok) MatchOutcome.Rejected else MatchOutcome.Unresolved,
              if (ok) m else baseScore,
              Vector(
                "llm-adjudication.response.reject",
                if (ok) "llm-adjudication.threshold.reject"
                else "llm-adjudication.threshold.insufficient"
              ),
              Vector(
                "LLM_REJECT",
                if (ok) "LLM_CONFIDENCE_AT_OR_BELOW_REJECT" else "LLM_CONFIDENCE_INSUFFICIENT"
              ) ++ common,
              features + ("llm.matchConfidence" -> m)
            )
        }
    }
    for {
      id <- MatchDecisionId
        .adjudicated(
          base.sourceId,
          base.targetId,
          policy.policyVersion,
          stamp.runId,
          modelVersion,
          config.promptVersion
        )
        .left
        .map(Vector(_))
      d = base.copy(
        schemaVersion = SchemaVersions.MatchDecision.current,
        decisionId = id,
        features = base.features ++ extra,
        rulesFired = (base.rulesFired :+ MatchPath.LlmAdjudicatedRule) ++ rules,
        decision = outcome,
        confidence = confidence,
        reasonCodes = (base.reasonCodes :+ "LLM_ADJUDICATED") ++ reasons,
        modelVersion = Some(modelVersion),
        promptVersion = Some(config.promptVersion),
        decidedAt = stamp.decidedAt,
        runId = stamp.runId,
        provenance = base.provenance.copy(
          runId = stamp.runId,
          producer = Producer,
          policyVersion = Some(policy.provenanceVersion + "+" + config.adjudicationVersion)
        )
      )
      valid <- Wire.validate(d).left.map(_.map(e => s"${e.path}: ${e.code} ${e.message}"))
    } yield valid
  }
}
