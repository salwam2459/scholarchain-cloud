package scholarchain.er.adjudication

import scholarchain.core.{MatchDecision, Sha256}
import scholarchain.core.resolution.MatchCandidate
import scholarchain.er.context.{EntityContext, MentionView}
import scholarchain.er.identifiers.IdScheme

/**
 * The data of one adjudication request (schema `er-adjudication-request-v1`). It is built from the
 * candidate, its probabilistic decision, and read-only source views; nothing here is written back.
 *
 *   - `candidateIds` is `(sourceId, targetId)`: the candidate's `entityA` and `entityB`.
 *   - `fields` are named string values in a fixed order. Text fields (names, titles, coauthor
 *     lists) are untrusted source text, cut to `max-field-chars` code points; cut fields are listed
 *     in `truncatedFields`.
 *   - `identifiers` are every identifier value that occurs in `fields` (sorted, distinct). A
 *     response may cite no other identifier.
 *
 * `dataJson` is the exact data section of the prompt: one JSON object, written by uJson (which
 * escapes quotes, backslashes, and control characters) with every `<`, `>`, and `&` additionally
 * written as a `\u` escape, so source text can never produce the section delimiters. `inputHash` is
 * the SHA-256 content hash of `dataJson`.
 */
final case class AdjudicationRequest(
    candidateKey: String,
    sourceId: String,
    targetId: String,
    fields: Vector[(String, String)],
    identifiers: Vector[String],
    truncatedFields: Vector[String],
    dataJson: String,
    inputHash: String
) {
  def candidateIds: Vector[String] = Vector(sourceId, targetId)
  def fieldNames: Vector[String] = fields.map(_._1)
}

object AdjudicationRequest {
  val SchemaVersion = "er-adjudication-request-v1"

  /** Writes `<`, `>`, and `&` as JSON escapes (they can occur only inside JSON strings). */
  def escapeMarkup(json: String): String =
    json.replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")

  def dataJson(
      candidateIds: Vector[String],
      fields: Vector[(String, String)],
      identifiers: Vector[String],
      truncated: Vector[String]
  ): String =
    escapeMarkup(
      ujson.write(
        ujson.Obj(
          "requestSchemaVersion" -> SchemaVersion,
          "candidateIds" -> ujson.Arr.from(candidateIds.map(ujson.Str(_))),
          "fields" -> ujson.Obj.from(fields.map { case (k, v) => k -> ujson.Str(v) }),
          "identifiers" -> ujson.Arr.from(identifiers.map(ujson.Str(_))),
          "truncatedFields" -> ujson.Arr.from(truncated.map(ujson.Str(_)))
        )
      )
    )
}

/**
 * Builds [[AdjudicationRequest]]s from one read-only [[EntityContext]]. The coauthor index is built
 * once per builder. Side `a` is the candidate's `entityA`, side `b` its `entityB`.
 */
final class AdjudicationRequestBuilder(ctx: EntityContext, config: AdjudicationConfig) {

  private lazy val mentionsByWork: Map[String, Vector[MentionView]] =
    ctx.mentions.values.toVector.groupBy(_.workId).map { case (w, ms) =>
      w -> ms.sortBy(m => (m.position, m.mentionId))
    }

  private def cut(text: String): (String, Boolean) = {
    val n = text.codePointCount(0, text.length)
    if (n <= config.maxFieldChars) (text, false)
    else (text.substring(0, text.offsetByCodePoints(0, config.maxFieldChars)), true)
  }

  def build(c: MatchCandidate, base: MatchDecision): AdjudicationRequest = {
    val fields = Vector.newBuilder[(String, String)]
    val ids = scala.collection.mutable.TreeSet.empty[String]
    val truncated = Vector.newBuilder[String]
    def plain(k: String, v: String): Unit = fields += k -> v
    def id(k: String, v: String): Unit = { fields += k -> v; ids += v }
    def text(k: String, v: String): Unit = {
      val (t, wasCut) = cut(v)
      fields += k -> t
      if (wasCut) truncated += k
    }
    def side(p: String, mentionId: String, source: String, workId: String): Unit = {
      id(s"$p.mentionId", mentionId)
      plain(s"$p.source", source)
      id(s"$p.workId", workId)
      ctx.mentions.get(mentionId).foreach { m =>
        text(s"$p.name", m.rawName)
        plain(s"$p.position", m.position.toString)
        IdScheme.all.foreach { s =>
          val vs = m.ids.get(s).toVector.sorted
          if (vs.nonEmpty) { fields += s"$p.id.${s.token}" -> vs.mkString(", "); ids ++= vs }
        }
      }
      ctx.works.get(workId).foreach { w =>
        text(s"$p.workTitle", w.title)
        w.year.foreach(y => plain(s"$p.workYear", y.toString))
        w.venueId.foreach(v => id(s"$p.venueId", v))
        plain(s"$p.teamSize", w.teamSize.toString)
        IdScheme.all.foreach { s =>
          val vs = w.ids.get(s).toVector.sorted
          if (vs.nonEmpty) { fields += s"$p.work.id.${s.token}" -> vs.mkString(", "); ids ++= vs }
        }
        val others = mentionsByWork.getOrElse(workId, Vector.empty).filter(_.mentionId != mentionId)
        if (others.nonEmpty) {
          val shown = others.take(config.maxCoauthorsPerSide)
          if (shown.nonEmpty) text(s"$p.coauthors", shown.map(_.rawName).mkString("; "))
          plain(s"$p.coauthorsNotShown", (others.size - shown.size).toString)
        }
      }
    }
    side("a", c.entityA, c.sourceA.wire, c.workA)
    side("b", c.entityB, c.sourceB.wire, c.workB)
    base.features.toVector.filter(_._1.startsWith("er.")).sortBy(_._1).foreach { case (k, v) =>
      plain(s"evidence.$k", v.toString)
    }
    val f = fields.result()
    val identifiers = ids.toVector
    val t = truncated.result()
    val data = AdjudicationRequest.dataJson(Vector(c.entityA, c.entityB), f, identifiers, t)
    AdjudicationRequest(
      c.candidateKey,
      c.entityA,
      c.entityB,
      f,
      identifiers,
      t,
      data,
      Sha256.contentHash(data)
    )
  }
}
