package scholarchain.core

import upickle.default.{macroRW, ReadWriter}

/**
 * The canonical wire form of a stored metric value ([[EvidenceItem]] `value`), so a verifier can
 * check a numeric claim by exact comparison instead of reading untrusted `text`.
 *
 * Rule (one rule for both stored types): the value is the exact decimal expansion of the stored
 * number in plain notation, with no exponent, no `+`, no leading zero except the single `0` before
 * the point of a value below 1 in magnitude, no trailing zero after the point, no point when the
 * value is an integer, and `-` only on a negative non-zero value (zero, including Double `-0.0`, is
 * `0`). Grammar: `-?(0|[1-9][0-9]*)(\.[0-9]*[1-9])?`, except `-0`, at most [[MaxLength]]
 * characters.
 *
 *   - Long (and Int): [[ofLong]], which is `java.lang.Long.toString`. Example: `3`.
 *   - Double (finite only): [[ofDouble]], which is `new java.math.BigDecimal(d)` (the exact binary
 *     value of the double), `stripTrailingZeros`, `toPlainString`. It is deliberately not the
 *     shortest round-trip form, because `Double.toString` changed between JDK releases. Examples:
 *     `2.5` is `2.5`, `3.0` is `3`, `0.1` is
 *     `0.1000000000000000055511151231257827021181583404541015625`.
 *
 * A value for an integral metric must be a non-negative integer that fits in a Long. A value for a
 * non-integral metric must be the canonical form of some finite Double (`ofDouble` of its own
 * parsed value gives it back), so each stored Double has exactly one spelling. To compare a claimed
 * number with a value, parse both with `java.math.BigDecimal` and use `compareTo == 0`; how a
 * verifier treats a rounded claim is the verifier's policy, not part of this contract.
 */
object MetricValue {

  /**
   * The longest canonical value: `-` plus the 1076 characters of the smallest subnormal Double
   * (`0.` and 1074 fraction digits). The largest integer part (309 digits, `Double.MaxValue`) is
   * shorter.
   */
  val MaxLength: Int = 1077

  private val Pattern = "-?(0|[1-9][0-9]*)(\\.[0-9]*[1-9])?".r.pattern

  def ofLong(v: Long): String = java.lang.Long.toString(v)

  def ofInt(v: Int): String = ofLong(v.toLong)

  def ofDouble(v: Double): Either[String, String] =
    if (v.isNaN || v.isInfinite) Left(s"metric value is not finite: $v")
    else if (v == 0.0) Right("0")
    else Right(new java.math.BigDecimal(v).stripTrailingZeros().toPlainString)

  /** True when `s` follows the grammar (either kind). */
  def isCanonical(s: String): Boolean =
    s != null && s.length <= MaxLength && s != "-0" && Pattern.matcher(s).matches()

  /** The exact number of a canonical value, or None. */
  def parse(s: String): Option[java.math.BigDecimal] =
    if (isCanonical(s)) Some(new java.math.BigDecimal(s)) else None

  /** A canonical non-negative integer that fits in a Long. */
  def isCanonicalCount(s: String): Boolean =
    isCanonical(s) && !s.startsWith("-") && s.indexOf('.') < 0 &&
      (try { java.lang.Long.parseLong(s); true }
      catch { case _: NumberFormatException => false })

  /** The canonical form of a finite Double. */
  def isCanonicalDouble(s: String): Boolean =
    isCanonical(s) && ofDouble(new java.math.BigDecimal(s).doubleValue) == Right(s)

  def isCanonicalFor(metric: CollaborationMetric, s: String): Boolean =
    if (metric.integral) isCanonicalCount(s) else isCanonicalDouble(s)

  def kindName(metric: CollaborationMetric): String =
    if (metric.integral) "non-negative Long integer" else "exact finite Double decimal"
}

/**
 * One piece of evidence a runtime claim can cite (`evidence-item-v2`).
 *
 * `evidenceId` must equal [[EvidenceId.ofItem]](this): the hash of every field that can tell two
 * evidence items apart (type, target, work, source URI, chunk, path, metric, value, window,
 * community, related community, text hash, and the provenance source dataset, source record ID,
 * snapshot, run ID, producer, policy version, and derivedFrom). Only `schemaVersion`, `score`, and
 * `text` (bound through `textHash`) are left out; see [[EvidenceId]] for the exact part order and
 * the shape rules. `targetId` is the stable ID of the thing cited (a work, coauthor edge, graph
 * edge, researcher, community, match decision, or chunk). Type-specific fields:
 *
 *   - METRIC: `metric`, `window`, and `value` are set. `value` is the exact stored value in the
 *     canonical [[MetricValue]] form; it, not `text`, is what numeric claims are checked against. A
 *     researcher-level metric targets the researcher. A community-level metric (`COMMUNITY_SIZE`,
 *     `CROSS_COMMUNITY_EDGE_COUNT`) targets the community ID and sets `communityId` to the label,
 *     with `targetId == CommunityId.of(communityId, window)`.
 *   - COMMUNITY: `communityId` (the Spark community label, free text) and `window` are set. With a
 *     researcher target it cites that researcher's membership in the community. With a community
 *     target (bound to `communityId` as above) it cites that the community neighbors the community
 *     labelled `relatedCommunityId` (at least one coauthor edge between them in the window).
 *   - GRAPH_PATH: `graphPath` holds the full ordered path (at least two stable IDs) and `targetId`
 *     is its last node; `window` is optional.
 *   - TEXT_CHUNK: `chunkId` is a `chunk:v1:` ID.
 *
 * `metric`, `value`, `communityId`, `relatedCommunityId`, and `graphPath` are `None` wherever the
 * list above does not set them. When `text` is present, `textHash` must be present and equal
 * `sha256:` + hex SHA-256 of the UTF-8 bytes of `text`. `score` is a finite retrieval or relevance
 * score; it is not identity confidence. Text is untrusted data.
 */
final case class EvidenceItem(
    schemaVersion: String,
    evidenceId: String,
    evidenceType: EvidenceType,
    targetId: String,
    workId: Option[String],
    sourceUri: String,
    chunkId: Option[String],
    graphPath: Option[Vector[String]],
    metric: Option[CollaborationMetric],
    value: Option[String],
    window: Option[TimeWindow],
    communityId: Option[String],
    relatedCommunityId: Option[String],
    score: Double,
    text: Option[String],
    textHash: Option[String],
    provenance: Provenance
)

object EvidenceItem {
  implicit val rw: ReadWriter[EvidenceItem] = macroRW

  /** Namespaces a METRIC or COMMUNITY item may target: a researcher or a community. */
  val metricTargetNamespaces: Vector[String] =
    IdNamespace.researcherNamespaces :+ IdNamespace.Community

  implicit val validator: Validator[EvidenceItem] = Validator.instance[EvidenceItem] { (e, path) =>
    import Checks._
    val nullInputs =
      present(s"$path.graphPath", e.graphPath) ++ present(s"$path.metric", e.metric) ++
        present(s"$path.value", e.value) ++ present(s"$path.window", e.window) ++
        present(s"$path.communityId", e.communityId) ++
        present(s"$path.relatedCommunityId", e.relatedCommunityId)
    val shapeErrors =
      if ((e.evidenceType eq null) || nullInputs.nonEmpty) none
      else
        EvidenceId.shapeError(
          e.evidenceType,
          e.targetId,
          e.metric,
          e.value,
          e.window,
          e.communityId,
          e.relatedCommunityId,
          e.graphPath
        ) match {
          case Some(reason) => error(s"$path.evidenceType", ValidationCode.InvalidValue, reason)
          case None         => none
        }
    val typeChecks =
      if ((e.evidenceType eq null) || nullInputs.nonEmpty) none
      else
        when(e.evidenceType == EvidenceType.TextChunk && (e.chunkId ne null) && e.chunkId.isEmpty)(
          error(s"$path.chunkId", ValidationCode.MissingField, "TEXT_CHUNK needs chunkId")
        ) ++
          when(
            (e.evidenceType == EvidenceType.Metric || e.evidenceType == EvidenceType.Community) &&
              !StableId.isWellFormed(e.targetId, metricTargetNamespaces)
          )(
            error(
              s"$path.targetId",
              ValidationCode.MalformedId,
              s"${e.evidenceType.wire} evidence targets a researcher ID or a community ID"
            )
          ) ++
          when(e.value.exists(v => !MetricValue.isCanonical(v)))(
            error(
              s"$path.value",
              ValidationCode.InvalidValue,
              "value is not a canonical decimal (see MetricValue)"
            )
          ) ++
          (if (e.window eq null) none else e.window.fold(none)(w => window(s"$path.window", w))) ++
          optionalNonEmpty(s"$path.communityId", e.communityId) ++
          optionalNonEmpty(s"$path.relatedCommunityId", e.relatedCommunityId)
    val textChecks =
      if ((e.text eq null) || (e.textHash eq null))
        present(s"$path.text", e.text) ++ present(s"$path.textHash", e.textHash)
      else
        contentHash(s"$path.textHash", e.textHash) ++
          (e.text match {
            case Some(t) if t eq null =>
              error(s"$path.text", ValidationCode.MissingField, "text is null")
            case Some(t) =>
              when(!e.textHash.contains(Sha256.contentHash(t)))(
                error(
                  s"$path.textHash",
                  ValidationCode.IdMismatch,
                  "textHash does not match the SHA-256 of text"
                )
              )
            case None => none
          })
    val idCheck =
      when(
        StableId.isWellFormed(e.evidenceId) && (e.evidenceType ne null) &&
          (e.targetId ne null) && (e.provenance ne null) && (e.textHash ne null) &&
          (e.workId ne null) && (e.chunkId ne null) && (e.sourceUri ne null) &&
          nullInputs.isEmpty && shapeErrors.isEmpty
      )(recomputedId(s"$path.evidenceId", e.evidenceId, EvidenceId.ofItem(e)))
    schemaVersion(s"$path.schemaVersion", e.schemaVersion, SchemaVersions.EvidenceItem) ++
      stableId(s"$path.evidenceId", e.evidenceId, Vector(IdNamespace.Evidence)) ++
      present(s"$path.evidenceType", e.evidenceType) ++
      anyStableId(s"$path.targetId", e.targetId) ++
      optionalStableId(s"$path.workId", e.workId, Vector(IdNamespace.Work)) ++
      nonEmpty(s"$path.sourceUri", e.sourceUri) ++
      optionalStableId(s"$path.chunkId", e.chunkId, Vector(IdNamespace.Chunk)) ++
      nullInputs ++
      (if (e.graphPath eq null) none
       else
         e.graphPath.fold(none)(p => each(s"$path.graphPath", p)((n, at) => anyStableId(at, n)))) ++
      shapeErrors ++
      typeChecks ++
      finite(s"$path.score", e.score) ++
      textChecks ++
      idCheck ++
      provenance(s"$path.provenance", e.provenance)
  }
}

/**
 * The bounded evidence assembled for one query (`evidence-bundle-v2`: the v1 fields, holding
 * `evidence-item-v2` items; the bundle ID formula is unchanged). `bundleId` must equal
 * [[EvidenceBundleId.of]](queryId, item evidence IDs). Item evidence IDs are distinct. `truncated`
 * records that the configured evidence bound cut the bundle.
 */
final case class EvidenceBundle(
    schemaVersion: String,
    bundleId: String,
    queryId: String,
    items: Vector[EvidenceItem],
    truncated: Boolean,
    provenance: Provenance
)

object EvidenceBundle {
  implicit val rw: ReadWriter[EvidenceBundle] = macroRW

  implicit val validator: Validator[EvidenceBundle] = Validator.instance[EvidenceBundle] {
    (b, path) =>
      import Checks._
      val itemErrors = each(s"$path.items", b.items)((i, at) => nested(at, i))
      val ids =
        if ((b.items eq null) || b.items.contains(null)) Vector.empty[String]
        else b.items.map(_.evidenceId)
      schemaVersion(s"$path.schemaVersion", b.schemaVersion, SchemaVersions.EvidenceBundle) ++
        stableId(s"$path.bundleId", b.bundleId, Vector(IdNamespace.EvidenceBundle)) ++
        token(s"$path.queryId", b.queryId) ++
        itemErrors ++
        distinct(s"$path.items", ids) ++
        when(StableId.isWellFormed(b.bundleId) && itemErrors.isEmpty && (b.queryId ne null))(
          recomputedId(s"$path.bundleId", b.bundleId, EvidenceBundleId.of(b.queryId, ids))
        ) ++
        provenance(s"$path.provenance", b.provenance)
  }
}
