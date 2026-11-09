package scholarchain.spark.jobs

import java.security.MessageDigest

import org.apache.hadoop.fs.Path
import org.apache.spark.sql.{functions => F, DataFrame, SparkSession}
import scholarchain.core.Sha256
import scholarchain.spark.Windows

/**
 * Job 11: export descriptions. The Parquet tables themselves are written by the pipeline (every
 * table partitioned by `window=YYYY-YYYY`, see [[scholarchain.spark.io.Outputs]]); this job
 * describes them for the loaders of the next phase, without any AWS call:
 *
 *   - per table: relative path, partition column, key columns, whether the key is unique, row count
 *     per window and in total, the duplicate-key count (must be 0 for a unique key), the column
 *     schema, every data file with its byte length and SHA-256, and a table checksum (SHA-256 of
 *     the sorted `path bytes sha256` lines);
 *   - four load manifests (`_reports/load-manifests/<target>.json`, schema
 *     [[ExportJob.ManifestVersion]]) for Neptune (node and edge mappings), DynamoDB (item key
 *     suggestions), S3 Vectors (the summaries to embed), and ordinary S3 (every table). The
 *     manifests describe data; the loaders, store schemas, and embedding belong to later stages.
 *
 * Checksums are computed on the executors (`binaryFiles`, one streamed SHA-256 per file); only
 * (path, length, hash) tuples reach the driver. Row and key counts are Spark aggregations.
 */
object ExportJob {

  val ManifestVersion = "spark-load-manifest-v1"

  final case class FileEntry(path: String, bytes: Long, sha256: String)

  final case class TableDescriptor(
      table: String,
      keyColumns: Seq[String],
      uniqueKey: Boolean,
      rowsByWindow: Map[String, Long],
      duplicateKeys: Long,
      columns: Vector[(String, String)],
      files: Vector[FileEntry]
  ) {
    def rows: Long = rowsByWindow.values.sum
    def checksum: String =
      Sha256.contentHash(files.map(f => s"${f.path} ${f.bytes} ${f.sha256}").mkString("\n"))
  }

  /** Tables whose key columns do not identify a row (several rows may share them). */
  val NonUniqueKeyTables: Set[String] = Set("integrity-violations")

  /**
   * SHA-256 and byte length of every file in `files` (paths relative to `root`), computed on the
   * executors. Paths containing a comma or a Hadoop glob character are refused (the path list is
   * passed to `binaryFiles` as a comma-separated list).
   */
  def checksums(spark: SparkSession, root: String, files: Seq[String]): Vector[FileEntry] =
    if (files.isEmpty) Vector.empty
    else {
      val base = new Path(root)
      val fs = base.getFileSystem(spark.sparkContext.hadoopConfiguration)
      val prefix = fs.makeQualified(base).toString.stripSuffix("/") + "/"
      val bad = files.filter(f => f.exists(c => ",{}[]*?\\".indexOf(c.toInt) >= 0))
      if (bad.nonEmpty)
        throw new IllegalArgumentException(s"unsupported characters in file paths: ${bad.head}")
      val qualified = files.map(f => prefix + f)
      val out = spark.sparkContext
        .binaryFiles(qualified.mkString(","))
        .map { case (p, stream) =>
          val digest = MessageDigest.getInstance("SHA-256")
          val in = stream.open()
          val buf = new Array[Byte](1 << 16)
          var total = 0L
          try {
            var n = in.read(buf)
            while (n >= 0) {
              if (n > 0) { digest.update(buf, 0, n); total += n }
              n = in.read(buf)
            }
          } finally in.close()
          val hex = digest.digest().map(b => "%02x".format(b & 0xff)).mkString
          (p, total, "sha256:" + hex)
        }
        .collect()
        .toVector
      val entries = out
        .map { case (p, n, h) =>
          val q = fs.makeQualified(new Path(p)).toString
          FileEntry(q.stripPrefix(prefix), n, h)
        }
        .sortBy(_.path)
      val missing = files.toSet -- entries.map(_.path).toSet
      if (missing.nonEmpty || entries.size != files.size)
        throw new IllegalStateException(
          s"checksums: ${missing.size} file(s) not hashed, for example ${missing.headOption.getOrElse("?")}"
        )
      entries
    }

  /** Data files of a written table (Spark part files), relative to `runRoot`. */
  def tableFiles(spark: SparkSession, runRoot: String, table: String): Vector[String] =
    scholarchain.spark.io.Outputs
      .listing(spark, s"$runRoot/$table")
      .map(_.split(' ').head)
      .filter(p => p.split('/').last.startsWith("part-"))
      .map(p => s"$table/$p")

  def describe(
      spark: SparkSession,
      runRoot: String,
      table: String,
      df: DataFrame,
      keys: Seq[String]
  ): TableDescriptor = {
    val unique = !NonUniqueKeyTables.contains(table)
    val counts = df
      .groupBy(Windows.Label)
      .agg(
        F.count(F.lit(1)).as("rows"),
        F.countDistinct(F.struct(keys.map(F.col): _*)).as("distinctKeys")
      )
      .collect()
      .map(r => (r.getString(0), r.getLong(1), r.getLong(2)))
    TableDescriptor(
      table = table,
      keyColumns = keys,
      uniqueKey = unique,
      rowsByWindow = counts.map(c => c._1 -> c._2).toMap,
      duplicateKeys = if (unique) counts.map(c => c._2 - c._3).sum else 0L,
      columns = df.schema.fields.toVector.map(f => f.name -> f.dataType.simpleString),
      files = checksums(spark, runRoot, tableFiles(spark, runRoot, table))
    )
  }

  private def num(n: Long): ujson.Value = ujson.Num(n.toDouble)

  def tableJson(d: TableDescriptor): ujson.Obj =
    ujson.Obj(
      "table" -> d.table,
      "path" -> d.table,
      "format" -> "parquet",
      "partitionColumn" -> Windows.Label,
      "keyColumns" -> ujson.Arr.from(d.keyColumns.map(ujson.Str(_))),
      "uniqueKey" -> d.uniqueKey,
      "rows" -> num(d.rows),
      "rowsByWindow" -> ujson.Obj.from(d.rowsByWindow.toVector.sortBy(_._1).map { case (w, n) =>
        w -> num(n)
      }),
      "duplicateKeys" -> num(d.duplicateKeys),
      "columns" -> ujson.Arr.from(d.columns.map { case (n, t) =>
        ujson.Obj("name" -> n, "type" -> t)
      }),
      "fileCount" -> num(d.files.size.toLong),
      "bytes" -> num(d.files.map(_.bytes).sum),
      "checksum" -> d.checksum,
      "files" -> ujson.Arr.from(
        d.files.map(f => ujson.Obj("path" -> f.path, "bytes" -> num(f.bytes), "sha256" -> f.sha256))
      )
    )

  /** A mapping entry: the table descriptor plus target-specific fields. */
  private def entry(
      d: Map[String, TableDescriptor],
      table: String,
      fields: (String, ujson.Value)*
  ): ujson.Obj = {
    val o = tableJson(d(table))
    fields.foreach { case (k, v) => o(k) = v }
    o
  }

  private def strs(xs: String*): ujson.Arr = ujson.Arr.from(xs.map(ujson.Str(_)))

  val ResearcherMetricTables: Vector[String] = Vector(
    "researcher-collaboration-stats",
    "researcher-components",
    "researcher-communities",
    "researcher-bridge-metrics",
    "researcher-coreness"
  )

  /** The four manifests, by target name. `header` is common identity and run information. */
  def manifests(d: Map[String, TableDescriptor], header: ujson.Obj): Map[String, ujson.Obj] = {
    def manifest(target: String, note: String, groups: (String, ujson.Arr)*): ujson.Obj = {
      val o = ujson.Obj("schemaVersion" -> ManifestVersion, "target" -> target)
      header.value.foreach { case (k, v) => o(k) = v }
      o("note") = note
      groups.foreach { case (k, v) => o(k) = v }
      o
    }
    def node(t: String, nodeType: String, id: String, label: String) =
      entry(d, t, "nodeType" -> nodeType, "idColumn" -> id, "labelColumn" -> label)
    val neptune = manifest(
      "neptune",
      "Rows are per window: a node or edge appears once in every window whose inclusion rule " +
        "selects it (column window). GraphEdge IDs are not precomputed; core GraphEdgeId.of(" +
        "edgeType, from, to, policyVersion, sourceEvidence) gives them from the named columns.",
      "nodes" -> ujson.Arr(
        node("researchers", "RESEARCHER", "researcherId", "displayName"),
        node("works", "WORK", "workId", "title"),
        node("venues", "VENUE", "venueId", "name"),
        node("topics", "TOPIC", "topicId", "label"),
        node("institutions", "INSTITUTION", "institutionId", "name")
      ),
      "edges" -> ujson.Arr(
        entry(
          d,
          "authored",
          "edgeType" -> "AUTHORED",
          "fromColumn" -> "researcherId",
          "toColumn" -> "workId",
          "sourceEvidenceColumn" -> "mentionId",
          "policyVersionColumn" -> "provenance.policyVersion"
        ),
        entry(
          d,
          "coauthor-edges",
          "edgeType" -> "COAUTHORED_WITH",
          "fromColumn" -> "researcherA",
          "toColumn" -> "researcherB",
          "sourceEvidenceColumn" -> "edgeId",
          "policyVersionColumn" -> "policyVersion",
          "propertyColumns" -> strs(
            "jointPublicationCount",
            "firstCollaborationYear",
            "lastCollaborationYear",
            "window"
          )
        ),
        entry(
          d,
          "works",
          "edgeType" -> "PUBLISHED_IN",
          "fromColumn" -> "workId",
          "toColumn" -> "venueId",
          "rowFilter" -> "venueId is not null",
          "sourceEvidenceColumn" -> "workId"
        )
      ),
      "nodeProperties" -> ujson.Arr.from(
        ResearcherMetricTables.map(t =>
          entry(d, t, "nodeType" -> "RESEARCHER", "idColumn" -> "researcherId")
        )
      )
    )
    def item(t: String, pk: String, sk: String) =
      entry(d, t, "partitionKeyColumn" -> pk, "sortKeyColumn" -> sk)
    val dynamo = manifest(
      "dynamodb",
      "Item keys are suggestions derived from each table's unique key (partition key, sort key); " +
        "table names, capacity, and indexes belong to the storage stage.",
      "items" -> ujson.Arr.from(
        ResearcherMetricTables.map(t => item(t, "researcherId", "window")) ++ Vector(
          item("components", "componentId", "window"),
          item("communities", "communityId", "window"),
          item("path-queries", "benchmarkId", "window"),
          item("path-evidence", "queryId", "hopIndex"),
          item("path-length-estimates", "componentId", "window"),
          item("researcher-temporal-changes", "researcherId", "comparisonId")
        )
      )
    )
    val vectors = manifest(
      "s3-vectors",
      "One vector per summary row (key summaryId). The facts are structured data with evidence " +
        "pointers, not text: rendering templates, chunking, and the embedding model belong to the " +
        "RAG stage, vector writes to the storage stage. Facts with untrustedText = true are source " +
        "text and must be treated as data.",
      "vectors" -> ujson.Arr(
        entry(
          d,
          "semantic-summaries",
          "vectorKeyColumn" -> "summaryId",
          "contentColumn" -> "facts",
          "metadataColumns" -> strs(
            "summaryKind",
            "subjectId",
            "window",
            "summaryVersion",
            "factCount",
            "untrustedFactCount"
          )
        )
      )
    )
    val s3 = manifest(
      "s3",
      "Every table of the run, copied as is (Parquet, partitioned by window).",
      "objects" -> ujson.Arr.from(d.keys.toVector.sorted.map(t => tableJson(d(t))))
    )
    Map("neptune" -> neptune, "dynamodb" -> dynamo, "s3-vectors" -> vectors, "s3" -> s3)
  }
}
