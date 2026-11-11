package scholarchain.storage.fakes

import java.nio.ByteBuffer

import scala.collection.mutable

import scholarchain.core._
import scholarchain.storage.config.StorageLoaderSettings
import scholarchain.storage.objects.VersionedObjectWriter
import scholarchain.storage.ports._
import scholarchain.storage.retry.Retrier
import scholarchain.storage.vectors._

/** Vector-store test environment: fakes for S3, S3 Vectors (all five indexes), and the ledger. */
final class VectorEnv(overrides: String = "", createIndexes: Boolean = true) {
  val settings: StorageLoaderSettings = TestSupport.settings(overrides)
  val limits = settings.s3vectors
  val objects = new InMemoryObjectStore
  val vectors = new InMemoryVectorStore(limits)
  if (createIndexes) limits.indexes.foreach(i => vectors.create(i.spec))
  val ledger = new InMemoryLedger
  val sleeper = new RecordingSleeper
  val retrier: Retrier = TestSupport.retrier(settings.retry, sleeper)
  val writer = new VectorWriter(
    vectors,
    new VersionedObjectWriter(objects, retrier, settings.s3),
    TestSupport.buckets,
    settings,
    retrier,
    ledger
  )
  val query = new BoundedVectorQuery(vectors, limits, TestSupport.buckets.curated)

  def write(docs: VectorDocument*): VectorWriteReport =
    writer.write(VectorFixtures.context, docs.toVector)
  def rejected: Vector[LoadEvent.Rejected] = ledger.events.toVector.collect {
    case r: LoadEvent.Rejected => r
  }
  def retried: Vector[LoadEvent.Retried] = ledger.events.toVector.collect {
    case r: LoadEvent.Retried => r
  }
  def stored(index: String): Map[String, StoredVector] =
    vectors.vectors(limits.index(index).get.spec.name).toMap
}

object VectorFixtures {
  private def ok[A](e: Either[String, A]): A =
    e.fold(m => throw new IllegalStateException(m), identity)

  val A: String = GraphFixtures.A
  val B: String = GraphFixtures.B
  val Topic: String = ok(EntityKeyId.of(IdNamespace.Topic, "openalex-topic", "T1"))
  val Institution: String = ok(
    EntityKeyId.of(IdNamespace.Institution, "openalex-institution", "I1")
  )
  val Model = "test-embedding-model-v1"
  val TextFormat = "test-render-v1"
  val SummaryVersion = "spark-semantic-summary-v1"

  val context: VectorLoadContext = VectorLoadContext(
    SparkRunFixture.RunIdValue,
    SparkRunFixture.Snapshot,
    "storage.test",
    SourceType.ScholarChain,
    Some("er-v1+identity-v1")
  )

  /** A deterministic unit-free embedding of `text` with `dimension` components (test only). */
  def embed(text: String, dimension: Int = 4): Vector[Float] = {
    val bytes = java.security.MessageDigest.getInstance("SHA-256").digest(TestSupport.utf8(text))
    Vector.tabulate(dimension)(i =>
      (ByteBuffer.wrap(bytes, (i * 4) % 28, 4).getInt % 1000).toFloat / 1000f + 1.5f
    )
  }

  def attributes(researchers: Vector[String] = Vector(A)): FilterAttributes =
    FilterAttributes(
      researchers,
      Vector("community-7"),
      Vector(Topic),
      Vector(Institution),
      Vector("DBLP", "OPENALEX")
    )

  def doc(
      subject: String = A,
      text: String = "Researcher A collaborates mostly with B on graph mining.",
      index: String = "researcher-profile-v1",
      documentType: String = "RESEARCHER_PROFILE",
      window: TimeWindow = TimeWindow(2001, 2002),
      model: String = Model,
      embedding: Option[Vector[Float]] = None,
      chunkId: Option[String] = None,
      attrs: FilterAttributes = attributes()
  ): VectorDocument =
    VectorDocument(
      index,
      documentType,
      subject,
      window,
      Sha256.contentHash(
        s"$SummaryVersion|$documentType|${window.startYear}-${window.endYear}|$subject"
      ),
      SummaryVersion,
      s"semantic-summaries/window=${window.startYear}-${window.endYear}",
      chunkId,
      text,
      TextFormat,
      embedding.getOrElse(embed(text)),
      model,
      attrs
    )

  /** A test-only provider: joins fact statements; it stands in for rag's templates and model. */
  final class TestProvider(var model: String = Model) extends VectorContentProvider {
    val rows: mutable.Buffer[VectorSourceRow] = mutable.Buffer.empty
    var refuse: Set[String] = Set.empty
    def render(row: VectorSourceRow): Either[String, Vector[RenderedChunk]] = {
      rows += row
      if (refuse.contains(row.subjectId)) Left("test refusal")
      else {
        val facts = row.content match {
          case CellValue.Items(items) =>
            items.collect { case CellValue.Struct(f) => f.get("statement") }.flatten.collect {
              case CellValue.Text(s) => s
            }
          case _ => Vector.empty
        }
        val text = s"${row.documentType} ${row.subjectId} ${row.window}: ${facts.mkString("; ")}"
        val researchers =
          if (StableId.isWellFormed(row.subjectId, IdNamespace.researcherNamespaces))
            Vector(row.subjectId)
          else Vector.empty
        Right(
          Vector(
            RenderedChunk(
              None,
              text,
              TextFormat,
              embed(text),
              model,
              FilterAttributes(
                researchers,
                Vector.empty,
                Vector.empty,
                Vector.empty,
                Vector("SCHOLARCHAIN")
              )
            )
          )
        )
      }
    }
  }

  /** One semantic-summary row as Spark job 10 writes it. */
  def summaryRow(kind: String, subject: String, window: String, statement: String): ExportRow = {
    val id = Sha256.contentHash(s"$SummaryVersion|$kind|$window|$subject")
    ExportRow(
      Map(
        "summaryId" -> CellValue.Text(id),
        "summaryKind" -> CellValue.Text(kind),
        "subjectId" -> CellValue.Text(subject),
        "summaryVersion" -> CellValue.Text(SummaryVersion),
        "facts" -> CellValue.Items(
          Vector(
            CellValue.Struct(
              Map(
                "statement" -> CellValue.Text(statement),
                "value" -> CellValue.Text("1"),
                "untrustedText" -> CellValue.Bool(false)
              )
            )
          )
        ),
        "factCount" -> CellValue.Integral(1),
        "untrustedFactCount" -> CellValue.Integral(0),
        "window" -> CellValue.Text(window)
      )
    )
  }

  val Windows: Vector[String] = Vector("2001-2002", "2003-2004")

  def rows(): Map[(String, String), Vector[ExportRow]] = Map(
    ("semantic-summaries", "2001-2002") -> Vector(
      summaryRow("RESEARCHER_PROFILE", A, "2001-2002", "A has 2 coauthors"),
      summaryRow("COMMUNITY", "community-7", "2001-2002", "community 7 has 3 members")
    ),
    ("semantic-summaries", "2003-2004") -> Vector(
      summaryRow("RESEARCHER_PROFILE", B, "2003-2004", "B has 1 coauthor"),
      summaryRow("WORK", "work:v1:doi:10.0000/synthetic.work.1", "2003-2004", "W1 appeared in 2003")
    )
  )

  final case class VectorRun(
      manifest: S3VectorsLoadManifest,
      files: Map[String, Array[Byte]],
      rows: Map[(String, String), Vector[ExportRow]]
  ) {
    def directory(): InMemoryRunDirectory = {
      val m = mutable.LinkedHashMap.empty[String, Array[Byte]]
      files.foreach { case (k, v) => m(k) = v.clone() }
      m(LoadManifest.relativePath(LoadTarget.S3Vectors)) =
        TestSupport.utf8(upickle.default.write[LoadManifest](manifest, indent = 2))
      m(manifest.runManifest) =
        TestSupport.utf8(Wire.encode(SparkRunFixture.build().runManifest) + "\n")
      new InMemoryRunDirectory(m)
    }
    def rowSource(): InMemoryRowSource = new InMemoryRowSource(rows)
  }

  /** The S3 Vectors manifest for `rows`, with the columns and mapping Spark job 11 writes. */
  def vectorRun(
      rows: Map[(String, String), Vector[ExportRow]] = rows(),
      metadataColumns: Vector[String] = Vector(
        "summaryKind",
        "subjectId",
        "window",
        "summaryVersion",
        "factCount",
        "untrustedFactCount"
      )
  ): VectorRun = {
    val files = mutable.LinkedHashMap.empty[String, Array[Byte]]
    val exportFiles = Windows.zipWithIndex.map { case (w, i) =>
      val body = TestSupport.utf8(s"semantic-summaries parquet bytes $w")
      val p =
        s"semantic-summaries/window=$w/part-0000$i-00000000-0000-0000-0000-00000000000$i.c000.snappy.parquet"
      files(p) = body
      ExportFile(p, body.length.toLong, TestSupport.sha(body))
    }
    val counts = Windows
      .map(w => w -> rows.getOrElse(("semantic-summaries", w), Vector.empty).size.toLong)
      .toMap
    val table = ExportTable(
      table = "semantic-summaries",
      path = "semantic-summaries",
      format = "parquet",
      partitionColumn = "window",
      keyColumns = Vector("summaryId"),
      uniqueKey = true,
      rows = counts.values.sum,
      rowsByWindow = counts,
      duplicateKeys = 0,
      columns = Vector(
        ExportColumn("summaryId", "string"),
        ExportColumn("summaryKind", "string"),
        ExportColumn("subjectId", "string"),
        ExportColumn("summaryVersion", "string"),
        ExportColumn("facts", "array<struct<statement:string,value:string,untrustedText:boolean>>"),
        ExportColumn("factCount", "int"),
        ExportColumn("untrustedFactCount", "int"),
        ExportColumn("window", "string")
      ),
      fileCount = exportFiles.size.toLong,
      bytes = exportFiles.map(_.bytes).sum,
      checksum = ExportTable.checksumOf(exportFiles),
      files = exportFiles
    )
    val manifest = S3VectorsLoadManifest(
      schemaVersion = "spark-load-manifest-v1",
      runId = SparkRunFixture.RunIdValue,
      snapshot = SparkRunFixture.Snapshot,
      stage = SparkRunFixture.Stage,
      codeVersion = SparkRunFixture.CodeVersion,
      windows = Windows,
      runDirectory =
        "the directory that holds this _reports folder; table paths are relative to it",
      runManifest = "_reports/run-manifest.json",
      reproductionManifest = "_reports/reproduction-manifest.json",
      note = "synthetic S3 Vectors manifest",
      vectors = Vector(VectorMapping(table, "summaryId", "facts", metadataColumns))
    )
    VectorRun(manifest, files.toMap, rows)
  }
}
