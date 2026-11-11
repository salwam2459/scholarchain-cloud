package scholarchain.storage.fakes

import scala.collection.mutable

import scholarchain.core._
import scholarchain.storage.ports._

/** Rows held in memory, by (table name, window). Records every read. */
final class InMemoryRowSource(val tables: Map[(String, String), Vector[ExportRow]])
    extends ExportRowSource {
  val reads: mutable.Buffer[(String, String)] = mutable.Buffer.empty
  def rows(
      run: RunDirectory,
      table: ExportTable,
      window: String,
      maxRows: Int
  ): Either[StorageError, Vector[ExportRow]] = {
    reads += ((table.table, window))
    val rs = tables.getOrElse((table.table, window), Vector.empty)
    if (rs.size > maxRows)
      Left(StorageError.Permanent("rows", s"${table.table}/$window has more than $maxRows rows"))
    else Right(rs)
  }
}

/**
 * A small collaboration graph with real core IDs, as the Spark export would describe it.
 *
 * Works: W1 (2001, authors A and B), W2 (2002, A, B, C), W3 (2003, C, D). Windows 2001-2002,
 * 2003-2004, and 2001-2004. Coauthor edges: A-B (2 works), A-C, B-C (W2), C-D (W3).
 */
object GraphFixtures {
  private def ok[A](e: Either[String, A]): A =
    e.fold(m => throw new IllegalStateException(m), identity)

  val CoauthorPolicy = "coauthor-v1"
  val ErPolicy = "er-v1+identity-v1"
  val SupportTable = "coauthor-edge-support"

  val A: String = ok(ResearcherId.orcid("0000-0000-0000-001X"))
  val B: String = ok(ResearcherId.orcid("0000-0000-0000-0028"))
  val C: String = ok(ResearcherId.orcid("0000-0000-0000-0036"))
  val D: String = ok(ResearcherId.orcid("0000-0000-0000-0044"))
  val E: String = ok(ResearcherId.orcid("0000-0000-0000-0052"))
  val W1: String = ok(WorkId.of(WorkIdNamespace.Doi, "10.0000/synthetic.work.1"))
  val W2: String = ok(WorkId.of(WorkIdNamespace.Doi, "10.0000/synthetic.work.2"))
  val W3: String = ok(WorkId.of(WorkIdNamespace.Doi, "10.0000/synthetic.work.3"))
  val V1: String = ok(EntityKeyId.of(IdNamespace.Venue, "dblp-venue", "conf/synthetic"))

  val Windows: Vector[String] = Vector("2001-2002", "2003-2004", "2001-2004")

  val names: Map[String, String] =
    Map(A -> "Ada \"A\" Example", B -> "Bo, B.", C -> "Cy C", D -> "Di D")
  val workInfo: Map[String, (String, Int, Vector[String])] = Map(
    W1 -> ("Graphs, \"Quoted\"", 2001, Vector(A, B)),
    W2 -> ("Second work", 2002, Vector(A, B, C)),
    W3 -> ("Third work", 2003, Vector(C, D))
  )

  def mention(work: String, position: Int): String =
    ok(MentionId.of(SourceType.Dblp, s"synthetic/${work.takeRight(1)}", position))

  def windowOf(w: String): TimeWindow = ok(TimeWindow.parse(w))

  def coauthorEdgeId(a: String, b: String, w: String, policy: String = CoauthorPolicy): String =
    ok(CoauthorEdgeId.of(a, b, windowOf(w), policy))

  private def t(s: String) = CellValue.Text(s)
  private def i(n: Long) = CellValue.Integral(n)

  def worksIn(w: String): Vector[String] =
    workInfo.toVector.filter { case (_, (_, y, _)) => windowOf(w).contains(y) }.map(_._1).sorted

  def researchersIn(w: String): Vector[String] =
    worksIn(w).flatMap(x => workInfo(x)._3).distinct.sorted

  /** Coauthor pairs of a window: (A, B) canonical -> supporting works. */
  def pairsIn(w: String): Vector[((String, String), Vector[String])] =
    worksIn(w)
      .flatMap { x =>
        val as = workInfo(x)._3.sorted
        for { (a, ia) <- as.zipWithIndex; b <- as.drop(ia + 1) } yield (a, b) -> x
      }
      .groupBy(_._1)
      .toVector
      .sortBy(_._1)
      .map { case (k, v) => k -> v.map(_._2).sorted }

  def researcherRow(id: String, w: String): ExportRow =
    ExportRow(Map("researcherId" -> t(id), "displayName" -> t(names(id)), "window" -> t(w)))

  def workRow(id: String, w: String): ExportRow = {
    val (title, year, _) = workInfo(id)
    ExportRow(
      Map(
        "workId" -> t(id),
        "title" -> t(title),
        "year" -> i(year.toLong),
        "venueId" -> t(V1),
        "provenance" -> CellValue.Struct(Map("policyVersion" -> t(ErPolicy))),
        "window" -> t(w)
      )
    )
  }

  def venueRow(w: String): ExportRow =
    ExportRow(Map("venueId" -> t(V1), "name" -> t("Synthetic Conf"), "window" -> t(w)))

  def authoredRow(r: String, work: String, w: String): ExportRow =
    ExportRow(
      Map(
        "researcherId" -> t(r),
        "workId" -> t(work),
        "mentionId" -> t(mention(work, workInfo(work)._3.indexOf(r) + 1)),
        "provenance" -> CellValue.Struct(Map("policyVersion" -> t(ErPolicy))),
        "window" -> t(w)
      )
    )

  def coauthorRow(a: String, b: String, works: Vector[String], w: String): ExportRow = {
    val years = works.map(workInfo(_)._2)
    ExportRow(
      Map(
        "edgeId" -> t(coauthorEdgeId(a, b, w)),
        "researcherA" -> t(a),
        "researcherB" -> t(b),
        "jointPublicationCount" -> i(works.size.toLong),
        "firstCollaborationYear" -> i(years.min.toLong),
        "lastCollaborationYear" -> i(years.max.toLong),
        "policyVersion" -> t(CoauthorPolicy),
        "window" -> t(w)
      )
    )
  }

  def supportRow(edgeId: String, work: String, w: String): ExportRow =
    ExportRow(Map("edgeId" -> t(edgeId), "workId" -> t(work), "window" -> t(w)))

  def statsRow(id: String, w: String): ExportRow =
    ExportRow(
      Map(
        "researcherId" -> t(id),
        "publicationCount" -> i(workInfo.values.count(_._3.contains(id)).toLong),
        "coreness" -> i(1L),
        "participationCoefficient" -> CellValue.Decimal(0.25),
        "window" -> t(w)
      )
    )

  /** The rows of every table, by (table, window). */
  def rows(windows: Vector[String] = Windows): Map[(String, String), Vector[ExportRow]] =
    windows.flatMap { w =>
      val pairs = pairsIn(w)
      Vector(
        ("researchers", w) -> researchersIn(w).map(researcherRow(_, w)),
        ("works", w) -> worksIn(w).map(workRow(_, w)),
        ("venues", w) -> Vector(venueRow(w)),
        ("authored", w) -> worksIn(w).flatMap(x => workInfo(x)._3.map(authoredRow(_, x, w))),
        ("coauthor-edges", w) -> pairs.map { case ((a, b), ws) => coauthorRow(a, b, ws, w) },
        (SupportTable, w) -> pairs.flatMap { case ((a, b), ws) =>
          ws.map(supportRow(coauthorEdgeId(a, b, w), _, w))
        },
        ("researcher-collaboration-stats", w) -> researchersIn(w).map(statsRow(_, w))
      )
    }.toMap

  def columns(spec: (String, String)*): Vector[ExportColumn] =
    spec.toVector.map { case (n, ty) => ExportColumn(n, ty) }

  val TableColumns: Map[String, (Vector[String], Vector[ExportColumn])] = Map(
    "researchers" -> (
      Vector("researcherId"),
      columns(
        "researcherId" -> "string",
        "displayName" -> "string",
        "window" -> "string"
      )
    ),
    "works" -> (
      Vector("workId"),
      columns(
        "workId" -> "string",
        "title" -> "string",
        "year" -> "int",
        "venueId" -> "string",
        "provenance" -> "struct<policyVersion:string>",
        "window" -> "string"
      )
    ),
    "venues" -> (
      Vector("venueId"),
      columns(
        "venueId" -> "string",
        "name" -> "string",
        "window" -> "string"
      )
    ),
    "authored" -> (
      Vector("researcherId", "workId", "mentionId"),
      columns(
        "researcherId" -> "string",
        "workId" -> "string",
        "mentionId" -> "string",
        "provenance" -> "struct<policyVersion:string>",
        "window" -> "string"
      )
    ),
    "coauthor-edges" -> (
      Vector("researcherA", "researcherB"),
      columns(
        "edgeId" -> "string",
        "researcherA" -> "string",
        "researcherB" -> "string",
        "jointPublicationCount" -> "bigint",
        "firstCollaborationYear" -> "int",
        "lastCollaborationYear" -> "int",
        "policyVersion" -> "string",
        "window" -> "string"
      )
    ),
    SupportTable -> (
      Vector("edgeId", "workId"),
      columns(
        "edgeId" -> "string",
        "workId" -> "string",
        "window" -> "string"
      )
    ),
    "researcher-collaboration-stats" -> (
      Vector("researcherId"),
      columns(
        "researcherId" -> "string",
        "publicationCount" -> "bigint",
        "coreness" -> "int",
        "participationCoefficient" -> "double",
        "window" -> "string"
      )
    )
  )

  /** An ExportTable whose files (one stand-in body per window) and counts match `rows`. */
  def table(
      name: String,
      rows: Map[(String, String), Vector[ExportRow]],
      windows: Vector[String],
      files: mutable.Map[String, Array[Byte]]
  ): ExportTable = {
    val (keys, cols) = TableColumns(name)
    val counts = windows.map(w => w -> rows.getOrElse((name, w), Vector.empty).size.toLong).toMap
    val exportFiles = windows.zipWithIndex
      .filter { case (w, _) => counts(w) > 0 }
      .map { case (w, ix) =>
        val body = TestSupport.utf8(s"$name rows of $w (${counts(w)})")
        val p = s"$name/window=$w/part-0000$ix-00000000-0000-0000-0000-000000000000.c000.parquet"
        files(p) = body
        ExportFile(p, body.length.toLong, TestSupport.sha(body))
      }
      .sortBy(_.path)
    ExportTable(
      table = name,
      path = name,
      format = "parquet",
      partitionColumn = "window",
      keyColumns = keys,
      uniqueKey = true,
      rows = counts.values.sum,
      rowsByWindow = counts,
      duplicateKeys = 0,
      columns = cols,
      fileCount = exportFiles.size.toLong,
      bytes = exportFiles.map(_.bytes).sum,
      checksum = ExportTable.checksumOf(exportFiles),
      files = exportFiles
    )
  }

  final case class Built(
      manifest: NeptuneLoadManifest,
      s3Manifest: Option[S3LoadManifest],
      files: Map[String, Array[Byte]],
      rows: Map[(String, String), Vector[ExportRow]]
  ) {
    def directory(): InMemoryRunDirectory = {
      val m = mutable.LinkedHashMap.empty[String, Array[Byte]]
      files.foreach { case (k, v) => m(k) = v.clone() }
      m(LoadManifest.relativePath(LoadTarget.Neptune)) =
        TestSupport.utf8(upickle.default.write[LoadManifest](manifest, indent = 2))
      s3Manifest.foreach(s =>
        m(LoadManifest.relativePath(LoadTarget.S3)) =
          TestSupport.utf8(upickle.default.write[LoadManifest](s, indent = 2))
      )
      m(manifest.runManifest) =
        TestSupport.utf8(Wire.encode(SparkRunFixture.build().runManifest) + "\n")
      new InMemoryRunDirectory(m)
    }
    def rowSource(): InMemoryRowSource = new InMemoryRowSource(rows)
    def supportTable: Option[ExportTable] =
      s3Manifest.flatMap(_.objects.map(_.table).find(_.table == SupportTable))
  }

  /**
   * The Neptune manifest (and the S3 manifest that lists the support table) for `rows`.
   * `publishedIn` adds Spark's PUBLISHED_IN mapping, which has no policy-version column.
   */
  def build(
      rows: Map[(String, String), Vector[ExportRow]] = rows(),
      windows: Vector[String] = Windows,
      publishedIn: Boolean = false,
      withSupport: Boolean = true
  ): Built = {
    val files = mutable.LinkedHashMap.empty[String, Array[Byte]]
    def tb(n: String) = table(n, rows, windows, files)
    val researchers = tb("researchers")
    val works = tb("works")
    val venues = tb("venues")
    val nodes = Vector(
      NeptuneNodeMapping(researchers, NodeType.Researcher, "researcherId", "displayName"),
      NeptuneNodeMapping(works, NodeType.Work, "workId", "title"),
      NeptuneNodeMapping(venues, NodeType.Venue, "venueId", "name")
    )
    val edges = Vector(
      NeptuneEdgeMapping(
        tb("authored"),
        EdgeType.Authored,
        "researcherId",
        "workId",
        None,
        "mentionId",
        Some("provenance.policyVersion"),
        None
      ),
      NeptuneEdgeMapping(
        tb("coauthor-edges"),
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
    ) ++ (if (publishedIn)
            Vector(
              NeptuneEdgeMapping(
                works,
                EdgeType.PublishedIn,
                "workId",
                "venueId",
                Some("venueId is not null"),
                "workId",
                None,
                None
              )
            )
          else Vector.empty)
    val props = Vector(
      NeptuneNodePropertyMapping(
        tb("researcher-collaboration-stats"),
        NodeType.Researcher,
        "researcherId"
      )
    )
    val manifest = NeptuneLoadManifest(
      schemaVersion = "spark-load-manifest-v1",
      runId = SparkRunFixture.RunIdValue,
      snapshot = SparkRunFixture.Snapshot,
      stage = SparkRunFixture.Stage,
      codeVersion = SparkRunFixture.CodeVersion,
      windows = windows,
      runDirectory =
        "the directory that holds this _reports folder; table paths are relative to it",
      runManifest = "_reports/run-manifest.json",
      reproductionManifest = "_reports/reproduction-manifest.json",
      note = "synthetic Neptune manifest",
      nodes = nodes,
      edges = edges,
      nodeProperties = props
    )
    val s3 =
      if (!withSupport) None
      else
        Some(
          S3LoadManifest(
            schemaVersion = "spark-load-manifest-v1",
            runId = SparkRunFixture.RunIdValue,
            snapshot = SparkRunFixture.Snapshot,
            stage = SparkRunFixture.Stage,
            codeVersion = SparkRunFixture.CodeVersion,
            windows = windows,
            runDirectory =
              "the directory that holds this _reports folder; table paths are relative to it",
            runManifest = "_reports/run-manifest.json",
            reproductionManifest = "_reports/reproduction-manifest.json",
            note = "synthetic S3 manifest",
            objects = Vector(S3ObjectMapping(tb(SupportTable)))
          )
        )
    Built(manifest, s3, files.toMap, rows)
  }

  /** The policy-version column of Spark's v2 PUBLISHED_IN mapping (ExportJob). */
  val PublishedInPolicyColumn = "provenance.policyVersion"

  /**
   * The same run as [[build]], as `spark-load-manifest-v2`: every table (the S3 manifest's support
   * table too) carries a JSON Lines copy rendered from `rows` under `jsonl/<table>/window=<w>/`,
   * and the Neptune manifest has Spark's v2 PUBLISHED_IN mapping (row filter `venueId is not null`,
   * policy version `publishedInPolicy`). The Parquet stand-in files stay in place.
   */
  def buildV2(
      rows: Map[(String, String), Vector[ExportRow]] = rows(),
      windows: Vector[String] = Windows,
      publishedInPolicy: String = PublishedInPolicyColumn
  ): Built = {
    val v1 = build(rows, windows)
    val files = mutable.LinkedHashMap.empty[String, Array[Byte]]
    v1.files.foreach { case (k, v) => files(k) = v }
    val copies = mutable.Map.empty[String, ExportTable]
    def v2(t: ExportTable): ExportTable =
      copies.getOrElseUpdate(t.table, JsonLinesFixtures.withCopy(t, rows, files))
    val m = v1.manifest
    val works = v2(m.nodes.find(_.nodeType == NodeType.Work).get.table)
    val publishedIn = NeptuneEdgeMapping(
      works,
      EdgeType.PublishedIn,
      "workId",
      "venueId",
      Some("venueId is not null"),
      "workId",
      Some(publishedInPolicy),
      None
    )
    val manifest = m.copy(
      schemaVersion = SchemaVersions.LoadManifestV2,
      nodes = m.nodes.map(n => n.copy(table = v2(n.table))),
      edges = m.edges.map(e => e.copy(table = v2(e.table))) :+ publishedIn,
      nodeProperties = m.nodeProperties.map(p => p.copy(table = v2(p.table)))
    )
    val s3 = v1.s3Manifest.map(s =>
      s.copy(
        schemaVersion = SchemaVersions.LoadManifestV2,
        objects = s.objects.map(o => o.copy(table = v2(o.table)))
      )
    )
    Built(manifest, s3, files.toMap, rows)
  }

  /** `rows` with the rows of one (table, window) replaced. */
  def replace(
      rows: Map[(String, String), Vector[ExportRow]],
      table: String,
      window: String
  )(f: Vector[ExportRow] => Vector[ExportRow]): Map[(String, String), Vector[ExportRow]] =
    rows.updated((table, window), f(rows.getOrElse((table, window), Vector.empty)))

  /** `row` with cells replaced. */
  def set(row: ExportRow, cells: (String, CellValue)*): ExportRow =
    ExportRow(row.cells ++ cells)
}
