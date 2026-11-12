package scholarchain.rag.retrieval

import java.nio.charset.StandardCharsets

import scala.util.Try

import scholarchain.core.TimeWindow
import scholarchain.core.config.VectorIndexNames
import scholarchain.rag.render.DocumentTypes
import scholarchain.storage.ports.VectorHit

/**
 * How a smoke case is judged.
 *
 *   - `EXACT_TOP_1` (local runs, deterministic embedder): the expected subject is the rank-1 hit,
 *     and strictly closer than the rank-2 hit when there is one, so the pass cannot depend on a
 *     tie-break. Exact and reproducible.
 *   - `IN_TOP_K` (live runs, Titan over the real indexes): the expected subject is among the first
 *     `k` hits. Tolerant, because a semantic model's exact ranks are not a contract.
 */
sealed abstract class SmokeAssertion(val wire: String)

object SmokeAssertion {
  case object ExactTop1 extends SmokeAssertion("EXACT_TOP_1")
  case object InTopK extends SmokeAssertion("IN_TOP_K")
  val values: Vector[SmokeAssertion] = Vector(ExactTop1, InTopK)
  def fromWire(s: String): Option[SmokeAssertion] = values.find(_.wire == s)
}

sealed abstract class SmokeMode(val wire: String)

object SmokeMode {
  case object Local extends SmokeMode("local")
  case object Live extends SmokeMode("live")
}

final case class SmokeCase(
    id: String,
    index: String,
    window: TimeWindow,
    query: String,
    expectedDocumentType: String,
    expectedSubjectId: String,
    localAssertion: SmokeAssertion,
    liveAssertion: SmokeAssertion,
    k: Int,
    liveEnabled: Boolean,
    liveReason: Option[String]
)

final case class SmokeSuite(
    schemaVersion: String,
    runId: String,
    snapshot: String,
    cases: Vector[SmokeCase]
)

sealed abstract class SmokeStatus(val wire: String)

object SmokeStatus {
  case object Passed extends SmokeStatus("PASSED")
  case object Failed extends SmokeStatus("FAILED")
  case object Skipped extends SmokeStatus("SKIPPED")
}

/** One judged case: the observed rank of the expected subject and the ranked subjects seen. */
final case class SmokeOutcome(
    caseId: String,
    mode: SmokeMode,
    assertion: SmokeAssertion,
    status: SmokeStatus,
    observedRank: Option[Int],
    ranked: Vector[(String, Option[Double])],
    detail: String
)

/** The versioned smoke cases (`retrieval-smoke-cases-v1`), a classpath resource of this module. */
object RetrievalSmokeCases {
  val SchemaVersion = "retrieval-smoke-cases-v1"
  val Resource = "scholarchain/rag/retrieval-smoke-cases-v1.json"

  def load(): Either[Vector[String], SmokeSuite] =
    Option(getClass.getClassLoader.getResourceAsStream(Resource)) match {
      case None => Left(Vector(s"resource $Resource is missing"))
      case Some(in) =>
        val text =
          try new String(in.readAllBytes(), StandardCharsets.UTF_8)
          finally in.close()
        parse(text)
    }

  def parse(text: String): Either[Vector[String], SmokeSuite] =
    Try(ujson.read(text)).toEither.left.map(e => Vector(s"not JSON: ${e.getMessage}")).flatMap {
      json =>
        val errors = Vector.newBuilder[String]
        def str(v: ujson.Value, k: String, at: String): String =
          v.objOpt.flatMap(_.get(k)).flatMap(_.strOpt).filter(_.trim.nonEmpty) match {
            case Some(s) => s
            case None    => errors += s"$at.$k: missing or not a non-empty string"; ""
          }
        val version = str(json, "schemaVersion", "$")
        if (version.nonEmpty && version != SchemaVersion)
          errors += s"$$.schemaVersion: '$version', expected $SchemaVersion"
        val source = json.objOpt.flatMap(_.get("source")).getOrElse(ujson.Obj())
        val runId = str(source, "runId", "$.source")
        val snapshot = str(source, "snapshot", "$.source")
        val raw = json.objOpt.flatMap(_.get("cases")).flatMap(_.arrOpt).map(_.toVector)
        if (raw.forall(_.isEmpty)) errors += "$.cases: missing or empty"
        val cases = raw.getOrElse(Vector.empty).zipWithIndex.flatMap { case (c, i) =>
          val at = s"$$.cases[$i]"
          val id = str(c, "id", at)
          val index = str(c, "index", at)
          if (index.nonEmpty && !VectorIndexNames.LogicalNames.contains(index))
            errors += s"$at.index: '$index' is not a required index"
          val window = TimeWindow.parse(str(c, "window", at)) match {
            case Left(e)  => errors += s"$at.window: $e"; None
            case Right(w) => Some(w)
          }
          val query = str(c, "query", at)
          val expected = c.objOpt.flatMap(_.get("expected")).getOrElse(ujson.Obj())
          val docType = str(expected, "documentType", s"$at.expected")
          if (docType.nonEmpty && !DocumentTypes.indexOf.get(docType).contains(index))
            errors += s"$at.expected.documentType: '$docType' does not belong to $index"
          val subject = str(expected, "subjectId", s"$at.expected")
          def assertion(section: String): Option[SmokeAssertion] = {
            val s = c.objOpt.flatMap(_.get(section)).getOrElse(ujson.Obj())
            val a = str(s, "assertion", s"$at.$section")
            val found = SmokeAssertion.fromWire(a)
            if (a.nonEmpty && found.isEmpty) errors += s"$at.$section.assertion: unknown '$a'"
            found
          }
          val local = assertion("local")
          val live = assertion("live")
          val liveObj = c.objOpt.flatMap(_.get("live")).flatMap(_.objOpt)
          val k = liveObj.flatMap(_.get("k")).flatMap(_.numOpt).map(_.toInt).getOrElse(0)
          if (k < 1) errors += s"$at.live.k: must be an integer >= 1"
          val enabled = liveObj.flatMap(_.get("enabled")).flatMap(_.boolOpt)
          if (enabled.isEmpty) errors += s"$at.live.enabled: missing or not a boolean"
          val reason = liveObj.flatMap(_.get("reason")).flatMap(_.strOpt)
          if (enabled.contains(false) && reason.forall(_.trim.isEmpty))
            errors += s"$at.live.reason: a disabled live case must say why"
          for { w <- window; l <- local; v <- live } yield SmokeCase(
            id,
            index,
            w,
            query,
            docType,
            subject,
            l,
            v,
            k,
            enabled.getOrElse(false),
            reason
          )
        }
        val ids =
          raw.getOrElse(Vector.empty).flatMap(_.objOpt.flatMap(_.get("id")).flatMap(_.strOpt))
        val dup = ids.groupBy(identity).collect { case (id, xs) if xs.size > 1 => id }
        dup.toVector.sorted.foreach(id => errors += s"$$.cases: duplicate id '$id'")
        val all = errors.result()
        if (all.nonEmpty) Left(all) else Right(SmokeSuite(version, runId, snapshot, cases))
    }
}

/**
 * Runs smoke cases through a [[SemanticRetriever]]. Local mode judges each case by its local
 * assertion; live mode by its live assertion, and skips cases whose live run is disabled (with
 * their recorded reason). Every case queries `k` hits from its index, restricted to its window.
 */
final class RetrievalSmokeHarness(retriever: SemanticRetriever) {

  def run(suite: SmokeSuite, mode: SmokeMode): Vector[SmokeOutcome] = suite.cases.map(run(_, mode))

  def run(c: SmokeCase, mode: SmokeMode): SmokeOutcome = {
    val assertion = if (mode == SmokeMode.Local) c.localAssertion else c.liveAssertion
    def outcome(status: SmokeStatus, rank: Option[Int], hits: Vector[VectorHit], detail: String) =
      SmokeOutcome(
        c.id,
        mode,
        assertion,
        status,
        rank,
        hits.map(h => h.subjectId -> h.distance),
        detail
      )
    if (mode == SmokeMode.Live && !c.liveEnabled)
      outcome(SmokeStatus.Skipped, None, Vector.empty, c.liveReason.getOrElse("disabled"))
    else
      retriever.search(c.index, c.query, c.k, Some(c.window)) match {
        case Left(e) => outcome(SmokeStatus.Failed, None, Vector.empty, s"query failed: $e")
        case Right(hits) =>
          val rank = hits.indexWhere(h =>
            h.subjectId == c.expectedSubjectId && h.documentType == c.expectedDocumentType
          ) match {
            case -1 => None
            case i  => Some(i + 1)
          }
          assertion match {
            case SmokeAssertion.ExactTop1 =>
              val strict = hits
                .lift(1)
                .forall(second =>
                  (hits.head.distance, second.distance) match {
                    case (Some(a), Some(b)) => a < b
                    case _                  => false
                  }
                )
              if (rank.contains(1) && strict)
                outcome(
                  SmokeStatus.Passed,
                  rank,
                  hits,
                  "expected subject is rank 1, strictly ahead"
                )
              else if (rank.contains(1))
                outcome(SmokeStatus.Failed, rank, hits, "expected subject is rank 1 only by a tie")
              else outcome(SmokeStatus.Failed, rank, hits, s"expected subject rank is $rank, not 1")
            case SmokeAssertion.InTopK =>
              if (rank.exists(_ <= c.k))
                outcome(SmokeStatus.Passed, rank, hits, s"expected subject within top ${c.k}")
              else
                outcome(SmokeStatus.Failed, rank, hits, s"expected subject not within top ${c.k}")
          }
      }
  }
}
