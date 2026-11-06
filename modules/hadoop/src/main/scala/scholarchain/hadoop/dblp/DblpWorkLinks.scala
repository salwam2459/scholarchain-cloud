package scholarchain.hadoop.dblp

import scholarchain.core.Provenance
import upickle.default.{macroRW, ReadWriter}

/**
 * Hadoop-local side record of J01 (schema `dblp-work-links-v1`, output `work-links/`): the DBLP
 * fields that core's WorkRecord has no place for, keyed by `workId` (one line per accepted work).
 *
 * @param recordType
 *   the record element (`article`, `inproceedings`, ...)
 * @param publtype
 *   the `publtype` attribute, when present (for example `informal` or `encyclopedia`)
 * @param mdate
 *   the `mdate` attribute, when present
 * @param ees
 *   every `<ee>` value in document order (NFC, whitespace collapsed; not deduplicated)
 * @param urls
 *   every `<url>` value in document order
 * @param inputFiles
 *   the J01 input files that carried this record, sorted and distinct (more than one only when the
 *   same record was read from several inputs; see DUPLICATE_RECORDS)
 */
final case class DblpWorkLinks(
    schemaVersion: String,
    workId: String,
    dblpKey: String,
    recordType: String,
    publtype: Option[String],
    mdate: Option[String],
    ees: Vector[String],
    urls: Vector[String],
    inputFiles: Vector[String],
    provenance: Provenance
)

object DblpWorkLinks {
  val SchemaVersion = "dblp-work-links-v1"
  implicit val rw: ReadWriter[DblpWorkLinks] = macroRW
}
