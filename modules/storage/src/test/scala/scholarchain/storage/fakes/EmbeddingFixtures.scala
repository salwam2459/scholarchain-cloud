package scholarchain.storage.fakes

import scala.collection.mutable

import com.typesafe.config.ConfigFactory
import scholarchain.core._
import scholarchain.storage.config.{
  EmbeddingIngestionSettings,
  EmbeddingQueueSettings,
  StorageLoaderSettings
}
import scholarchain.storage.embedding.{EmbeddingQueue, EmbeddingQueuePorts, EmbeddingRunSummary}
import scholarchain.storage.metrics.Ticker
import scholarchain.storage.ports._
import scholarchain.storage.retry.Retrier

/** A ticker the test moves by hand (and that fakes may move, for example per model call). */
final class ManualTicker extends Ticker {
  @volatile var now: Long = 0L
  def nanos(): Long = now
  def advanceMillis(ms: Long): Unit = now += ms * 1000000L
}

/**
 * A scripted embedding port. Every call is recorded (inputs, in call order). `failNext` queues
 * failures of the next calls; `failInputs` fails every call whose input contains a marker;
 * `crashAt` throws on the given call number (1-based), standing in for a process crash;
 * `millisPerCall` moves `ticker` on each call.
 */
final class FakeEmbeddingPort(
    val modelVersion: String = VectorFixtures.Model,
    val dimensions: Int = 4,
    ticker: Option[ManualTicker] = None,
    millisPerCall: Long = 0L
) extends EmbeddingPort {
  val inputs: mutable.Buffer[String] = mutable.Buffer.empty
  val failNext: mutable.Queue[StorageError] = mutable.Queue.empty
  var failInputs: Map[String, StorageError] = Map.empty
  var crashAt: Option[Int] = None
  var returnDimension: Option[Int] = None

  def calls: Int = synchronized(inputs.size)

  def embed(input: String): Either[StorageError, EmbeddingResult] = synchronized {
    inputs += input
    ticker.foreach(_.advanceMillis(millisPerCall))
    if (crashAt.contains(inputs.size)) throw new IllegalStateException("simulated crash")
    if (failNext.nonEmpty) Left(failNext.dequeue())
    else
      failInputs.collectFirst { case (marker, e) if input.contains(marker) => e } match {
        case Some(e) => Left(e)
        case None =>
          Right(
            EmbeddingResult(
              VectorFixtures.embed(input, returnDimension.getOrElse(dimensions)),
              EmbeddingFixtures.tokensOf(input)
            )
          )
      }
  }
}

/**
 * A render-only provider standing in for rag's templates: the text joins the facts' statements; the
 * embedding input is derived from the text. `textOverride` replaces a subject's text (to change
 * text under an existing key); `refuse` refuses subjects.
 */
final class TestTextProvider extends VectorTextProvider {
  val rows: mutable.Buffer[VectorSourceRow] = mutable.Buffer.empty
  var refuse: Set[String] = Set.empty
  var textOverride: Map[String, String] = Map.empty
  var inputMarker: String = ""

  def prepare(row: VectorSourceRow): Either[String, Vector[PreparedText]] = {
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
      val text = textOverride.getOrElse(
        row.subjectId,
        s"${row.documentType} ${row.subjectId} ${row.window}: ${facts.mkString("; ")}"
      )
      val researchers =
        if (StableId.isWellFormed(row.subjectId, IdNamespace.researcherNamespaces))
          Vector(row.subjectId)
        else Vector.empty
      val institutions =
        if (StableId.isWellFormed(row.subjectId, Vector(IdNamespace.Institution)))
          Vector(row.subjectId)
        else Vector.empty
      Right(
        Vector(
          PreparedText(
            None,
            text,
            VectorFixtures.TextFormat,
            s"embed $inputMarker$text",
            FilterAttributes(
              researchers,
              Vector.empty,
              Vector.empty,
              institutions,
              Vector("SCHOLARCHAIN")
            )
          )
        )
      )
    }
  }
}

object EmbeddingFixtures {

  /** Raises the object bound so that texts up to `s3vectors.max-text-bytes` (32768) fit. */
  val S3Overrides =
    "scholarchain.storage-loader.s3 { max-parts = 10000, max-object-bytes = 160000 }"

  def tokensOf(input: String): Long = input.split(" ").count(_.nonEmpty).toLong

  def queueHocon(overrides: String = ""): String =
    s"""scholarchain.storage-loader.embedding-queue {
       |  max-items-per-run = 1000
       |  embed-batch-size = 2
       |  concurrency = 1
       |  time-budget-seconds = 3600
       |  summary-max-records = 50
       |  selection {
       |    windows = ["2001-2002", "2003-2004"]
       |    seed = "test-seed-v1"
       |    max-items = 1000
       |    per-index-max-items {
       |      researcher-profile-v1 = 100
       |      collaboration-community-v1 = 100
       |      paper-abstract-v1 = 100
       |      collaboration-path-v1 = 100
       |      topic-institution-summary-v1 = 100
       |    }
       |  }
       |}
       |scholarchain.storage-loader.bedrock {
       |  max-input-chars = 50000
       |  allowed-dimensions = [4, 1024]
       |  api-call-timeout-ms = 60000
       |  api-call-attempt-timeout-ms = 30000
       |  retry { max-attempts = 3, base-delay-ms = 100, max-delay-ms = 1000 }
       |}
       |$overrides
       |""".stripMargin

  def ingestion(
      storage: StorageLoaderSettings,
      storageOverrides: String,
      queueOverrides: String
  ): Either[Vector[String], EmbeddingIngestionSettings] =
    EmbeddingQueueSettings.fromConfig(
      ConfigFactory
        .parseString(TestSupport.settingsHocon(storageOverrides) + queueHocon(queueOverrides))
        .resolve(),
      storage
    )

  /** `n` summary rows of one kind in one window, subjects `<prefix>-<i>`. */
  def kindRows(kind: String, prefix: String, window: String, n: Int): Vector[ExportRow] =
    (0 until n).toVector.map(i =>
      VectorFixtures.summaryRow(kind, s"$prefix-$i", window, s"$prefix $i statement")
    )

  val InstitutionRow: ExportRow =
    VectorFixtures.summaryRow(
      "INSTITUTION",
      VectorFixtures.Institution,
      "2003-2004",
      "institution I1 has 4 researchers"
    )
}

/**
 * A complete embedding-queue environment over in-process fakes. The stores, the ledger, and the run
 * directory persist across [[queue]] calls, so successive runs model reruns of one process.
 */
final class EmbeddingEnv(
    rows: Map[(String, String), Vector[ExportRow]] = VectorFixtures.rows(),
    storageOverrides: String = "",
    queueOverrides: String = ""
) {
  private val storageHocon = EmbeddingFixtures.S3Overrides + "\n" + storageOverrides
  val settings: StorageLoaderSettings = TestSupport.settings(storageHocon)
  val ingestion: EmbeddingIngestionSettings =
    EmbeddingFixtures
      .ingestion(settings, storageHocon, queueOverrides)
      .fold(e => throw new IllegalStateException(e.mkString("; ")), identity)
  val objects = new InMemoryObjectStore
  val vectors = new InMemoryVectorStore(settings.s3vectors)
  settings.s3vectors.indexes.foreach(i => vectors.create(i.spec))
  val ledger = new InMemoryLedger
  val sleeper = new RecordingSleeper
  val retrier: Retrier = TestSupport.retrier(settings.retry, sleeper)
  val embedSleeper = new RecordingSleeper
  val embedRetrier: Retrier = TestSupport.retrier(ingestion.bedrock.retry, embedSleeper)
  val texts = new TestTextProvider
  val ticker = new ManualTicker
  val built: VectorFixtures.VectorRun = VectorFixtures.vectorRun(rows)
  val directory: InMemoryRunDirectory = built.directory()
  val rowSource: InMemoryRowSource = built.rowSource()

  def queue(port: EmbeddingPort, scanner: Option[ExportRowScanner] = None): EmbeddingQueue =
    new EmbeddingQueue(
      EmbeddingQueuePorts(
        vectors,
        vectors,
        objects,
        scanner.getOrElse(ExportRowScanner.whole(rowSource)),
        texts,
        port,
        ledger
      ),
      TestSupport.buckets,
      settings,
      ingestion,
      retrier,
      embedRetrier,
      ticker
    )

  def run(port: EmbeddingPort): EmbeddingRunSummary = queue(port).run(directory)

  def events: Vector[LoadEvent] = ledger.events.toVector
  def rejected: Vector[LoadEvent.Rejected] = events.collect { case r: LoadEvent.Rejected => r }
  def retried: Vector[LoadEvent.Retried] = events.collect { case r: LoadEvent.Retried => r }
  def summaries: Vector[LoadEvent.Summary] = events.collect { case s: LoadEvent.Summary => s }
  def stored(index: String): Map[String, StoredVector] =
    vectors.vectors(settings.s3vectors.index(index).get.spec.name).toMap

  /** The checkpoint objects (plan descriptor and batch records) currently stored. */
  def checkpointKeys: Vector[ObjectLocation] =
    objects.objects.keys.toVector.filter(_.key.contains("/reports/storage.embedding-queue/"))

  /** Removes the batch checkpoints (test only; models checkpoints lost after the vector writes). */
  def dropBatchCheckpoints(): Unit =
    checkpointKeys.filter(_.key.contains("/batch-")).foreach(objects.objects.remove)
}
