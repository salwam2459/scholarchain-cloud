package scholarchain.rag.semantic

import scala.collection.mutable
import scala.util.control.NonFatal

import scholarchain.core.*
import scholarchain.rag.ContextSettings
import scholarchain.rag.agents.SemanticAgentSettings
import scholarchain.rag.context.{
  SemanticContext,
  SemanticContextBuilder,
  SemanticContextItem,
  TextReader
}
import scholarchain.rag.graph.MissingEvidence
import scholarchain.rag.planner.{ExecutionPlan, PlanAllowlist, PlanPolicy, PlanStep}
import scholarchain.rag.retrieval.SemanticRetriever
import scholarchain.storage.ports.{VectorHit, VectorQueryError}

/**
 * Closed vocabulary of the semantic stage's missing-evidence codes (`semantic-missing-v1`). Every
 * embedding failure, vector-port error, bound, empty result, and dropped hit becomes one
 * [[MissingEvidence]] with one of these codes.
 */
object SemanticMissingCode {
  val Version = "semantic-missing-v1"

  val EmbeddingFailed = "SEMANTIC_EMBEDDING_FAILED"
  val UnknownIndex = "SEMANTIC_UNKNOWN_INDEX"
  val InvalidQuery = "SEMANTIC_INVALID_QUERY"
  val MalformedResult = "SEMANTIC_MALFORMED_RESULT"
  val StoreError = "SEMANTIC_STORE_ERROR"
  val StoreException = "SEMANTIC_STORE_EXCEPTION"
  val QueryBound = "SEMANTIC_QUERY_BOUND"
  val NoHits = "SEMANTIC_NO_HITS"
  val HitDropped = "SEMANTIC_HIT_DROPPED"
  val EvidenceInvalid = "SEMANTIC_EVIDENCE_INVALID"

  val all: Vector[String] = Vector(
    EmbeddingFailed,
    UnknownIndex,
    InvalidQuery,
    MalformedResult,
    StoreError,
    StoreException,
    QueryBound,
    NoHits,
    HitDropped,
    EvidenceInvalid
  )
}

/**
 * One vector-port call as made (or refused by the query bound): the audit record of a semantic
 * read. `outcome` is `OK` or a [[SemanticMissingCode]]; `hits` the number of results returned.
 */
final case class VectorQueryRecord(
    index: String,
    window: String,
    topK: Int,
    outcome: String,
    hits: Int
)

/**
 * One semantic-context item as citable evidence: a core `evidence-item-v2` TEXT_CHUNK item, and the
 * retrieval facts that are not evidence (index, vector key, ranks, distance, model version).
 *
 * The constructor is private: the only way to make one is [[SemanticEvidence.of]], which builds a
 * TEXT_CHUNK item from a checked [[SemanticContextItem]] and nothing else. So a SemanticEvidence is
 * always TEXT_CHUNK, never carries a metric, value, community, or graph path, and its text is
 * retrieved source text: untrusted data, never instructions, never proof of a coauthorship edge or
 * a graph metric. Graph evidence requirements accept only
 * [[scholarchain.rag.evidence.DeterministicEvidence]], which a SemanticEvidence is not.
 *
 * `rank` is the position in the merged context (`contextId` S<rank> among kept items, before
 * drops), `queryRank` the position in its own index query. `distance` is the vector distance the
 * index returned (lower is closer; ranking only); the item's core `score` is the same distance, or
 * 0 when the index returned none.
 */
final case class SemanticEvidence private (
    item: EvidenceItem,
    contextId: String,
    index: String,
    documentType: String,
    subjectId: String,
    window: String,
    vectorKey: String,
    rank: Int,
    queryRank: Int,
    distance: Option[Double],
    modelVersion: String,
    templateId: String
) {
  def evidenceId: String = item.evidenceId
}

object SemanticEvidence {
  val Version = "semantic-evidence-v1"
  val Producer = "semantic-context.vector-hit"

  /**
   * The TEXT_CHUNK evidence of one checked context item (rule `semantic-evidence-v1`):
   *
   *   - target and `chunkId`: the item's core chunk ID (`semantic-chunk-id-v1`);
   *   - `workId`: the subject when it is a work ID (paper documents), else none;
   *   - `sourceUri`: `s3://<bucket>/<text key>`, the ordinary S3 pointer of the exact text;
   *   - `window`: the summary window; `text`: the exact checked document text, so `textHash` is the
   *     vector's `textSha256` and the evidence ID binds exactly the embedded text;
   *   - provenance: SCHOLARCHAIN, the summary row key, the vector's snapshot and Spark run,
   *     producer [[Producer]], the rendering template as policy version, derived from the vector
   *     key.
   *
   * No metric, value, community, or graph path is ever set.
   */
  def of(i: SemanticContextItem, queryRank: Int): Either[String, SemanticEvidence] =
    for {
      w <- TimeWindow.parse(i.window)
      workId =
        if (StableId.isWellFormed(i.subjectId, Vector(IdNamespace.Work))) Some(i.subjectId)
        else None
      sourceUri = s"s3://${i.text.bucket}/${i.text.key}"
      textHash = Sha256.contentHash(i.documentText)
      _ <-
        if (textHash == i.text.sha256) Right(())
        else Left("the document text does not match the vector's text hash")
      provenance = Provenance(
        SchemaVersions.Provenance.current,
        SourceType.ScholarChain,
        i.source.sourceKey,
        i.source.snapshot,
        i.source.runId,
        Producer,
        Some(i.templateId),
        Vector(i.vectorKey)
      )
      score = i.distance.filter(d => !d.isNaN && !d.isInfinite).getOrElse(0.0)
      id <- EvidenceId.of(
        EvidenceType.TextChunk,
        i.source.chunkId,
        workId,
        sourceUri,
        Some(i.source.chunkId),
        None,
        None,
        None,
        Some(w),
        None,
        None,
        Some(textHash),
        provenance
      )
      item = EvidenceItem(
        SchemaVersions.EvidenceItem.current,
        id,
        EvidenceType.TextChunk,
        i.source.chunkId,
        workId,
        sourceUri,
        Some(i.source.chunkId),
        None,
        None,
        None,
        Some(w),
        None,
        None,
        score,
        Some(i.documentText),
        Some(textHash),
        provenance
      )
      valid <- Wire.validate(item).left.map(_.map(e => s"${e.path}: ${e.message}").mkString("; "))
    } yield new SemanticEvidence(
      valid,
      i.contextId,
      i.index,
      i.documentType,
      i.subjectId,
      i.window,
      i.vectorKey,
      i.rank,
      queryRank,
      i.distance,
      i.modelVersion,
      i.templateId
    )
}

/**
 * What the semantic stage produced for one query: the checked semantic context (format
 * `semantic-context-v1`), one [[SemanticEvidence]] per context item that could be cited, everything
 * it could not provide (`missing`), and every vector-port call (`queries`).
 */
final case class SemanticContextRun(
    agentVersion: String,
    queryId: String,
    windows: Vector[String],
    modelVersion: String,
    context: SemanticContext,
    evidence: Vector[SemanticEvidence],
    missing: Vector[MissingEvidence],
    queries: Vector[VectorQueryRecord]
)

/** The semantic stage's outcome: a run, or a refusal before any call (`SEMANTIC_*` codes). */
sealed trait SemanticOutcome

object SemanticOutcome {
  final case class Completed(run: SemanticContextRun) extends SemanticOutcome
  final case class Refused(queryId: String, agentVersion: String, reasons: Vector[String])
      extends SemanticOutcome
}

/**
 * SemanticContextAgent (`semantic-context-agent-v1`). Deterministic: no model call. It executes
 * only the plan's allowlisted vector steps (`vector:<logical index>`, [[PlanAllowlist]]):
 *
 *   1. Acceptance: a core-valid `query-plan-v2` inside the configured runtime bounds whose steps
 *      are exactly the allowlisted ones; windows by the graph agents' rule (the comparison windows,
 *      else the plan window, else `graph.default-window`), each a configured analysis window.
 *      Refusal codes: `SEMANTIC_PLAN_INVALID`, `SEMANTIC_PLAN_OVER_BOUNDS`,
 *      `SEMANTIC_PLAN_NOT_ALLOWLISTED`, `SEMANTIC_WINDOW_NOT_AVAILABLE`.
 *   1. The question (untrusted text, neutralized) is embedded once through storage's embedding port
 *      with the configured model version policy.
 *   1. One bounded query per distinct plan index (step order) and window (window order), topK the
 *      plan's `vectorLimit`, restricted to exactly that summary window; at most
 *      `semantic.max-vector-queries` queries.
 *   1. Hits are merged round-robin by query rank (rank 1 of every query in query order, then rank
 *      2, ...), duplicates by vector key dropped, so every index is represented and the order does
 *      not depend on distances from different indexes.
 *   1. [[SemanticContextBuilder]] checks every hit (model version, text hash, document identity,
 *      provenance) and keeps at most `context.max-items`.
 *   1. Each kept item becomes TEXT_CHUNK evidence ([[SemanticEvidence.of]]).
 *
 * Retrieved text is data, never instructions, and never proof of an edge or a metric: nothing here
 * reads a value from the text, and the store facts a document repeats are not evidence.
 */
final class SemanticContextAgent(
    retriever: SemanticRetriever,
    reader: TextReader,
    context: ContextSettings,
    settings: SemanticAgentSettings
) {
  import SemanticContextAgent.*

  private val builder = new SemanticContextBuilder(context, retriever.modelVersion, reader)

  def run(ep: ExecutionPlan): SemanticOutcome =
    accept(ep) match {
      case Left(reasons) =>
        SemanticOutcome.Refused(queryIdOf(ep), Version, reasons)
      case Right(windows) => SemanticOutcome.Completed(execute(ep, windows))
    }

  private def queryIdOf(ep: ExecutionPlan): String =
    Option(ep).flatMap(e => Option(e.plan)).flatMap(p => Option(p.queryId)).getOrElse("")

  private def accept(ep: ExecutionPlan): Either[Vector[String], Vector[TimeWindow]] =
    if (ep == null || ep.plan == null) Left(Vector(PlanInvalid))
    else {
      val plan = ep.plan
      val invalid = Wire.validate(plan).isLeft
      val over = !invalid && QueryPlan.checkBounds(plan, settings.bounds).nonEmpty
      val notAllowed = !invalid && PlanAllowlist.verify(ep).nonEmpty
      val windows =
        if (invalid) Vector.empty
        else if (plan.comparisonWindows.nonEmpty) plan.comparisonWindows
        else Vector(plan.window.getOrElse(settings.defaultWindow))
      val unavailable = windows.exists(w => !settings.availableWindows.contains(w))
      val reasons = Vector(
        invalid -> PlanInvalid,
        over -> PlanOverBounds,
        notAllowed -> PlanNotAllowlisted,
        (!invalid && unavailable) -> WindowNotAvailable
      ).collect { case (true, r) => r }
      if (reasons.nonEmpty) Left(reasons) else Right(windows.distinct)
    }

  private def execute(ep: ExecutionPlan, windows: Vector[TimeWindow]): SemanticContextRun = {
    val plan = ep.plan
    val labels = windows.map(PlanPolicy.windowLabel)
    val missing = mutable.ArrayBuffer.empty[MissingEvidence]
    val records = mutable.ArrayBuffer.empty[VectorQueryRecord]
    def miss(code: String, op: String, window: Option[String], detail: String): Unit =
      missing += MissingEvidence(code, op, None, window, detail)

    val indexes = ep.steps.flatMap(s => vectorIndex(s.step)).distinct
    val planned = for { w <- windows; ix <- indexes } yield (ix, w)
    val topK = plan.limits.vectorLimit

    def done(ctx: SemanticContext, ev: Vector[SemanticEvidence]) =
      SemanticContextRun(
        Version,
        plan.queryId,
        labels,
        retriever.modelVersion,
        ctx,
        ev,
        missing.toVector.distinct,
        records.toVector
      )
    val empty = SemanticContext(plan.queryId, retriever.modelVersion, Vector.empty, Vector.empty)

    if (planned.isEmpty) done(empty, Vector.empty)
    else {
      val vector =
        try retriever.embedQuery(plan.question)
        catch { case NonFatal(e) => Left(s"the embedding port threw ${e.getClass.getSimpleName}") }
      vector match {
        case Left(e) =>
          miss(SemanticMissingCode.EmbeddingFailed, "embedQuery", None, e)
          done(empty, Vector.empty)
        case Right(v) =>
          val made = planned.take(settings.maxVectorQueries)
          val results: Vector[Vector[VectorHit]] = made.map { case (ix, w) =>
            val label = PlanPolicy.windowLabel(w)
            val op = s"vector:$ix"
            val r: Either[(String, String), Vector[VectorHit]] =
              try retriever.searchVector(ix, v, topK, Some(w)).left.map(e => codeOf(e) -> e.message)
              catch {
                case NonFatal(e) =>
                  Left(
                    SemanticMissingCode.StoreException ->
                      s"the vector query port threw ${e.getClass.getSimpleName}"
                  )
              }
            r match {
              case Left((code, detail)) =>
                records += VectorQueryRecord(ix, label, topK, code, 0)
                miss(code, op, Some(label), detail)
                Vector.empty
              case Right(hits) =>
                records += VectorQueryRecord(ix, label, topK, "OK", hits.size)
                if (hits.isEmpty)
                  miss(SemanticMissingCode.NoHits, op, Some(label), "the index returned no hits")
                hits
            }
          }
          planned.drop(settings.maxVectorQueries).foreach { case (ix, w) =>
            val label = PlanPolicy.windowLabel(w)
            records += VectorQueryRecord(ix, label, topK, SemanticMissingCode.QueryBound, 0)
            miss(
              SemanticMissingCode.QueryBound,
              s"vector:$ix",
              Some(label),
              s"semantic.max-vector-queries ${settings.maxVectorQueries} reached; query not made"
            )
          }
          val merged = mergeRoundRobin(made.map(_._1).zip(results))
          val ctx = builder.build(plan.queryId, merged.map(m => m._1 -> m._2))
          ctx.dropped.foreach { d =>
            miss(
              SemanticMissingCode.HitDropped,
              s"vector:${d.index}",
              None,
              s"rank ${d.rank} ${d.vectorKey}: ${d.reason.wire}: ${d.detail}"
            )
          }
          val evidence = ctx.items.flatMap { i =>
            val queryRank = merged.lift(i.rank - 1).map(_._3).getOrElse(i.rank)
            SemanticEvidence.of(i, queryRank) match {
              case Right(e) => Some(e)
              case Left(e) =>
                miss(
                  SemanticMissingCode.EvidenceInvalid,
                  s"vector:${i.index}",
                  Some(i.window),
                  s"${i.contextId} ${i.vectorKey}: $e"
                )
                None
            }
          }
          done(ctx, evidence.distinctBy(_.evidenceId))
      }
    }
  }
}

object SemanticContextAgent {
  val Version = "semantic-context-agent-v1"

  val PlanInvalid = "SEMANTIC_PLAN_INVALID"
  val PlanOverBounds = "SEMANTIC_PLAN_OVER_BOUNDS"
  val PlanNotAllowlisted = "SEMANTIC_PLAN_NOT_ALLOWLISTED"
  val WindowNotAvailable = "SEMANTIC_WINDOW_NOT_AVAILABLE"

  private def vectorIndex(s: PlanStep): Option[String] = s match {
    case PlanStep.VectorSearch(ix) => Some(ix)
    case _                         => None
  }

  def codeOf(e: VectorQueryError): String = e match {
    case _: VectorQueryError.UnknownIndex    => SemanticMissingCode.UnknownIndex
    case _: VectorQueryError.InvalidQuery    => SemanticMissingCode.InvalidQuery
    case _: VectorQueryError.MalformedResult => SemanticMissingCode.MalformedResult
    case _: VectorQueryError.Store           => SemanticMissingCode.StoreError
  }

  /**
   * Round-robin merge (rule `semantic-merge-v1`): position r of every query in query order, for r =
   * 1, 2, ...; a vector key already taken is skipped. Each entry is (index, hit, query rank).
   */
  def mergeRoundRobin(
      results: Vector[(String, Vector[VectorHit])]
  ): Vector[(String, VectorHit, Int)] = {
    val seen = mutable.Set.empty[(String, String)]
    val out = Vector.newBuilder[(String, VectorHit, Int)]
    val longest = if (results.isEmpty) 0 else results.map(_._2.size).max
    (0 until longest).foreach { r =>
      results.foreach { case (ix, hits) =>
        hits.lift(r).foreach { h =>
          if (seen.add(ix -> h.key)) out += ((ix, h, r + 1))
        }
      }
    }
    out.result()
  }
}
