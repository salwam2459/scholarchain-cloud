package scholarchain.spark.jobs

import java.security.MessageDigest

import org.apache.hadoop.fs.Path
import org.apache.spark.sql.{functions => F, DataFrame, SaveMode, SparkSession}
import scholarchain.core.{ExportFile, ExportTable, JsonLinesCopy, LoadManifest, Wire}
import scholarchain.spark.Windows

/**
 * Job 11: export descriptions. The Parquet tables themselves are written by the pipeline (every
 * table partitioned by `window=YYYY-YYYY`, see [[scholarchain.spark.io.Outputs]]); this job writes
 * a JSON Lines copy of every table and describes both for the loaders of the next phase, without
 * any AWS call:
 *
 *   - per table: relative path, partition column, key columns, whether the key is unique, row count
 *     per window and in total, the duplicate-key count (must be 0 for a unique key), the column
 *     schema, every data file with its byte length and SHA-256, and a table checksum (core
 *     `ExportTable.checksumOf`: SHA-256 of the sorted `path bytes sha256` lines);
 *   - per table, its JSON Lines copy (see [[ExportJob.writeJsonLines]]) with the same rows, its own
 *     files, hashes, and checksum (field `jsonLines`, the last table field);
 *   - four load manifests (`_reports/load-manifests/<target>.json`, schema
 *     [[ExportJob.ManifestVersion]], the core `LoadManifest` contract) for Neptune (node and edge
 *     mappings), DynamoDB (item keys, with the duplicate item-key count over the whole table), S3
 *     Vectors (the summaries to embed), and ordinary S3 (every table). The manifests describe data;
 *     the loaders, store schemas, and embedding belong to later stages. Every manifest is decoded
 *     and validated through the core contract before it is written.
 *
 * Checksums are computed on the executors (`binaryFiles`, one streamed SHA-256 per file); only
 * (path, length, hash) tuples reach the driver. Row and key counts are Spark aggregations.
 *
 * Partitioning and shuffles of the JSON Lines copy: per table and per window with rows, one hash
 * repartition to `output-partitions` by the table's key columns and a sort within partitions by the
 * same columns (deterministic file contents for the same rows), then one text-line count of the
 * written window directory (checked against the Parquet window count).
 */
object ExportJob {

  val ManifestVersion = "spark-load-manifest-v2"

  /** Root of the JSON Lines copies, relative to the run directory: `jsonl/<table>/window=<w>/`. */
  val JsonLinesRoot = "jsonl"

  final case class FileEntry(path: String, bytes: Long, sha256: String)

  private def checksumOf(files: Vector[FileEntry]): String =
    ExportTable.checksumOf(files.map(f => ExportFile(f.path, f.bytes, f.sha256)))

  /** The JSON Lines copy of a table: relative path, rows per window (as Parquet), its files. */
  final case class JsonLinesDescriptor(
      path: String,
      rowsByWindow: Map[String, Long],
      files: Vector[FileEntry]
  ) {
    def rows: Long = rowsByWindow.values.sum
    def checksum: String = checksumOf(files)
  }

  final case class TableDescriptor(
      table: String,
      keyColumns: Seq[String],
      uniqueKey: Boolean,
      rowsByWindow: Map[String, Long],
      duplicateKeys: Long,
      columns: Vector[(String, String)],
      files: Vector[FileEntry],
      jsonLines: JsonLinesDescriptor
  ) {
    def rows: Long = rowsByWindow.values.sum
    def checksum: String = checksumOf(files)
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

  /** The JSON Lines copy path of a table, relative to the run directory. */
  def jsonLinesPath(table: String): String = s"$JsonLinesRoot/$table"

  /**
   * Writes the JSON Lines copy of `df` (a written table, read back from its Parquet files) to
   * `<runRoot>/jsonl/<table>/window=<w>/part-*.json`, one directory per window with rows, and
   * describes it.
   *
   * Format: Spark's JSON writer, UTF-8 without a byte order mark, one object per row, every line
   * ended by `\n`, no compression. Each object has one member per column of `df` in schema order,
   * the `window` column included (each window is written separately, not with `partitionBy`, so the
   * column stays in the row); nulls are explicit (`ignoreNullFields = false`, also inside structs);
   * structs are nested objects, arrays JSON arrays.
   *
   * Check: the number of lines written for each window equals the Parquet row count of the window,
   * or the job fails. Only `part-` files are listed (no `_SUCCESS`, no `.crc`).
   */
  def writeJsonLines(
      spark: SparkSession,
      runRoot: String,
      table: String,
      df: DataFrame,
      keys: Seq[String],
      rowsByWindow: Map[String, Long],
      partitions: Int
  ): JsonLinesDescriptor = {
    val rel = jsonLinesPath(table)
    val windows = rowsByWindow.toVector.filter(_._2 > 0).map(_._1).sorted
    val cols = keys.map(F.col)
    windows.foreach { w =>
      val dir = s"$runRoot/$rel/${Windows.Label}=$w"
      df.where(F.col(Windows.Label) === w)
        .repartition(partitions, cols: _*)
        .sortWithinPartitions(cols: _*)
        .write
        .mode(SaveMode.ErrorIfExists)
        .option("ignoreNullFields", "false")
        .option("compression", "none")
        .option("lineSep", "\n")
        .json(dir)
      val lines = spark.read.text(dir).count()
      if (lines != rowsByWindow(w))
        throw new IllegalStateException(
          s"JSON Lines copy of $table, window $w: $lines lines != ${rowsByWindow(w)} Parquet rows"
        )
    }
    val files =
      if (windows.isEmpty) Vector.empty[FileEntry]
      else checksums(spark, runRoot, tableFiles(spark, runRoot, rel))
    JsonLinesDescriptor(rel, rowsByWindow, files)
  }

  def describe(
      spark: SparkSession,
      runRoot: String,
      table: String,
      df: DataFrame,
      keys: Seq[String],
      jsonPartitions: Int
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
    val rowsByWindow = counts.map(c => c._1 -> c._2).toMap
    TableDescriptor(
      table = table,
      keyColumns = keys,
      uniqueKey = unique,
      rowsByWindow = rowsByWindow,
      duplicateKeys = if (unique) counts.map(c => c._2 - c._3).sum else 0L,
      columns = df.schema.fields.toVector.map(f => f.name -> f.dataType.simpleString),
      files = checksums(spark, runRoot, tableFiles(spark, runRoot, table)),
      jsonLines = writeJsonLines(spark, runRoot, table, df, keys, rowsByWindow, jsonPartitions)
    )
  }

  /** A DynamoDB item key: partition key and sort key columns of a table. */
  final case class ItemKey(table: String, partitionKey: String, sortKey: String)

  val ResearcherMetricTables: Vector[String] = Vector(
    "researcher-collaboration-stats",
    "researcher-components",
    "researcher-communities",
    "researcher-bridge-metrics",
    "researcher-coreness"
  )

  /**
   * The Neptune node-property tables of RESEARCHER nodes: the flat metric tables
   * ([[ServingExport.FlatResearcherTables]]: scalar, prefixed columns; Phase 9, because the
   * analytic metric tables have struct and array columns and share property names) and the identity
   * table ([[ResearcherIdentityExport]], scalar columns only). Each has one row per researcher and
   * window, and no property name appears in two of them (checked by [[manifests]]).
   */
  val ResearcherPropertyTables: Vector[String] =
    ServingExport.FlatResearcherTables :+ ResearcherIdentityExport.Table

  /**
   * The DynamoDB item keys. Each (partition key, sort key) pair is unique over the whole table, all
   * windows together:
   *
   *   - a table whose unique key is one column K within each window (the flat researcher metric
   *     tables `researcherId`, components, communities, path-queries `queryId`, path-evidence
   *     `hopId`, path-length-estimates): item key (K, window), unique because K is unique per
   *     window;
   *   - `cross-community-edges`: item key (edgeId, window); the edge ID is core `CoauthorEdgeId`,
   *     unique per window (it is derived from the pair, the window, and the policy), so the pair is
   *     unique over the table; the declared key (researcherA, researcherB) per window is the same
   *     row identity;
   *   - `coauthor-edge-support`: item key (edgeId, workId), unique over the table because an edge
   *     ID belongs to one window and its supporting works are distinct (declared key (edgeId,
   *     workId) per window);
   *   - `researcher-metric-rankings`: item key (rankingKey, rank) with rankingKey =
   *     `<metric>#<window>` and rank the unique position 1..K ([[ServingExport.rankings]]);
   *   - `researcher-temporal-changes` (unique key comparisonId, researcherId, window): item key
   *     (researcherId, comparisonWindowKey) with comparisonWindowKey = `<comparisonId>#<window>`,
   *     see [[TemporalJob.ItemSortKey]].
   *
   * The pipeline counts duplicate item keys per table over all windows
   * ([[ExportJob.itemKeyDuplicates]]) and writes the count as `duplicateItemKeys`; core rejects a
   * manifest where it is not 0.
   */
  val DynamoItems: Vector[ItemKey] =
    ServingExport.FlatResearcherTables.map(t => ItemKey(t, "researcherId", Windows.Label)) ++
      Vector(
        ItemKey("components", "componentId", Windows.Label),
        ItemKey("communities", "communityId", Windows.Label),
        ItemKey("cross-community-edges", "edgeId", Windows.Label),
        ItemKey(CoauthorGraphJob.SupportTable, "edgeId", "workId"),
        ItemKey(ServingExport.RankingsTable, ServingExport.RankingKeyColumn, "rank"),
        ItemKey("path-queries", "queryId", Windows.Label),
        ItemKey("path-evidence", "hopId", Windows.Label),
        ItemKey("path-length-estimates", "componentId", Windows.Label),
        ItemKey("researcher-temporal-changes", "researcherId", TemporalJob.ItemSortKey)
      )

  /**
   * Fails unless the RESEARCHER node-property tables can be loaded together: scalar columns, valid
   * unreserved names, and no property name in two tables ([[ServingExport.nodePropertyProblems]]).
   */
  def requireLoadableNodeProperties(d: Map[String, TableDescriptor]): Unit = {
    val problems = ServingExport.nodePropertyProblems(
      ResearcherPropertyTables.map(t => t -> d(t).columns),
      "researcherId",
      Windows.Label
    )
    if (problems.nonEmpty)
      throw new IllegalStateException(
        "RESEARCHER node-property tables cannot be loaded together: " + problems.mkString("; ")
      )
  }

  /**
   * Rows minus distinct (partitionKey, sortKey) pairs over the whole table, all windows together
   * (one aggregation; 0 means no two rows share an item key).
   */
  def itemKeyDuplicates(df: DataFrame, partitionKey: String, sortKey: String): Long = {
    val r = df
      .agg(
        F.count(F.lit(1)).as("rows"),
        F.countDistinct(F.struct(F.col(partitionKey), F.col(sortKey))).as("distinctItemKeys")
      )
      .head()
    r.getLong(0) - r.getLong(1)
  }

  /**
   * The PUBLISHED_IN policy version column of `works`: the work's provenance policy version (the
   * upstream WorkRecord's, see [[CanonicalAuthorshipJob]]).
   */
  val PublishedInPolicyVersionColumn = "provenance.policyVersion"
  val PublishedInRowFilter = "venueId is not null"

  /** PUBLISHED_IN rows (works with a venue) whose policy version is null. Must be 0 to load. */
  def publishedInWithoutPolicyVersion(works: DataFrame): Long =
    works.where(PublishedInRowFilter).where(F.col(PublishedInPolicyVersionColumn).isNull).count()

  private def num(n: Long): ujson.Value = ujson.Num(n.toDouble)

  private def filesJson(files: Vector[FileEntry]): ujson.Arr =
    ujson.Arr.from(
      files.map(f => ujson.Obj("path" -> f.path, "bytes" -> num(f.bytes), "sha256" -> f.sha256))
    )

  private def windowCounts(m: Map[String, Long]): ujson.Obj =
    ujson.Obj.from(m.toVector.sortBy(_._1).map { case (w, n) => w -> num(n) })

  /** The `jsonLines` object (core `JsonLinesCopy`, fields in wire order). */
  def jsonLinesJson(j: JsonLinesDescriptor): ujson.Obj =
    ujson.Obj(
      "format" -> JsonLinesCopy.Format,
      "path" -> j.path,
      "rows" -> num(j.rows),
      "rowsByWindow" -> windowCounts(j.rowsByWindow),
      "fileCount" -> num(j.files.size.toLong),
      "bytes" -> num(j.files.map(_.bytes).sum),
      "checksum" -> j.checksum,
      "files" -> filesJson(j.files)
    )

  def tableJson(d: TableDescriptor): ujson.Obj =
    ujson.Obj(
      "table" -> d.table,
      "path" -> d.table,
      "format" -> "parquet",
      "partitionColumn" -> Windows.Label,
      "keyColumns" -> ujson.Arr.from(d.keyColumns.map(ujson.Str(_))),
      "uniqueKey" -> d.uniqueKey,
      "rows" -> num(d.rows),
      "rowsByWindow" -> windowCounts(d.rowsByWindow),
      "duplicateKeys" -> num(d.duplicateKeys),
      "columns" -> ujson.Arr.from(d.columns.map { case (n, t) =>
        ujson.Obj("name" -> n, "type" -> t)
      }),
      "fileCount" -> num(d.files.size.toLong),
      "bytes" -> num(d.files.map(_.bytes).sum),
      "checksum" -> d.checksum,
      "files" -> filesJson(d.files),
      "jsonLines" -> jsonLinesJson(d.jsonLines)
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

  /**
   * The four manifests, by target name. `header` is common identity and run information;
   * `itemDuplicates` is [[itemKeyDuplicates]] per table of [[DynamoItems]].
   */
  def manifests(
      d: Map[String, TableDescriptor],
      header: ujson.Obj,
      itemDuplicates: Map[String, Long]
  ): Map[String, ujson.Obj] = {
    requireLoadableNodeProperties(d)
    def manifest(target: String, note: String, groups: (String, ujson.Arr)*): ujson.Obj = {
      val o = ujson.Obj("schemaVersion" -> ManifestVersion, "target" -> target)
      header.value.foreach { case (k, v) => o(k) = v }
      o("note") = note
      groups.foreach { case (k, v) => o(k) = v }
      o
    }
    def node(t: String, nodeType: String, id: String, label: String) =
      entry(d, t, "nodeType" -> nodeType, "idColumn" -> id, "labelColumn" -> label)
    val identityNote = s"${ResearcherIdentityExport.Table} (schema " +
      s"${ResearcherIdentityExport.SchemaVersion}) holds only scalar columns; its list properties " +
      "externalIds ([{scheme, value}] sorted by scheme then value), reasonCodes (sorted strings), " +
      "affiliationInstitutions ([{institutionId, name or null}] sorted by institutionId), " +
      "affiliationRawStrings (sorted strings of raw-only affiliation records; untrusted source " +
      "text, data only), and provenanceDerivedFrom (run IDs in recorded order) are compact JSON " +
      s"array strings (${ResearcherIdentityExport.ListEncoding}), bounded by identity-export " +
      "settings, with full counts and truncation flags in externalIdCount, " +
      "externalIdsTruncated, reasonCodeCount, reasonCodesTruncated, " +
      "affiliationInstitutionCount, affiliationInstitutionsTruncated, " +
      "affiliationRawStringCount, affiliationRawStringsTruncated. Affiliations are " +
      "disambiguation context only, never identity evidence. "
    val flatNote = "The RESEARCHER metric properties come from the flat tables " +
      ServingExport.FlatTables
        .map(t => s"${t.table} (schema ${t.schemaVersion}, prefix ${t.prefix})")
        .mkString(", ") +
      ": one row per row of the analytic table of the same name without -flat, values copied " +
      "exactly, every column scalar and prefixed so that no property name repeats across the " +
      "node-property tables; provenance flattened to <prefix>provenance* string columns " +
      s"(<prefix>provenanceDerivedFrom a ${ServingExport.ListEncoding} array of run IDs); " +
      "stats_maximumCoauthorsWorkIds is a " + ServingExport.ListEncoding + " array of work IDs " +
      "(ascending, at most max-responsible-work-ids) with stats_maximumCoauthorsWorkCount (all " +
      "works reaching M_r) and stats_maximumCoauthorsWorkIdsTruncated; window (the partition " +
      "column) is the only window column. "
    val copies = "Every table also has a JSON Lines copy (field jsonLines: same rows, one object " +
      "per row with every column including window, explicit nulls) under jsonl/<table>/."
    val neptune = manifest(
      "neptune",
      "Rows are per window: a node or edge appears once in every window whose inclusion rule " +
        "selects it (column window). GraphEdge IDs are not precomputed; core GraphEdgeId.of(" +
        "edgeType, from, to, policyVersion, sourceEvidence) gives them from the named columns. " +
        "PUBLISHED_IN takes its policy version from the work's provenance (the upstream Hadoop " +
        "normalization policy that produced the work and its venue link). " + flatNote +
        identityNote + copies,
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
          "rowFilter" -> PublishedInRowFilter,
          "sourceEvidenceColumn" -> "workId",
          "policyVersionColumn" -> PublishedInPolicyVersionColumn
        )
      ),
      "nodeProperties" -> ujson.Arr.from(
        ResearcherPropertyTables.map(t =>
          entry(d, t, "nodeType" -> "RESEARCHER", "idColumn" -> "researcherId")
        )
      )
    )
    def item(k: ItemKey) =
      entry(
        d,
        k.table,
        "partitionKeyColumn" -> k.partitionKey,
        "sortKeyColumn" -> k.sortKey,
        "duplicateItemKeys" -> num(
          itemDuplicates.getOrElse(
            k.table,
            throw new IllegalArgumentException(s"no item-key duplicate count for ${k.table}")
          )
        )
      )
    val dynamo = manifest(
      "dynamodb",
      "Item keys (partition key, sort key) are unique over the whole table, all windows together " +
        "(duplicateItemKeys = rows - distinct item keys = 0); researcher-temporal-changes uses " +
        "comparisonWindowKey = <comparisonId>#<window>; cross-community-edges uses (edgeId, " +
        "window), coauthor-edge-support (edgeId, workId; edge IDs are per window), and " +
        s"${ServingExport.RankingsTable} (rankingKey = <metric>#<window>, rank). " +
        "Researcher metrics are the -flat tables (scalar columns, values copied exactly, see the " +
        "neptune manifest note). " + s"${ServingExport.RankingsTable} (schema " +
        s"${ServingExport.RankingsSchemaVersion}): for every core researcher-level metric and " +
        "window, the first topK researchers by value descending then researcherId ascending; " +
        "value is the core MetricValue canonical form (exact), valueLong or valueDouble the " +
        "typed value; ties are explicit (competitionRank = 1 + researchers with a greater value, " +
        "tieCount = researchers with this value, tieExtendsBeyondTopK when the tie is cut); " +
        "rankedCount counts researchers with a non-null value; BRIDGE_SCORE ranks " +
        "researcher-bridge-metrics.participationCoefficient (sourceTable and sourceColumn name " +
        s"the value of every row). ${CoauthorGraphJob.SupportTable} (schema " +
        s"${CoauthorGraphJob.SupportSchemaVersion}) carries the supporting work's year and title " +
        "(untrusted source text, data only). Grouping columns for secondary indexes: " +
        "community_communityId (members), communityA and communityB (cross-community edges and " +
        "neighbouring communities). Table names, capacity, and indexes belong to the storage " +
        "stage. " + copies,
      "items" -> ujson.Arr.from(DynamoItems.map(item))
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
      "Every table of the run, copied as is (Parquet, partitioned by window). " + copies,
      "objects" -> ujson.Arr.from(d.keys.toVector.sorted.map(t => tableJson(d(t))))
    )
    Map("neptune" -> neptune, "dynamodb" -> dynamo, "s3-vectors" -> vectors, "s3" -> s3)
  }

  /**
   * Decodes and validates every manifest through the core `LoadManifest` contract (the reader the
   * loaders use) and fails on any error, so an invalid manifest is never written.
   */
  def validateManifests(ms: Map[String, ujson.Obj]): Unit =
    ms.toVector.sortBy(_._1).foreach { case (target, m) =>
      Wire.decode[LoadManifest](ujson.write(m)) match {
        case Left(errors) =>
          throw new IllegalStateException(
            s"load manifest $target fails the core contract: " +
              errors.take(10).map(e => s"${e.path} ${e.message}").mkString("; ")
          )
        case Right(decoded) =>
          if (decoded.target.wire != target)
            throw new IllegalStateException(s"load manifest $target decodes as ${decoded.target}")
      }
    }
}
