package scholarchain.rag.answer

import scala.util.Try

import scholarchain.core.{CollaborationMetric, CommunityId, IdNamespace, StableId}
import scholarchain.rag.graph.GraphEvidence
import scholarchain.rag.llm.{LlmCall, LlmPort, LlmReply, LlmUsage}

/**
 * A deterministic stand-in for the synthesis model, for `sbt check` and the benchmark suite (human
 * scope decision: no Bedrock call). It reads the request back out of the prompt's one data section
 * and answers an `answer-draft-v1` draft written by fixed rules from the deterministic section only
 * (rule `fake-answer-rules-v2`), so the whole model path (strict parsing, verification,
 * composition) runs without a network call:
 *
 *   - one IDENTITY claim per resolved identity item;
 *   - one claim per METRIC item: RANK + METRIC assertions for a ranking position, METRIC otherwise;
 *   - one PATH claim per GRAPH_PATH item, one COAUTHOR_EDGE claim per coauthor edge item, one
 *     COMMUNITY_MEMBERSHIP claim per researcher membership item;
 *   - one descriptive claim citing the semantic context, when there is any (it states no fact);
 *
 * in that order, at most the request's `maxClaims`. Untrusted text (names, titles, labels,
 * retrieved text) is never copied into claim text, except resolved display names, which the
 * verifier checks. Non-integral values are written rounded to two places. It is not a model of
 * answer quality: it is a faithful baseline that the benchmark's hostile clients modify. Version v2
 * writes an edge's collaboration years as `from <first year> to <last year>`, because `first` is an
 * ordinal number under `claim-numbers-v2`.
 *
 * A prompt without exactly one data section, or whose data does not parse, gets a schema-invalid
 * reply, which the agent rejects like any malformed model output.
 */
final class FakeAnswerModel(val modelVersion: String = FakeAnswerModel.ModelVersion)
    extends LlmPort {
  def complete(call: LlmCall): Either[String, LlmReply] = {
    val text = FakeAnswerModel.request(call.prompt).flatMap(FakeAnswerModel.draft) match {
      case Some(d) => ujson.write(AnswerDraftSchema.toJson(d))
      case None    => "no data section"
    }
    Right(LlmReply(text, modelVersion, LlmUsage.Unknown))
  }
}

object FakeAnswerModel {
  val ModelVersion = "fake:answer-rules-v2"
  val RulesVersion = "fake-answer-rules-v2"

  /** The request JSON of the prompt's only data section. */
  def request(prompt: String): Option[ujson.Value] = {
    val b = prompt.indexOf(AnswerSynthesisAgent.DataBegin)
    val e = prompt.indexOf(AnswerSynthesisAgent.DataEnd)
    val once = b >= 0 && e > b &&
      prompt.indexOf(AnswerSynthesisAgent.DataBegin, b + 1) < 0 &&
      prompt.indexOf(AnswerSynthesisAgent.DataEnd, e + 1) < 0
    if (!once) None
    else Try(ujson.read(prompt.substring(b + AnswerSynthesisAgent.DataBegin.length, e))).toOption
  }

  private def s(v: ujson.Value, k: String): Option[String] =
    v.obj.get(k).collect { case ujson.Str(x) => x }

  private val Arrow = " → "

  /** The faithful draft for a request (None when the request is not well formed). */
  def draft(req: ujson.Value): Option[AnswerDraft] =
    Try {
      val maxClaims = req("bounds")("maxClaims").num.toInt
      val maxCites = req("bounds")("maxCitationsPerClaim").num.toInt
      val names: Map[String, String] = req("identities").arr.toVector.flatMap { f =>
        for {
          rid <- s(f, "researcherId")
          c <- f("candidates").arr.find(c => s(c, "researcherId").contains(rid))
          n <- s(c, "displayName")
        } yield rid -> n
      }.toMap
      def name(id: String): String = names.getOrElse(id, s"researcher $id")
      val det = req("deterministic").arr.toVector
      def windowOf(i: ujson.Value) = s(i, "window").flatMap(w => GraphEvidence.window(w).toOption)
      val claims = Vector.newBuilder[(String, Vector[String], Vector[ClaimAssertion])]
      det.foreach { i =>
        val id = i("evidenceId").str
        val target = i("targetId").str
        val facts = i("facts").obj
        def fact(k: String) = facts.get(k).collect { case ujson.Str(x) => x }
        (i("category").str, i("evidenceType").str) match {
          case ("IDENTITY_RESOLVED", _) if names.contains(target) =>
            claims += ((
              s"The requested name resolves to ${name(target)} ($target).",
              Vector(id),
              Vector(ClaimAssertion.Identity(target, names(target)))
            ))
          case (_, "METRIC") =>
            for {
              m <- s(i, "metric").flatMap(CollaborationMetric.fromWire)
              v <- s(i, "value")
              w <- windowOf(i)
            } {
              val who =
                if (StableId.isWellFormed(target, Vector(IdNamespace.Community)))
                  s"Community $target"
                else name(target)
              val shown = AnswerSynthesisAgent.display(v)
              fact("competitionRank").flatMap(_.toLongOption) match {
                case Some(rank) if i("source").str.split('/').contains("rankings") =>
                  claims += ((
                    s"$who ranks $rank by ${m.wire} in ${w.startYear}-${w.endYear}, with stored value $shown.",
                    Vector(id),
                    Vector(
                      ClaimAssertion.Rank(target, m, w, rank),
                      ClaimAssertion.Metric(target, m, w, v)
                    )
                  ))
                case _ =>
                  claims += ((
                    s"$who has ${m.wire} $shown in ${w.startYear}-${w.endYear}.",
                    Vector(id),
                    Vector(ClaimAssertion.Metric(target, m, w, v))
                  ))
              }
            }
          case (_, "GRAPH_PATH") =>
            for {
              w <- windowOf(i)
              p <- Try(i("graphPath").arr.toVector.map(_.str)).toOption
              if p.size >= 2
            } {
              val edgeIds = det
                .filter { e =>
                  e("evidenceType").str == "COAUTHOR_EDGE" && s(e, "window").contains(
                    s"${w.startYear}-${w.endYear}"
                  ) && {
                    val f = e("facts").obj
                    val ends = Set(f.get("researcherA"), f.get("researcherB")).flatten.collect {
                      case ujson.Str(x) => x
                    }
                    p.zip(p.tail).exists { case (a, b) => ends == Set(a, b) }
                  }
                }
                .map(_("evidenceId").str)
              claims += ((
                s"${name(p.head)} reaches ${name(p.last)} in ${p.size - 1} hops in ${w.startYear}-${w.endYear}: ${p.map(name).mkString(Arrow)}.",
                (id +: edgeIds).distinct,
                Vector(ClaimAssertion.Path(p, w))
              ))
            }
          case (_, "COAUTHOR_EDGE") =>
            for {
              w <- windowOf(i)
              a <- fact("researcherA")
              b <- fact("researcherB")
              joint <- fact("jointPublicationCount").flatMap(_.toLongOption)
            } {
              val years = (fact("firstCollaborationYear"), fact("lastCollaborationYear")) match {
                case (Some(f), Some(l)) => s" (from $f to $l)"
                case _                  => ""
              }
              claims += ((
                s"${name(a)} and ${name(b)} share $joint joint publications in ${w.startYear}-${w.endYear}$years.",
                Vector(id),
                Vector(ClaimAssertion.CoauthorEdge(Vector(a, b), w, Some(joint)))
              ))
            }
          case (_, "COMMUNITY") if !StableId.isWellFormed(target, Vector(IdNamespace.Community)) =>
            for {
              w <- windowOf(i)
              label <- s(i, "communityLabel")
              key <- CommunityId.of(label, w).toOption
            } claims += ((
              s"${name(target)} belongs to community $key in ${w.startYear}-${w.endYear}.",
              Vector(id),
              Vector(ClaimAssertion.CommunityMembership(target, label, w))
            ))
          case _ => ()
        }
      }
      val sem = req("semantic").arr.toVector.map(_("evidenceId").str)
      if (sem.nonEmpty)
        claims += ((
          "Descriptive context was retrieved from the semantic indexes; it is retrieved text, not graph evidence.",
          sem.take(maxCites),
          Vector.empty
        ))
      val all = claims.result().take(maxClaims)
      AnswerDraft(all.zipWithIndex.map { case ((t, e, a), k) =>
        DraftClaim(s"c${k + 1}", t, e.take(maxCites), a, None)
      })
    }.toOption.filter(_.claims.nonEmpty)
}
