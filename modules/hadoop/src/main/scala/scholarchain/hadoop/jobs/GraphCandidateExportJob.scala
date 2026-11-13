package scholarchain.hadoop.jobs

import java.util.Locale

import org.apache.hadoop.conf.{Configuration, Configured}
import org.apache.hadoop.fs.Path
import org.apache.hadoop.util.{Tool, ToolRunner}
import scholarchain.core.*
import scholarchain.core.resolution.{MatchCandidate, OrcidProfile}
import scholarchain.hadoop.common.*
import scholarchain.hadoop.dblp.DblpWorkLinks
import scholarchain.hadoop.matching.ExactMatch
import scholarchain.hadoop.sources.*

/**
 * One exported table: its schema version, partition column, and how a line gives (record ID,
 * partition value). Core records are decoded with `Wire.decode` (parse and validate); hadoop-local
 * records with uPickle. A table with `derivedFrom` has no input of its own: J09 builds its records
 * from the accepted lines of that input table.
 */
final case class ExportTable(
    name: String,
    schemaVersion: String,
    contract: String,
    partitionColumn: String,
    parse: String => Either[Vector[String], (String, String)],
    derivedFrom: Option[String] = None
)

/**
 * J09 GraphCandidateExportJob: every prepared record -> partitioned, Spark-ready tables. Contract:
 * `modules/hadoop/docs/J09-graph-candidate-export.md`.
 */
object GraphCandidateExportJob {
  val Name = "j09-graph-candidate-export"
  val Producer = "hadoop.j09-graph-candidate-export"
  val ctr = new Ctr("scholarchain.j09")
  val ExportDir = "export"
  val ManifestSchema = "hadoop-export-manifest-v1"

  /** The derived table of core `author-affiliation-v1` records (built from `source-extras`). */
  val AffiliationsTable = "author-affiliations"

  private[jobs] def lower(s: SourceType): String = s.wire.toLowerCase(Locale.ROOT)
  private def year(y: Option[Int]): String = y.map(_.toString).getOrElse("unknown")
  private def core[A: upickle.default.ReadWriter: Validator](
      f: A => (String, String)
  ): String => Either[Vector[String], (String, String)] =
    line => Wire.decode[A](line).left.map(StageRejects.describe).map(f)
  private def local[A: upickle.default.Reader](
      f: A => (String, String)
  ): String => Either[Vector[String], (String, String)] =
    line => ChainRecords.read[A](line).left.map(_._2).map(f)

  val tables: Vector[ExportTable] = Vector(
    ExportTable(
      "works",
      SchemaVersions.WorkRecord.current,
      "core",
      "source",
      core[WorkRecord](w => (w.workId, lower(w.source)))
    ),
    ExportTable(
      "author-mentions",
      SchemaVersions.AuthorMention.current,
      "core",
      "source",
      core[AuthorMention](m => (m.mentionId, lower(m.source)))
    ),
    ExportTable(
      "venues",
      SchemaVersions.Venue.current,
      "core",
      "namespace",
      core[Venue](v => (v.venueId, v.sourceNamespace))
    ),
    ExportTable(
      "institutions",
      SchemaVersions.Institution.current,
      "core",
      "namespace",
      core[Institution](i => (i.institutionId, i.sourceNamespace))
    ),
    ExportTable(
      "topics",
      SchemaVersions.Topic.current,
      "core",
      "namespace",
      core[Topic](t => (t.topicId, t.sourceNamespace))
    ),
    ExportTable(
      "teams",
      SchemaVersions.MentionPublicationTeam.current,
      "core",
      "year",
      core[MentionPublicationTeam](t => (t.workId, year(t.year)))
    ),
    ExportTable(
      "author-paper",
      SchemaVersions.AuthorPaperRecord.current,
      "core",
      "year",
      core[AuthorPaperRecord](a => (s"${a.mentionId}|${a.workId}", year(a.year)))
    ),
    ExportTable(
      "pair-candidates",
      SchemaVersions.MentionPairCandidate.current,
      "core",
      "year",
      core[MentionPairCandidate](p => (s"${p.mentionA}|${p.mentionB}|${p.workId}", year(p.year)))
    ),
    ExportTable(
      "work-links",
      DblpWorkLinks.SchemaVersion,
      "hadoop-local",
      "source",
      local[DblpWorkLinks](l => (l.workId, "dblp"))
    ),
    ExportTable(
      "source-extras",
      SourceWorkExtras.SchemaVersion,
      "hadoop-local",
      "source",
      local[SourceWorkExtras](e => (e.workId, e.source.toLowerCase(Locale.ROOT)))
    ),
    ExportTable(
      "abstracts",
      SourceAbstract.SchemaVersion,
      "hadoop-local",
      "source",
      local[SourceAbstract](a => (a.workId, a.source.toLowerCase(Locale.ROOT)))
    ),
    ExportTable(
      "orcid-profiles",
      SchemaVersions.OrcidProfile.current,
      "core",
      "source",
      core[OrcidProfile](p => (p.researcherId, "orcid"))
    ),
    ExportTable(
      "exact-matches",
      ExactMatch.SchemaVersion,
      "hadoop-local",
      "kind",
      local[ExactMatch](m => (s"${m.entityA}|${m.entityB}", m.kind.toLowerCase(Locale.ROOT)))
    ),
    ExportTable(
      "match-candidates",
      SchemaVersions.MatchCandidate.current,
      "core",
      "kind",
      core[MatchCandidate](c => (c.candidateKey, c.kind.wire))
    ),
    ExportTable(
      AffiliationsTable,
      SchemaVersions.AuthorAffiliation.current,
      "core",
      "source",
      core[AuthorAffiliation](a => (a.mentionId, lower(a.source))),
      Some("source-extras")
    )
  )

  /** Every exported table, input or derived. */
  val tableNames: Vector[String] = tables.map(_.name)

  /** The tables read from an input directory (one `scholarchain.hadoop.j09.input.<table>` each). */
  val inputTableNames: Vector[String] = tables.filter(_.derivedFrom.isEmpty).map(_.name)
  def table(name: String): ExportTable = tables.find(_.name == name).get

  /** Map-side counters of the `author-affiliations` derivation. */
  val affiliationCounters: Vector[String] = Vector(
    "AFFILIATION_RECORDS_DERIVED",
    "AFFILIATION_RECORDS_REJECTED",
    "AFFILIATION_MENTIONS_WITHOUT_AFFILIATION",
    "AFFILIATION_INSTITUTION_IDS_TRUNCATED",
    "AFFILIATION_RAW_AFFILIATIONS_TRUNCATED",
    "AFFILIATION_RAW_AFFILIATIONS_SHORTENED"
  )

  val mapSide: Vector[String] =
    Vector("MAP_ACCEPTED", "BLANK_LINES") ++ inputTableNames.map(t => s"INPUT_${Ctr.token(t)}") ++
      Vector(
        "REJECT_SCHEMA_FAILURE",
        "REJECT_SNAPSHOT_MISMATCH",
        "REJECT_OVERSIZE_RECORD",
        "REJECT_DUPLICATE_KEY_CONFLICT"
      ) ++ affiliationCounters
  val reduceSide: Vector[String] =
    Vector(
      "EXPORTED_RECORDS",
      "DUPLICATE_RECORDS",
      "CONFLICT_KEYS",
      "REJECT_DUPLICATE_KEY_CONFLICT"
    ) ++
      tableNames.map(t => s"EXPORTED_${Ctr.token(t)}")

  def main(args: Array[String]): Unit =
    sys.exit(ToolRunner.run(new Configuration(), new GraphCandidateExportJob, args))

  def settings(conf: Configuration): J09Settings =
    ChainSettings.orThrow(ChainSettings.j09(conf, inputTableNames))

  def run(conf: Configuration): Either[Vector[String], JobResult] =
    ChainSettings.j09(conf, inputTableNames).flatMap { s =>
      JobDriver.run(
        conf,
        s.stage,
        Name,
        () => ChainJob.requireInputs(conf, s.inputs),
        job =>
          ChainJob.configure(
            job,
            classOf[GraphCandidateExportJob],
            s.inputs,
            classOf[GraphCandidateExportMapper],
            classOf[GraphCandidateExportReducer]
          ),
        (job, fs, root) => {
          val c = job.getCounters.getGroup(ctr.group)
          val manifest = ujson.Obj(
            "schemaVersion" -> ManifestSchema,
            "runId" -> s.stage.runId,
            "snapshot" -> s.stage.snapshot,
            "recordSnapshots" -> ujson.Arr.from(s.snapshots.all.toVector.sorted.map(ujson.Str(_))),
            "format" -> "JSON lines, one record per line; codec per outputCodec",
            "tables" -> ujson.Arr.from(tables.map { t =>
              val o = ujson.Obj(
                "table" -> t.name,
                "path" -> s"$ExportDir/${t.name}",
                "schemaVersion" -> t.schemaVersion,
                "contract" -> t.contract,
                "partitionColumn" -> t.partitionColumn,
                "records" -> c.findCounter(s"EXPORTED_${Ctr.token(t.name)}").getValue.toDouble
              )
              t.derivedFrom.foreach(d => o("derivedFrom") = d)
              o
            }),
            "notExported" -> ujson.Obj(
              "match-decisions" -> "entity resolution has produced no MatchDecision yet (Phase 5 or later)"
            )
          )
          val path = CountersReport.write(
            fs,
            new Path(new Path(root, OutputLayout.ReportsDir), "export-manifest.json"),
            manifest
          )
          Vector(
            "inputs" -> ChainJob.inputsJson(conf, s.inputs),
            "exportManifest" -> ujson.Str(path.toString),
            "outputs" -> ujson.Arr.from(
              tables.map(t => ujson.Str(s"$ExportDir/${t.name}/${t.partitionColumn}=<value>"))
            )
          )
        }
      )
    }
}

final class GraphCandidateExportJob extends Configured with Tool {
  override def run(args: Array[String]): Int =
    StageTool.report(GraphCandidateExportJob.Name, GraphCandidateExportJob.run(getConf))
}

/** J09 mapper: one line of one table -> `R|<table>|<partition>|<record ID>` -> the line. */
final class GraphCandidateExportMapper extends RoutedLineMapper {
  import GraphCandidateExportJob.*

  protected def jobName: String = Name
  protected def producer: String = Producer
  protected def ctr: Ctr = GraphCandidateExportJob.ctr
  protected def mapSideCounters: Vector[String] = mapSide
  protected def init(conf: Configuration) = {
    val s = settings(conf)
    (s.stage, s.snapshots, s.inputs, 0)
  }

  private def snapshotOf(line: String): Option[String] =
    scala.util.Try(ujson.read(line)("provenance")("snapshot").str).toOption

  protected def mapLine(kind: String, offset: Long, line: String, ctx: Ctx): Unit =
    table(kind).parse(line) match {
      case Left(reasons) =>
        reject(ctx, kind, StageRejectReason.SchemaFailure, reasons, None, None, None, offset, line)
      case Right(_) if !snapshotOf(line).exists(snapshots.all.contains) =>
        reject(
          ctx,
          kind,
          StageRejectReason.SnapshotMismatch,
          Vector("record snapshot is not a run snapshot"),
          None,
          None,
          None,
          offset,
          line
        )
      case Right((id, partition)) =>
        ctr.inc(ctx, "MAP_ACCEPTED")
        emit(ctx, s"R|$kind|$partition|$id", line)
        if (kind == "source-extras") deriveAffiliations(offset, line, ctx)
    }

  /**
   * `author-affiliations`: one core record per mention entry with an affiliation, keyed by mention
   * ID, so the reducer deduplicates and detects conflicts as for every table. A record that fails
   * core validation is rejected under `table=author_affiliations` with the record as the excerpt.
   * The line has already parsed as `SourceWorkExtras` (the table parser), so the read succeeds.
   */
  private def deriveAffiliations(offset: Long, line: String, ctx: Ctx): Unit =
    ChainRecords.read[SourceWorkExtras](line).foreach { e =>
      val d = AffiliationExport.derive(e, stage.runId, Producer)
      ctr.inc(ctx, "AFFILIATION_MENTIONS_WITHOUT_AFFILIATION", d.withoutAffiliation)
      ctr.inc(ctx, "AFFILIATION_INSTITUTION_IDS_TRUNCATED", d.institutionIdsTruncated)
      ctr.inc(ctx, "AFFILIATION_RAW_AFFILIATIONS_TRUNCATED", d.rawAffiliationsTruncated)
      ctr.inc(ctx, "AFFILIATION_RAW_AFFILIATIONS_SHORTENED", d.rawAffiliationsShortened)
      val src = SourceType.fromWire(e.source)
      def rejectAffiliation(reasons: Vector[String], excerpt: String): Unit = {
        ctr.inc(ctx, "AFFILIATION_RECORDS_REJECTED")
        reject(
          ctx,
          AffiliationsTable,
          StageRejectReason.SchemaFailure,
          reasons,
          src,
          Option(e.sourceRecordId),
          Option(e.workId),
          offset,
          excerpt
        )
      }
      if (d.unusable.nonEmpty) rejectAffiliation(d.unusable, line)
      d.invalid.foreach { case (a, reasons) => rejectAffiliation(reasons, Wire.encode(a)) }
      d.records.foreach { a =>
        ctr.inc(ctx, "AFFILIATION_RECORDS_DERIVED")
        emit(ctx, s"R|$AffiliationsTable|${lower(a.source)}|${a.mentionId}", Wire.encode(a))
      }
    }
}

/**
 * J09 reducer: one record ID of one table; identical copies are duplicates, different are a
 * conflict.
 */
final class GraphCandidateExportReducer extends ChainReducer {
  import GraphCandidateExportJob.*

  protected def ctr: Ctr = GraphCandidateExportJob.ctr
  protected def reduceSideCounters: Vector[String] = reduceSide
  protected def init(conf: Configuration): StageSettings = settings(conf).stage
  override protected def rejectPartitionColumn: String = "table"

  protected def reduceKey(key: String, values: Vector[String], ctx: Ctx): Unit = {
    val parts = key.split('|')
    val (tableName, partition) = (parts(1), parts(2))
    val id = parts.drop(3).mkString("|")
    val distinct = values.distinct
    if (values.size > distinct.size)
      inc(ctx, "DUPLICATE_RECORDS", (values.size - distinct.size).toLong)
    if (distinct.size > 1) {
      inc(ctx, "CONFLICT_KEYS")
      distinct.foreach { v =>
        inc(ctx, "REJECT_DUPLICATE_KEY_CONFLICT")
        writeReject(
          ctx,
          tableName,
          StageRejects.build(
            Name,
            Producer,
            stage,
            StageRejectReason.DuplicateKeyConflict,
            Vector(s"${distinct.size} different records share $tableName ID $id"),
            None,
            None,
            Some(id),
            tableName,
            -1L,
            v
          )
        )
      }
    } else {
      inc(ctx, "EXPORTED_RECORDS")
      inc(ctx, s"EXPORTED_${Ctr.token(tableName)}")
      write(s"$ExportDir/$tableName/${table(tableName).partitionColumn}=$partition", distinct.head)
    }
  }
}
