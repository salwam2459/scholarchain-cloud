package scholarchain.core

import upickle.default.{macroRW, ReadWriter}

/**
 * Where a record came from. Mandatory on every data record (see the provenance exceptions in
 * QueryPlan, AnswerClaim, and AnswerResponse, which are request and response types).
 *
 * @param sourceDataset
 *   the dataset of the primary input; `SCHOLARCHAIN` for records derived only from other
 *   ScholarChain records
 * @param sourceRecordId
 *   the ID of the primary input record in that dataset (for example a dblp key, a DOI, or, for
 *   derived records, the upstream ScholarChain ID)
 * @param snapshot
 *   the dataset snapshot label of the input (for example the manifest snapshot_date)
 * @param runId
 *   the `run:v1:` ID of the pipeline run that produced the record
 * @param producer
 *   the stage that produced the record (for example `hadoop.parse-dblp`)
 * @param policyVersion
 *   the policy version applied by the producer, when one applies
 * @param derivedFrom
 *   further upstream record IDs that this record depends on (may be empty)
 */
final case class Provenance(
    schemaVersion: String,
    sourceDataset: SourceType,
    sourceRecordId: String,
    snapshot: String,
    runId: String,
    producer: String,
    policyVersion: Option[String],
    derivedFrom: Vector[String]
)

object Provenance {
  implicit val rw: ReadWriter[Provenance] = macroRW

  implicit val validator: Validator[Provenance] = Validator.instance[Provenance] { (p, path) =>
    import Checks._
    schemaVersion(s"$path.schemaVersion", p.schemaVersion, SchemaVersions.Provenance) ++
      present(s"$path.sourceDataset", p.sourceDataset) ++
      nonEmpty(s"$path.sourceRecordId", p.sourceRecordId) ++
      nonEmpty(s"$path.snapshot", p.snapshot) ++
      stableId(s"$path.runId", p.runId, Vector(IdNamespace.Run)) ++
      nonEmpty(s"$path.producer", p.producer) ++
      optionalNonEmpty(s"$path.policyVersion", p.policyVersion) ++
      each(s"$path.derivedFrom", p.derivedFrom)((d, at) => nonEmpty(at, d))
  }
}
