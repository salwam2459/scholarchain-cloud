package scholarchain.core

import upickle.default.{macroRW, ReadWriter}

/**
 * One piece of evidence a runtime claim can cite.
 *
 * `evidenceId` must equal [[EvidenceId.ofItem]](this): the hash of every field that can tell two
 * evidence items apart (type, target, work, source URI, chunk, path, metric, window, community,
 * text hash, and the provenance source dataset, source record ID, snapshot, run ID, producer,
 * policy version, and derivedFrom). Only `schemaVersion`, `score`, and `text` (bound through
 * `textHash`) are left out; see [[EvidenceId]] for the exact part order. `targetId` is the stable
 * ID of the thing cited (a work, coauthor edge, graph edge, researcher, match decision, or chunk).
 * Type-specific fields:
 *
 *   - METRIC: `metric` and `window` are set; `targetId` is the researcher the metric belongs to.
 *   - COMMUNITY: `communityId` (the Spark community label, free text) and `window` are set;
 *     `targetId` is the researcher whose community membership is cited.
 *   - GRAPH_PATH: `graphPath` holds the full ordered path (at least two stable IDs) and `targetId`
 *     is its last node; `window` is optional.
 *   - TEXT_CHUNK: `chunkId` is a `chunk:v1:` ID.
 *
 * `metric`, `communityId`, and `graphPath` are `None` on every other type. When `text` is present,
 * `textHash` must be present and equal `sha256:` + hex SHA-256 of the UTF-8 bytes of `text`.
 * `score` is a finite retrieval or relevance score; it is not identity confidence. Text is
 * untrusted data.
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
    window: Option[TimeWindow],
    communityId: Option[String],
    score: Double,
    text: Option[String],
    textHash: Option[String],
    provenance: Provenance
)

object EvidenceItem {
  implicit val rw: ReadWriter[EvidenceItem] = macroRW

  implicit val validator: Validator[EvidenceItem] = Validator.instance[EvidenceItem] { (e, path) =>
    import Checks._
    val nullInputs =
      present(s"$path.graphPath", e.graphPath) ++ present(s"$path.metric", e.metric) ++
        present(s"$path.window", e.window) ++ present(s"$path.communityId", e.communityId)
    val shapeErrors =
      if ((e.evidenceType eq null) || nullInputs.nonEmpty) none
      else
        EvidenceId.shapeError(
          e.evidenceType,
          e.targetId,
          e.metric,
          e.window,
          e.communityId,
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
              !StableId.isWellFormed(e.targetId, IdNamespace.researcherNamespaces)
          )(
            error(
              s"$path.targetId",
              ValidationCode.MalformedId,
              s"${e.evidenceType.wire} evidence targets a researcher ID"
            )
          ) ++
          (if (e.window eq null) none else e.window.fold(none)(w => window(s"$path.window", w))) ++
          optionalNonEmpty(s"$path.communityId", e.communityId)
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
 * The bounded evidence assembled for one query. `bundleId` must equal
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
