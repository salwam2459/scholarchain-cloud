package scholarchain.rag

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

import scala.collection.mutable

import com.typesafe.config.ConfigFactory

import scholarchain.core.{Sha256, TimeWindow}
import scholarchain.core.config.ModelSettings
import scholarchain.rag.context.TextReader
import scholarchain.rag.embedding.{EmbeddingCheck, LocalHashingEmbedder, SummaryContentProvider}
import scholarchain.rag.render.LabelIndex
import scholarchain.storage.config.{S3VectorsSettings, VectorColumns, VectorIndexSettings}
import scholarchain.storage.ports.*
import scholarchain.storage.vectors.{VectorKeys, VectorMetadata, VectorMetadataSchema}

/** Shared test configuration, fixtures, and in-memory fakes of storage's vector ports. */
object RagTestSupport {

  val Models: ModelSettings = ModelSettings("test-llm-model", LocalHashingEmbedder.ModelId)

  def configText(overrides: String = ""): String =
    s"""scholarchain.rag {
       |  settings-version = 2
       |  embedding {
       |    provider = "local-hashing"
       |    dimensions = 4096
       |    normalize = true
       |    region = "us-east-1"
       |    credentials-profile = "default-chain"
       |    max-input-chars = 8000
       |  }
       |  rendering {
       |    max-untrusted-value-chars = 400
       |    max-label-lines = 10
       |    max-filter-ids = 8
       |    max-filter-ids-total = 16
       |    max-filterable-bytes = 2048
       |    max-document-bytes = 60000
       |  }
       |  chunking {
       |    max-chunk-chars = 300
       |    overlap-sentences = 1
       |    max-chunks-per-document = 8
       |    permitted-abstract-sources = ["OPENALEX"]
       |  }
       |  context {
       |    max-items = 5
       |    max-semantic-lines-per-item = 20
       |    max-store-facts-per-item = 40
       |    max-text-bytes = 60000
       |  }
       |}
       |$overrides
       |""".stripMargin

  def settingsEither(
      overrides: String = "",
      models: ModelSettings = Models
  ): Either[Vector[String], RagSettings] =
    RagSettings.fromConfig(ConfigFactory.parseString(configText(overrides)).resolve(), models)

  def settings(overrides: String = ""): RagSettings =
    settingsEither(overrides).fold(e => throw new AssertionError(e.mkString("; ")), identity)

  def embedder(s: RagSettings = settings()): LocalHashingEmbedder =
    LocalHashingEmbedder.fromSettings(s.embedding).fold(e => throw new AssertionError(e), identity)

  def provider(
      s: RagSettings = settings(),
      labels: LabelIndex = Fixture.labels
  ): SummaryContentProvider = SummaryContentProvider.create(s, labels)

  /** Storage's S3 Vectors bounds as a test environment would configure them. */
  def vectorSettings(
      dimension: Int = 4096,
      maxListValues: Int = 16,
      maxTextBytes: Int = 60000,
      maxTopK: Int = 10,
      routing: Map[String, Vector[String]] = Map.empty
  ): S3VectorsSettings = {
    val nonFilterable = VectorMetadataSchema.NonFilterableKeys
    val defaults = scholarchain.rag.render.DocumentTypes.indexOf.toVector.groupMap(_._2)(_._1)
    S3VectorsSettings(
      windows = Vector("2020-2026"),
      columns = VectorColumns("summaryKind", "subjectId", "summaryVersion"),
      batchSize = 10,
      maxVectorsPerPut = 500,
      maxRequestBytes = 20000000L,
      maxGetKeys = 100,
      maxKeyBytes = 1024,
      minDimension = 1,
      maxDimension = 4096,
      maxMetadataBytes = 40960,
      maxFilterableMetadataBytes = 2048,
      maxMetadataKeys = 50,
      maxNonFilterableKeys = 10,
      maxListValues = maxListValues,
      maxValueBytes = 512,
      maxTextBytes = maxTextBytes,
      maxTopK = maxTopK,
      maxRowsPerTable = 1000,
      indexes = S3VectorsSettings.RequiredIndexes.map { logical =>
        VectorIndexSettings(
          logical,
          VectorIndexSpec(
            s"test-$logical",
            dimension,
            DistanceMetric.Cosine,
            VectorDataType.Float32,
            nonFilterable
          ),
          routing.getOrElse(logical, defaults.getOrElse(logical, Vector.empty).sorted)
        )
      }
    )
  }

  // ---- JSON fixture reading (the same CellValue mapping as storage's JsonLinesRowSource)

  def cell(v: ujson.Value): CellValue = v match {
    case ujson.Null    => CellValue.Null
    case ujson.Str(s)  => CellValue.Text(s)
    case ujson.Bool(b) => CellValue.Bool(b)
    case ujson.Num(n)  => if (n.isWhole) CellValue.Integral(n.toLong) else CellValue.Decimal(n)
    case o: ujson.Obj  => CellValue.Struct(o.value.toMap.map { case (k, x) => k -> cell(x) })
    case a: ujson.Arr  => CellValue.Items(a.value.toVector.map(cell))
  }

  def resourceLines(path: String): Vector[String] = {
    val in = Option(getClass.getClassLoader.getResourceAsStream(path))
      .getOrElse(throw new AssertionError(s"missing test resource $path"))
    try
      new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n").toVector.filter(_.nonEmpty)
    finally in.close()
  }

  def exportRows(path: String): Vector[ExportRow] =
    resourceLines(path).map(l =>
      ExportRow(ujson.read(l).obj.toMap.map { case (k, v) => k -> cell(v) })
    )

  /** A semantic-summary row as storage's loader hands it to the content provider. */
  def sourceRow(json: ujson.Value): VectorSourceRow = {
    val o = json.obj
    val kind = o("summaryKind").str
    VectorSourceRow(
      index = scholarchain.rag.render.DocumentTypes.indexOf.getOrElse(kind, "unrouted"),
      documentType = kind,
      subjectId = o("subjectId").str,
      window = o("window").str,
      sourceKey = o("summaryId").str,
      sourceVersion = o("summaryVersion").str,
      content = cell(o("facts")),
      metadata = Vector(
        "summaryKind",
        "subjectId",
        "window",
        "summaryVersion",
        "factCount",
        "untrustedFactCount"
      )
        .map(c => c -> o.get(c).map(cell).getOrElse(CellValue.Null))
        .toMap
    )
  }

  def fact(
      name: String,
      value: String,
      untrusted: Boolean,
      table: String,
      window: String,
      key: String,
      column: String
  ): ujson.Obj =
    ujson.Obj(
      "name" -> name,
      "value" -> value,
      "untrustedText" -> untrusted,
      "evidence" -> ujson.Arr(
        ujson.Obj(
          "table" -> table,
          "window" -> window,
          "key" -> key,
          "column" -> column,
          "value" -> value
        )
      )
    )

  object Fixture {
    val Dir = "scholarchain/rag/fixtures/spark-run-9f597a61-2020-2026"
    val RunId = "run:v1:9f597a61ec0bfad9a36dab74e2959242296d015053d8ff13891fd92a437c9b31"
    val Snapshot = "dblp-2026-11-05"
    val Window = "2020-2026"

    lazy val summaryJson: Vector[ujson.Value] =
      resourceLines(s"$Dir/semantic-summaries.jsonl").map(ujson.read(_))

    lazy val rows: Vector[VectorSourceRow] = summaryJson.map(sourceRow)

    def row(kind: String, subject: String): VectorSourceRow =
      rows
        .find(r => r.documentType == kind && r.subjectId == subject)
        .getOrElse(
          throw new AssertionError(s"no $kind row for $subject in the fixture")
        )

    def json(kind: String, subject: String): ujson.Obj =
      summaryJson
        .find(j => j("summaryKind").str == kind && j("subjectId").str == subject)
        .map(j => ujson.read(ujson.write(j)).obj)
        .getOrElse(throw new AssertionError(s"no $kind row for $subject in the fixture"))

    lazy val labels: LabelIndex =
      LabelIndex
        .build(
          exportRows(s"$Dir/researchers.jsonl").iterator,
          exportRows(s"$Dir/works.jsonl").iterator,
          exportRows(s"$Dir/venues.jsonl").iterator,
          maxEntries = 10000
        )
        .fold(e => throw new AssertionError(e), identity)

    /** The real INSTITUTION summary rows of the fixture (Spark summary IDs). */
    lazy val institutionRows: Vector[VectorSourceRow] =
      rows.filter(_.documentType == "INSTITUTION")
  }

  // ---- In-memory fakes of storage's query port and the S3 text zone

  final case class Entry(
      key: String,
      vector: Vector[Float],
      metadata: Map[String, MetadataValue],
      text: TextReference,
      modelVersion: String,
      documentType: String,
      subjectId: String
  )

  /**
   * An exact cosine index behind [[VectorQueryPort]], plus the text objects behind [[TextReader]].
   * Ties are broken by vector key, so rankings are fully deterministic.
   */
  final class InMemoryVectorIndex(val bucket: String = "test-semantic-bucket")
      extends VectorQueryPort
      with TextReader {
    private val entries = mutable.LinkedHashMap.empty[String, Vector[Entry]]
    private val texts = mutable.Map.empty[(String, String), Array[Byte]]
    private val queryCount = new AtomicInteger(0)

    /** Query calls on this instance; atomic, since parallel suites share the fixture index. */
    def queries: Int = queryCount.get()

    def putText(key: String, bytes: Array[Byte]): Unit = texts((bucket, key)) = bytes

    def add(index: String, e: Entry): Unit = entries(index) =
      entries.getOrElse(index, Vector.empty) :+ e

    def size(index: String): Int = entries.getOrElse(index, Vector.empty).size

    def read(ref: TextReference, maxBytes: Long): Either[String, Option[Array[Byte]]] =
      texts.get((ref.bucket, ref.key)) match {
        case Some(b) if b.length > maxBytes => Left(s"${ref.key} is above $maxBytes bytes")
        case other                          => Right(other)
      }

    def query(
        index: String,
        vector: Vector[Float],
        topK: Int,
        filter: Option[MetadataCondition]
    ): Either[VectorQueryError, Vector[VectorHit]] = {
      queryCount.incrementAndGet()
      if (!S3VectorsSettings.RequiredIndexes.contains(index))
        Left(VectorQueryError.UnknownIndex(s"unknown index $index"))
      else if (topK < 1 || topK > 10) Left(VectorQueryError.InvalidQuery(s"topK $topK"))
      else {
        val ranked = entries
          .getOrElse(index, Vector.empty)
          .filter(e => filter.forall(matches(_, e.metadata)))
          .map(e => e -> (1.0 - cosine(vector, e.vector)))
          .sortBy { case (e, d) => (d, e.key) }
          .take(topK)
        Right(ranked.map { case (e, d) =>
          VectorHit(e.key, Some(d), e.text, e.modelVersion, e.documentType, e.subjectId, e.metadata)
        })
      }
    }
  }

  def cosine(a: Vector[Float], b: Vector[Float]): Double = {
    val dot = a.zip(b).map { case (x, y) => x.toDouble * y }.sum
    val na = math.sqrt(a.map(x => x.toDouble * x).sum)
    val nb = math.sqrt(b.map(x => x.toDouble * x).sum)
    dot / (na * nb)
  }

  def matches(c: MetadataCondition, m: Map[String, MetadataValue]): Boolean = c match {
    case MetadataCondition.Equals(k, v) => m.get(k).contains(v)
    case MetadataCondition.AnyOf(k, vs) =>
      m.get(k) match {
        case Some(MetadataValue.Str(s))      => vs.contains(s)
        case Some(MetadataValue.StrList(ls)) => ls.exists(vs.contains)
        case _                               => false
      }
    case MetadataCondition.AtLeast(k, n) =>
      m.get(k).exists { case MetadataValue.Num(x) => x >= n; case _ => false }
    case MetadataCondition.AtMost(k, n) =>
      m.get(k).exists { case MetadataValue.Num(x) => x <= n; case _ => false }
    case MetadataCondition.AllOf(cs) => cs.forall(matches(_, m))
  }

  /**
   * Prepares rows with `provider`, embeds each embedding input through `port`, and stores them the
   * way storage's queue would (vector key, `vector-metadata-v1` metadata, content-addressed text
   * object). Returns the refusals.
   */
  def ingest(
      index: InMemoryVectorIndex,
      provider: SummaryContentProvider,
      rows: Vector[VectorSourceRow],
      port: EmbeddingPort = embedder(),
      embedding: EmbeddingSettings = settings().embedding
  ): Vector[String] =
    rows.flatMap { row =>
      provider.prepare(row) match {
        case Left(why) => Vector(s"${row.documentType} ${row.subjectId}: $why")
        case Right(chunks) =>
          chunks.flatMap { c =>
            val vector = EmbeddingCheck
              .embedOne(port, embedding, c.embeddingInput)
              .fold(e => throw new AssertionError(e), identity)
            val key = VectorKeys
              .of(row.index, row.documentType, row.subjectId, row.window, row.sourceKey, c.chunkId)
              .fold(e => throw new AssertionError(e), identity)
            val bytes = c.text.getBytes(StandardCharsets.UTF_8)
            val sha = "sha256:" + Sha256.hex(bytes)
            val textKey =
              s"semantic-context/${row.index}/schema=${c.textFormatVersion}/sha256-${sha.drop(7)}.txt"
            index.putText(textKey, bytes)
            val w = TimeWindow.parse(row.window).fold(e => throw new AssertionError(e), identity)
            val metadata = VectorMetadataSchema.encode(
              VectorMetadata(
                row.documentType,
                row.subjectId,
                w,
                c.attributes.researcherIds,
                c.attributes.communityIds,
                c.attributes.topicIds,
                c.attributes.institutionIds,
                c.attributes.sources,
                textKey,
                sha,
                port.modelVersion,
                Fixture.RunId,
                Fixture.Snapshot,
                row.sourceKey,
                row.sourceVersion,
                c.chunkId
              )
            )
            index.add(
              row.index,
              Entry(
                key,
                vector,
                metadata,
                TextReference(index.bucket, textKey, sha),
                port.modelVersion,
                row.documentType,
                row.subjectId
              )
            )
            Vector.empty[String]
          }
      }
    }
}
