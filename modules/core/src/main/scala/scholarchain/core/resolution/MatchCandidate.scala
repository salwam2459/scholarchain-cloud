package scholarchain.core
package resolution

import upickle.default.{macroRW, ReadWriter}

/*
 * Package `scholarchain.core.resolution` holds the entity-resolution input contracts. They live in
 * a subpackage, not in `scholarchain.core`, so that `import scholarchain.core._` in other modules
 * never makes their names ambiguous with a module's own types.
 */

/**
 * The entity family of a [[MatchCandidate]]: two author mentions (`mention`) or two works (`work`).
 * The tokens are the lowercase strings the Phase 4 J06 stand-in wrote.
 */
sealed abstract class MatchCandidateKind(val wire: String) extends WireToken
object MatchCandidateKind extends WireEnum[MatchCandidateKind]("MatchCandidateKind") {
  case object Mention extends MatchCandidateKind("mention")
  case object Work extends MatchCandidateKind("work")
  val values: Vector[MatchCandidateKind] = Vector(Mention, Work)
}

/**
 * One entity-resolution candidate pair with deterministic features (schema
 * `hadoop-match-candidate-v1`, written by Hadoop J06 and read by entity resolution).
 *
 * The record carries **features only**. It has no decision, outcome, threshold, score, or
 * confidence: those belong to the entity-resolution policy and appear only in [[MatchDecision]].
 *
 * Wire shape: identical to the Phase 4 Hadoop stand-in (same field names, order, and JSON types).
 * `kind`, `sourceA`, and `sourceB` are closed vocabularies whose tokens are the strings the
 * stand-in wrote (`mention` or `work`; `DBLP`, `OPENALEX`, and so on). `features` is a JSON array
 * of `[name, value]` arrays.
 *
 * Rules checked by the validator:
 *
 *   - `kind = mention`: `entityA` and `entityB` are `mention:v1:` IDs and `workA != workB` (two
 *     author slots of one work are different people, so they are never a candidate).
 *   - `kind = work`: `entityA` and `entityB` are work IDs, and `workA == entityA`, `workB ==
 *     entityB`.
 *   - Pair order follows [[CoauthorPair]]: `entityA` sorts strictly before `entityB` by plain
 *     `String` comparison; equal IDs are rejected.
 *   - `candidateKey` equals [[MatchCandidate.keyOf]](entityA, entityB), that is `entityA|entityB`.
 *   - `workA` and `workB` are work IDs.
 *   - `blockKeys` is non-empty, every key non-empty, in strictly ascending order.
 *   - `features` is non-empty, every name non-empty and every value finite, names in strictly
 *     ascending order. Feature names and their meaning are versioned by `featureVersion`.
 *   - `featureVersion` is non-empty; provenance is mandatory.
 */
final case class MatchCandidate(
    schemaVersion: String,
    candidateKey: String,
    kind: MatchCandidateKind,
    entityA: String,
    entityB: String,
    sourceA: SourceType,
    sourceB: SourceType,
    workA: String,
    workB: String,
    blockKeys: Vector[String],
    features: Vector[(String, Double)],
    featureVersion: String,
    provenance: Provenance
) {

  /** The feature values by name (a lookup view; the wire form stays the sorted array). */
  def featureMap: Map[String, Double] = features.toMap
}

object MatchCandidate {
  implicit val rw: ReadWriter[MatchCandidate] = macroRW

  /** Separator between the two entity IDs in a candidate key. */
  val KeySeparator = "|"

  /** The candidate key of the canonical pair (`entityA` sorts before `entityB`). */
  def keyOf(entityA: String, entityB: String): String = entityA + KeySeparator + entityB

  implicit val validator: Validator[MatchCandidate] = Validator.instance[MatchCandidate] {
    (c, path) =>
      import Checks._
      val entityNamespace: Vector[String] = c.kind match {
        case MatchCandidateKind.Work => Vector(IdNamespace.Work)
        case _                       => Vector(IdNamespace.Mention)
      }
      val kindRules: Errors = c.kind match {
        case MatchCandidateKind.Mention =>
          when((c.workA ne null) && c.workA == c.workB)(
            error(
              s"$path.workB",
              ValidationCode.InvalidValue,
              "two mentions of one work are never a candidate"
            )
          )
        case MatchCandidateKind.Work =>
          when(c.entityA != c.workA)(
            error(s"$path.workA", ValidationCode.InvalidValue, "workA must equal entityA")
          ) ++
            when(c.entityB != c.workB)(
              error(s"$path.workB", ValidationCode.InvalidValue, "workB must equal entityB")
            )
        case null => none
      }
      schemaVersion(s"$path.schemaVersion", c.schemaVersion, SchemaVersions.MatchCandidate) ++
        present(s"$path.kind", c.kind) ++
        stableId(s"$path.entityA", c.entityA, entityNamespace) ++
        stableId(s"$path.entityB", c.entityB, entityNamespace) ++
        canonicalPair(s"$path.entityB", c.entityA, c.entityB) ++
        nonEmpty(s"$path.candidateKey", c.candidateKey) ++
        when((c.candidateKey ne null) && (c.entityA ne null) && (c.entityB ne null))(
          recomputedId(s"$path.candidateKey", c.candidateKey, Right(keyOf(c.entityA, c.entityB)))
        ) ++
        present(s"$path.sourceA", c.sourceA) ++
        present(s"$path.sourceB", c.sourceB) ++
        stableId(s"$path.workA", c.workA, Vector(IdNamespace.Work)) ++
        stableId(s"$path.workB", c.workB, Vector(IdNamespace.Work)) ++
        kindRules ++
        each(s"$path.blockKeys", c.blockKeys)((k, at) => nonEmpty(at, k)) ++
        when((c.blockKeys ne null) && c.blockKeys.isEmpty)(
          error(s"$path.blockKeys", ValidationCode.InvalidValue, "a candidate has no block key")
        ) ++
        strictlyAscending(s"$path.blockKeys", c.blockKeys) ++
        each(s"$path.features", c.features)((f, at) =>
          if (f eq null) error(at, ValidationCode.MissingField, "feature is missing or null")
          else nonEmpty(s"$at.name", f._1) ++ finite(s"$at.value", f._2)
        ) ++
        when((c.features ne null) && c.features.isEmpty)(
          error(s"$path.features", ValidationCode.InvalidValue, "a candidate has no features")
        ) ++
        (if (c.features eq null) none
         else strictlyAscending(s"$path.features", c.features.filter(_ ne null).map(_._1))) ++
        nonEmpty(s"$path.featureVersion", c.featureVersion) ++
        provenance(s"$path.provenance", c.provenance)
  }
}
