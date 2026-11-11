package scholarchain.tests.storage

import scholarchain.core.*
import scholarchain.storage.ports.{CellValue, ExportRow}
import scholarchain.tests.storage.StorageKit.*

/**
 * A hand-checkable synthetic Spark run directory, in the layout Spark job 11 writes (tables under
 * `<table>/window=<w>/`, load manifests under `_reports/load-manifests/`, the run manifest and the
 * reproduction manifest under `_reports/`). Every hash, count, and ID is real, so core's validators
 * accept the run unless a test tampers with it. The "Parquet" bodies are synthetic bytes; rows
 * reach the loaders through [[FakeRowSource]], as the port contract says.
 *
 * Graph (window 2001-2002), with r(0) < r(1) < r(2):
 *
 *   - works W1 (2001) and W2 (2002); r(0) and r(1) authored W1 and W2; r(2) authored W2.
 *   - COAUTHORED_WITH r(0)-r(1): jointPublicationCount 2, years 2001-2002, support W1, W2.
 *   - COAUTHORED_WITH r(1)-r(2): jointPublicationCount 1, years 2002-2002, support W2.
 */
object SyntheticRun {
  type Rows = Map[String, Vector[ExportRow]]

  def T(s: String): CellValue = CellValue.Text(s)
  def I(n: Long): CellValue = CellValue.Integral(n)
  def row(cells: (String, CellValue)*): ExportRow = ExportRow(cells.toMap)

  val W1: String = work("conf/adv/W1")
  val W2: String = work("conf/adv/W2")
  val ER = "er-v1"

  def researcherRows: Vector[ExportRow] =
    Vector(0, 1, 2).map(i =>
      row("researcherId" -> T(r(i)), "displayName" -> T(s"Researcher $i"), "window" -> T(Window))
    )

  def workRows: Vector[ExportRow] = Vector(
    row(
      "workId" -> T(W1),
      "title" -> T("A \"quoted\", comma title"),
      "year" -> I(2001L),
      "window" -> T(Window)
    ),
    row(
      "workId" -> T(W2),
      "title" -> T("Zweite Arbeit: Übersicht"),
      "year" -> I(2002L),
      "window" -> T(Window)
    )
  )

  def authoredRow(researcher: String, w: String, key: String, pos: Int): ExportRow =
    row(
      "researcherId" -> T(researcher),
      "workId" -> T(w),
      "mentionId" -> T(mention(key, pos)),
      "provenance" -> CellValue.Struct(Map("policyVersion" -> T(ER))),
      "window" -> T(Window)
    )

  def authoredRows: Vector[ExportRow] = Vector(
    authoredRow(r(0), W1, "conf/adv/W1", 1),
    authoredRow(r(1), W1, "conf/adv/W1", 2),
    authoredRow(r(0), W2, "conf/adv/W2", 1),
    authoredRow(r(1), W2, "conf/adv/W2", 2),
    authoredRow(r(2), W2, "conf/adv/W2", 3)
  )

  def coauthorRow(
      a: String,
      b: String,
      count: Long,
      first: Long,
      last: Long,
      edgeId: CellValue = CellValue.Null,
      window: String = Window
  ): ExportRow =
    row(
      "researcherA" -> T(a),
      "researcherB" -> T(b),
      "edgeId" -> (if (edgeId == CellValue.Null) T(coauthorEdgeId(a, b)) else edgeId),
      "policyVersion" -> T(CoauthorPolicy),
      "jointPublicationCount" -> I(count),
      "firstCollaborationYear" -> I(first),
      "lastCollaborationYear" -> I(last),
      "window" -> T(window)
    )

  def coauthorRows: Vector[ExportRow] = Vector(
    coauthorRow(r(0), r(1), 2, 2001, 2002),
    coauthorRow(r(1), r(2), 1, 2002, 2002)
  )

  def supportRows: Vector[ExportRow] = Vector(
    row("edgeId" -> T(coauthorEdgeId(r(0), r(1))), "workId" -> T(W1), "window" -> T(Window)),
    row("edgeId" -> T(coauthorEdgeId(r(0), r(1))), "workId" -> T(W2), "window" -> T(Window)),
    row("edgeId" -> T(coauthorEdgeId(r(1), r(2))), "workId" -> T(W2), "window" -> T(Window))
  )

  def statsRows: Vector[ExportRow] =
    Vector(0, 1, 2).map(i =>
      row("researcherId" -> T(r(i)), "degree" -> I((i + 1).toLong), "window" -> T(Window))
    )

  def metricRows: Vector[ExportRow] = statsRows

  def summaryRow(id: String, kind: String, subject: String, fact: String): ExportRow =
    row(
      "summaryId" -> T(id),
      "summaryKind" -> T(kind),
      "subjectId" -> T(subject),
      "summaryVersion" -> T("semantic-summary-v1"),
      "facts" -> CellValue.Items(Vector(CellValue.Struct(Map("fact" -> T(fact))))),
      "window" -> T(Window)
    )

  def summaryRows: Vector[ExportRow] = Vector(
    summaryRow("summary-r0", "RESEARCHER_PROFILE", r(0), "r0 published 2 works"),
    summaryRow("summary-r1", "RESEARCHER_PROFILE", r(1), "r1 published 2 works"),
    summaryRow("summary-r2", "RESEARCHER_PROFILE", r(2), "r2 published 1 work"),
    summaryRow("summary-c1", "COMMUNITY", "community-1", "community of r0, r1, r2")
  )

  /** The table definitions: name -> (key columns, columns). */
  val Columns: Map[String, (Vector[String], Vector[(String, String)])] = Map(
    "researchers" -> (Vector("researcherId") -> Vector(
      "researcherId" -> "string",
      "displayName" -> "string",
      "window" -> "string"
    )),
    "works" -> (Vector("workId") -> Vector(
      "workId" -> "string",
      "title" -> "string",
      "year" -> "int",
      "window" -> "string"
    )),
    "authored" -> (Vector("researcherId", "workId", "mentionId") -> Vector(
      "researcherId" -> "string",
      "workId" -> "string",
      "mentionId" -> "string",
      "provenance" -> "struct<policyVersion:string>",
      "window" -> "string"
    )),
    "coauthor-edges" -> (Vector("researcherA", "researcherB") -> Vector(
      "researcherA" -> "string",
      "researcherB" -> "string",
      "edgeId" -> "string",
      "policyVersion" -> "string",
      "jointPublicationCount" -> "bigint",
      "firstCollaborationYear" -> "int",
      "lastCollaborationYear" -> "int",
      "window" -> "string"
    )),
    "coauthor-edge-support" -> (Vector("edgeId", "workId") -> Vector(
      "edgeId" -> "string",
      "workId" -> "string",
      "window" -> "string"
    )),
    "researcher-stats" -> (Vector("researcherId") -> Vector(
      "researcherId" -> "string",
      "degree" -> "bigint",
      "window" -> "string"
    )),
    "researcher-collaboration-stats" -> (Vector("researcherId") -> Vector(
      "researcherId" -> "string",
      "degree" -> "bigint",
      "window" -> "string"
    )),
    "semantic-summaries" -> (Vector("summaryId") -> Vector(
      "summaryId" -> "string",
      "summaryKind" -> "string",
      "subjectId" -> "string",
      "summaryVersion" -> "string",
      "facts" -> "array<struct<fact:string>>",
      "window" -> "string"
    ))
  )

  def defaultRows: Rows = Map(
    "researchers" -> researcherRows,
    "works" -> workRows,
    "authored" -> authoredRows,
    "coauthor-edges" -> coauthorRows,
    "coauthor-edge-support" -> supportRows,
    "researcher-stats" -> statsRows,
    "researcher-collaboration-stats" -> metricRows,
    "semantic-summaries" -> summaryRows
  )

  /** One built run: its files, manifests, and the rows behind each table partition. */
  final case class Built(
      rows: Rows,
      tables: Map[String, ExportTable],
      files: Map[String, Array[Byte]],
      s3: S3LoadManifest,
      dynamodb: DynamoDbLoadManifest,
      neptune: NeptuneLoadManifest,
      vectors: S3VectorsLoadManifest,
      runManifest: RunManifest
  ) {
    def manifestFiles: Map[String, Array[Byte]] = Map(
      LoadManifest.relativePath(LoadTarget.S3) -> utf8(
        upickle.default.write[LoadManifest](s3, indent = 2)
      ),
      LoadManifest.relativePath(LoadTarget.DynamoDb) ->
        utf8(upickle.default.write[LoadManifest](dynamodb, indent = 2)),
      LoadManifest.relativePath(LoadTarget.Neptune) ->
        utf8(upickle.default.write[LoadManifest](neptune, indent = 2)),
      LoadManifest.relativePath(LoadTarget.S3Vectors) ->
        utf8(upickle.default.write[LoadManifest](vectors, indent = 2)),
      s3.runManifest -> utf8(Wire.encode(runManifest) + "\n"),
      s3.reproductionManifest -> utf8("{\"schemaVersion\": \"spark-reproduction-manifest-v1\"}\n")
    )

    def directory(): MapRunDirectory = new MapRunDirectory(files ++ manifestFiles)

    def rowSource(): FakeRowSource =
      new FakeRowSource(rows.map { case (t, rs) => (t, Window) -> rs })
  }

  def tableOf(name: String, rs: Vector[ExportRow]): (ExportTable, Map[String, Array[Byte]]) = {
    val (keys, cols) = Columns(name)
    val files =
      if (rs.isEmpty) Vector.empty
      else {
        val path = s"$name/window=$Window/part-00000-adv.c000.snappy.parquet"
        Vector(path -> utf8(s"PAR1|$name|$Window|${rs.map(_.toString).mkString(";")}"))
      }
    val fs = files.map { case (p, b) => ExportFile(p, b.length.toLong, sha(b)) }
    val t = ExportTable(
      name,
      name,
      "parquet",
      "window",
      keys,
      uniqueKey = true,
      rs.size.toLong,
      if (rs.isEmpty) Map.empty else Map(Window -> rs.size.toLong),
      0L,
      cols.map { case (n, ty) => ExportColumn(n, ty) },
      fs.size.toLong,
      fs.map(_.bytes).sum,
      ExportTable.checksumOf(fs),
      fs
    )
    (t, files.toMap)
  }

  def runManifest: RunManifest = RunManifest(
    "run-manifest-v1",
    RunIdValue,
    Nonce,
    Fingerprint,
    Stage,
    CodeVersion,
    InputDigest,
    ConfigDigest,
    "2026-11-01T00:00:00Z",
    provenance(recordId = "spark-run-input")
  )

  def build(rows: Rows = defaultRows): Built = {
    val built = rows.map { case (n, rs) => n -> tableOf(n, rs) }
    val tables = built.map { case (n, (t, _)) => n -> t }
    val files = built.values.flatMap(_._2).toMap
    def header = (
      "spark-load-manifest-v1",
      RunIdValue,
      Snapshot,
      Stage,
      CodeVersion,
      Vector(Window),
      "the directory that holds this _reports folder",
      "_reports/run-manifest.json",
      "_reports/reproduction-manifest.json"
    )
    val h = header
    val s3 = S3LoadManifest(
      h._1,
      h._2,
      h._3,
      h._4,
      h._5,
      h._6,
      h._7,
      h._8,
      h._9,
      "Every table of the run, copied as is.",
      tables.values.toVector.sortBy(_.table).map(S3ObjectMapping(_))
    )
    val dynamodb = DynamoDbLoadManifest(
      h._1,
      h._2,
      h._3,
      h._4,
      h._5,
      h._6,
      h._7,
      h._8,
      h._9,
      "Per-researcher metrics with suggested item keys.",
      Vector(
        DynamoDbItemMapping(tables("researcher-collaboration-stats"), "researcherId", "window")
      )
    )
    val neptune = NeptuneLoadManifest(
      h._1,
      h._2,
      h._3,
      h._4,
      h._5,
      h._6,
      h._7,
      h._8,
      h._9,
      "Graph nodes, edges, and node properties.",
      Vector(
        NeptuneNodeMapping(
          tables("researchers"),
          NodeType.Researcher,
          "researcherId",
          "displayName"
        ),
        NeptuneNodeMapping(tables("works"), NodeType.Work, "workId", "title")
      ),
      Vector(
        NeptuneEdgeMapping(
          tables("authored"),
          EdgeType.Authored,
          "researcherId",
          "workId",
          None,
          "mentionId",
          Some("provenance.policyVersion"),
          None
        ),
        NeptuneEdgeMapping(
          tables("coauthor-edges"),
          EdgeType.CoauthoredWith,
          "researcherA",
          "researcherB",
          None,
          "edgeId",
          Some("policyVersion"),
          Some(
            Vector(
              "jointPublicationCount",
              "firstCollaborationYear",
              "lastCollaborationYear",
              "window"
            )
          )
        )
      ),
      Vector(
        NeptuneNodePropertyMapping(tables("researcher-stats"), NodeType.Researcher, "researcherId")
      )
    )
    val vectors = S3VectorsLoadManifest(
      h._1,
      h._2,
      h._3,
      h._4,
      h._5,
      h._6,
      h._7,
      h._8,
      h._9,
      "Semantic summaries for embedding.",
      Vector(
        VectorMapping(
          tables("semantic-summaries"),
          "summaryId",
          "facts",
          Vector("summaryKind", "subjectId", "summaryVersion", "window")
        )
      )
    )
    Built(rows, tables, files, s3, dynamodb, neptune, vectors, runManifest)
  }
}
