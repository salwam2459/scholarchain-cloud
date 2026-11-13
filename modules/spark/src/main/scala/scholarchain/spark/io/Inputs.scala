package scholarchain.spark.io

import scala.reflect.ClassTag

import org.apache.spark.rdd.RDD
import org.apache.spark.sql.{Dataset, Encoder, SparkSession}
import org.apache.spark.storage.StorageLevel
import scholarchain.core._

/** Flat rows of the Hadoop and entity-resolution inputs (only the fields the jobs use). */
final case class MentionRow(
    mentionId: String,
    workId: String,
    source: String,
    sourceRecordId: String,
    position: Int,
    rawName: String,
    orcid: Option[String],
    sourcePersonKey: Option[String],
    snapshot: String,
    runId: String
)

final case class WorkRow(
    workId: String,
    source: String,
    sourceRecordId: String,
    title: String,
    year: Option[Int],
    venueId: Option[String],
    doi: Option[String],
    authorSlotCount: Int,
    snapshot: String,
    runId: String,
    // The upstream WorkRecord's provenance.policyVersion (the Hadoop normalization policy that
    // produced the record, its venue link included). It becomes the `works` table's
    // provenance.policyVersion, the PUBLISHED_IN edge's policy version. Null upstream stays null.
    policyVersion: Option[String] = None
)

final case class AuthorPaperRow(
    mentionId: String,
    workId: String,
    source: String,
    sourceRecordId: String,
    authorPosition: Int,
    year: Option[Int],
    snapshot: String,
    runId: String
)

final case class PairRow(
    mentionA: String,
    mentionB: String,
    workId: String,
    source: String,
    sourceRecordId: String,
    year: Option[Int],
    positionA: Int,
    positionB: Int,
    teamSize: Int,
    snapshot: String,
    runId: String
)

final case class DecisionRow(
    decisionId: String,
    sourceId: String,
    targetId: String,
    outcome: String,
    confidence: Double,
    policyVersion: String,
    runId: String,
    adjudicated: Boolean
)

final case class EntityRow(
    entityId: String,
    sourceNamespace: String,
    sourceKey: String,
    name: String,
    countryCode: Option[String],
    sourceDataset: String,
    snapshot: String,
    runId: String
)

/**
 * One core `AuthorAffiliation` (schema `author-affiliation-v1`, Hadoop J09 table
 * `author-affiliations`): the institution IDs and cleaned raw affiliation strings one source lists
 * for one author mention. Disambiguation context only, never identity evidence. `rawAffiliations`
 * is untrusted source text (data, never instructions).
 */
final case class AffiliationRow(
    mentionId: String,
    workId: String,
    source: String,
    institutionIds: Seq[String],
    rawAffiliations: Seq[String],
    snapshot: String,
    runId: String
)

/**
 * One input line that failed to decode or validate against its core contract. Only the error paths
 * and codes are kept (never the line or the error messages, which can echo untrusted text);
 * `lineSha256` identifies the line.
 */
final case class RejectRow(
    table: String,
    errorCodes: String,
    errorPaths: String,
    lineSha256: String
)

/** A decoded input table and the lines rejected from it. */
final case class Decoded[R](rows: Dataset[R], rejects: Dataset[RejectRow])

/**
 * Decoding of JSON-lines inputs through the core contracts (core `Wire.decode`, which validates
 * every record, including recomputed stable IDs).
 *
 * Partitioning: one input split per file (the inputs are gzip files, which do not split). Decoding
 * is a narrow `mapPartitions`; there is no shuffle. The decoded RDD is persisted once so the rows
 * and the rejects come from one pass.
 */
object Inputs {

  type Decode[R] = String => Either[Vector[ValidationError], R]

  def decode[R: Encoder: ClassTag](
      spark: SparkSession,
      table: String,
      paths: Seq[String],
      parse: Decode[R]
  ): Decoded[R] = {
    import spark.implicits._
    val lines: RDD[String] =
      spark.read.option("recursiveFileLookup", "true").text(paths: _*).as[String].rdd
    val parsed: RDD[Either[RejectRow, R]] = lines
      .filter(l => l.trim.nonEmpty)
      .mapPartitions(it =>
        it.map(line =>
          parse(line) match {
            case Right(r) => Right(r)
            case Left(errors) =>
              Left(
                RejectRow(
                  table,
                  errors.map(_.code.wire).distinct.sorted.mkString(","),
                  errors.map(_.path).distinct.sorted.take(5).mkString(","),
                  Sha256.hexOfUtf8(line)
                )
              )
          }
        )
      )
      .persist(StorageLevel.MEMORY_AND_DISK)
    val rows = spark.createDataset(parsed.flatMap(_.toOption))
    val rejects = spark.createDataset(parsed.flatMap(_.left.toOption))
    Decoded(rows, rejects)
  }
}

/** Record-to-row decoders. Each is a plain function on a module, so Spark closures stay small. */
object Decoders {

  def mention(line: String): Either[Vector[ValidationError], MentionRow] =
    Wire
      .decode[AuthorMention](line)
      .map(m =>
        MentionRow(
          m.mentionId,
          m.workId,
          m.source.wire,
          m.sourceRecordId,
          m.position,
          m.rawName,
          m.orcid,
          m.sourcePersonKey,
          m.provenance.snapshot,
          m.provenance.runId
        )
      )

  def work(line: String): Either[Vector[ValidationError], WorkRow] =
    Wire
      .decode[WorkRecord](line)
      .map(w =>
        WorkRow(
          w.workId,
          w.source.wire,
          w.sourceRecordId,
          w.title,
          w.year,
          w.venueId,
          w.doi,
          w.authors.size,
          w.provenance.snapshot,
          w.provenance.runId,
          w.provenance.policyVersion
        )
      )

  def authorPaper(line: String): Either[Vector[ValidationError], AuthorPaperRow] =
    Wire
      .decode[AuthorPaperRecord](line)
      .map(a =>
        AuthorPaperRow(
          a.mentionId,
          a.workId,
          a.source.wire,
          a.sourceRecordId,
          a.authorPosition,
          a.year,
          a.provenance.snapshot,
          a.provenance.runId
        )
      )

  def pair(line: String): Either[Vector[ValidationError], PairRow] =
    Wire
      .decode[MentionPairCandidate](line)
      .map(p =>
        PairRow(
          p.mentionA,
          p.mentionB,
          p.workId,
          p.source.wire,
          p.sourceRecordId,
          p.year,
          p.positionA,
          p.positionB,
          p.teamSize,
          p.provenance.snapshot,
          p.provenance.runId
        )
      )

  def decision(adjudicated: Boolean)(line: String): Either[Vector[ValidationError], DecisionRow] =
    Wire
      .decode[MatchDecision](line)
      .map(d =>
        DecisionRow(
          d.decisionId,
          d.sourceId,
          d.targetId,
          d.decision.wire,
          d.confidence,
          d.policyVersion,
          d.runId,
          adjudicated
        )
      )

  def venue(line: String): Either[Vector[ValidationError], EntityRow] =
    Wire
      .decode[Venue](line)
      .map(v =>
        EntityRow(
          v.venueId,
          v.sourceNamespace,
          v.sourceKey,
          v.name,
          None,
          v.provenance.sourceDataset.wire,
          v.provenance.snapshot,
          v.provenance.runId
        )
      )

  def institution(line: String): Either[Vector[ValidationError], EntityRow] =
    Wire
      .decode[Institution](line)
      .map(i =>
        EntityRow(
          i.institutionId,
          i.sourceNamespace,
          i.sourceKey,
          i.name,
          i.countryCode,
          i.provenance.sourceDataset.wire,
          i.provenance.snapshot,
          i.provenance.runId
        )
      )

  def affiliation(line: String): Either[Vector[ValidationError], AffiliationRow] =
    Wire
      .decode[AuthorAffiliation](line)
      .map(a =>
        AffiliationRow(
          a.mentionId,
          a.workId,
          a.source.wire,
          a.institutionIds,
          a.rawAffiliations,
          a.provenance.snapshot,
          a.provenance.runId
        )
      )

  def topic(line: String): Either[Vector[ValidationError], EntityRow] =
    Wire
      .decode[Topic](line)
      .map(t =>
        EntityRow(
          t.topicId,
          t.sourceNamespace,
          t.sourceKey,
          t.label,
          None,
          t.provenance.sourceDataset.wire,
          t.provenance.snapshot,
          t.provenance.runId
        )
      )
}
