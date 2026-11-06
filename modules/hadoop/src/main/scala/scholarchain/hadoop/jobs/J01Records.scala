package scholarchain.hadoop.jobs

import scholarchain.core.{Provenance, Venue, WorkRecord}
import scholarchain.hadoop.dblp.DblpWorkLinks
import upickle.default.{macroRW, ReadWriter}

/**
 * One rejected DBLP input record (reject output schema `dblp-reject-v1`, written under
 * `rejects/schema=dblp-reject-v1/`). The excerpt is untrusted source text kept as data, bounded by
 * `scholarchain.hadoop.reject.excerpt-chars`. `byteOffset` is the record's offset in the file (in
 * the decompressed stream for compressed input), or -1 when it is unknown.
 */
final case class DblpReject(
    schemaVersion: String,
    reasonCode: String,
    reasons: Vector[String],
    dblpKey: Option[String],
    element: String,
    inputFile: String,
    byteOffset: Long,
    recordBytes: Long,
    excerpt: String,
    provenance: Provenance
)

object DblpReject {
  val SchemaVersion = "dblp-reject-v1"
  implicit val rw: ReadWriter[DblpReject] = macroRW
}

/**
 * J01 map-output value for a work (`W|<dblp key>`): the normalized WorkRecord, its side record
 * (with empty `inputFiles`), and where it came from. Duplicate detection compares `work` and
 * `links` only, so the same record read twice (from one or two files) is a duplicate, not a
 * conflict. Internal to J01 (never written as a job output).
 */
final case class WorkCandidate(
    work: WorkRecord,
    links: DblpWorkLinks,
    element: String,
    inputFile: String,
    byteOffset: Long,
    recordBytes: Long
)

object WorkCandidate {
  implicit val rw: ReadWriter[WorkCandidate] = macroRW
}

/**
 * J01 map-output value for a venue (`V|<venue ID>`): a venue as seen on `count` works. Internal.
 */
final case class VenueTally(venue: Venue, count: Long)

object VenueTally {
  implicit val rw: ReadWriter[VenueTally] = macroRW
}
