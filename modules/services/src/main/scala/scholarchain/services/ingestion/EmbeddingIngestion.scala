package scholarchain.services.ingestion

import java.io.{FileDescriptor, FileOutputStream, PrintStream}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.time.Clock
import java.util.concurrent.atomic.AtomicLong

import scala.util.control.NonFatal

import scholarchain.core.{Sha256, TimeWindow}
import scholarchain.core.config.ConfigLoader
import scholarchain.rag.embedding.{EmbeddingCheck, SummaryContentProvider}
import scholarchain.rag.retrieval._
import scholarchain.storage.embedding.{
  EmbeddingPlanner,
  EmbeddingQueue,
  EmbeddingQueuePorts,
  EmbeddingRunSummary
}
import scholarchain.storage.items.RunLedgerTable
import scholarchain.storage.loaders.VectorManifestHeader
import scholarchain.storage.metrics.{LatencyStats, Ticker}
import scholarchain.storage.objects.{LocalRunDirectory, ObjectStoreRunDirectory}
import scholarchain.storage.ports._
import scholarchain.storage.retry.Retrier
import scholarchain.storage.rows.JsonLinesRowSource
import scholarchain.storage.vectors.{
  BoundedVectorQuery,
  QueryLatencySample,
  TimedVectorQuery,
  VectorChecks
}

/** Exit codes of the entry point. */
object ExitCode {
  val Ok = 0
  val Failed = 1
  val Refused = 2
  val Stopped = 3
}

/** The parsed command line. */
final case class Command(
    mode: String,
    execute: Boolean,
    runDirectory: Option[String],
    configFile: Option[String]
)

object Command {
  val Modes: Vector[String] = Vector("plan", "ingest", "smoke")
  val Usage: String =
    "usage: <plan | ingest --execute | smoke --execute> [--run-dir <dir or s3://bucket/prefix>] [--config <file>]"

  def parse(args: Vector[String]): Either[(String, Vector[String]), Command] = {
    val errors = Vector.newBuilder[String]
    var mode: Option[String] = None
    var execute = false
    var runDir: Option[String] = None
    var config: Option[String] = None
    var i = 0
    while (i < args.size) {
      args(i) match {
        case "--execute" => execute = true
        case "--run-dir" | "--config" if i + 1 >= args.size =>
          errors += s"${args(i)} needs a value"
        case "--run-dir"                            => i += 1; runDir = Some(args(i))
        case "--config"                             => i += 1; config = Some(args(i))
        case m if Modes.contains(m) && mode.isEmpty => mode = Some(m)
        case other => errors += s"unexpected argument '${other.take(64)}'"
      }
      i += 1
    }
    val m = mode.getOrElse("plan")
    if (m == "plan" && execute)
      errors += "plan mode is offline; --execute is only for ingest and smoke"
    if (m != "plan" && !execute)
      errors += s"$m makes AWS calls and needs the explicit flag --execute"
    if (m == "smoke" && runDir.isDefined) errors += "smoke reads no run directory; drop --run-dir"
    val all = errors.result()
    if (all.nonEmpty) Left((m, all :+ Usage)) else Right(Command(m, execute, runDir, config))
  }
}

/**
 * The bounded embedding-ingestion and live retrieval smoke entry point (Phase 8). Runtime
 * composition only: it wires storage's embedding queue, adapters, and row source with rag's
 * renderer, model policy, and smoke cases. It implements no retrieval, rendering, or storage logic.
 *
 * Modes:
 *
 *   - `plan` (default, offline): loads and cross-checks all configuration, verifies the Spark run's
 *     `s3-vectors` load manifest and JSON Lines from a local run directory, builds storage's
 *     deterministic plan, renders every planned row with rag's templates (no model call), and
 *     prints the plan summary. It obtains no backend: no AWS client is constructed.
 *   - `ingest --execute`: storage's `EmbeddingQueue` with the Titan adapter, S3, S3 Vectors, and
 *     the DynamoDB RunLedger. Prints `EmbeddingRunSummary.toJson` and a cost estimate.
 *   - `smoke --execute`: rag's retrieval smoke cases (live assertion) against the real indexes with
 *     Titan query embeddings, through storage's `TimedVectorQuery`; every hit's text is fetched
 *     through its S3 pointer and its SHA-256 checked.
 *
 * Every run ends with exactly one `DONE mode=<m> status=<s> ...` line. No output line contains an
 * embedding input, a rendered text, a query text, or a credential.
 */
final class IngestionApp(
    env: Map[String, String],
    backends: IngestionBackends,
    out: String => Unit,
    ticker: Ticker
) {

  def run(args: Vector[String]): Int =
    Command.parse(args) match {
      case Left((mode, problems)) => refuse(mode, problems)
      case Right(cmd) =>
        try {
          val effectiveEnv =
            cmd.configFile.fold(env)(f => env.updated(ConfigLoader.ConfigFileEnvVar, f))
          Startup.load(effectiveEnv) match {
            case Left(problems) => refuse(cmd.mode, problems)
            case Right(s) =>
              cmd.mode match {
                case "plan"   => plan(cmd, s)
                case "ingest" => ingest(cmd, s)
                case _        => smoke(s)
              }
          }
        } catch {
          case NonFatal(e) =>
            out(
              ujson.write(
                ujson.Obj(
                  "kind" -> "failure",
                  "mode" -> cmd.mode,
                  "status" -> "FAILED",
                  "error" -> e.getClass.getName
                )
              )
            )
            out(s"DONE mode=${cmd.mode} status=FAILED error=${e.getClass.getSimpleName}")
            ExitCode.Failed
        }
    }

  private def refuse(mode: String, problems: Vector[String]): Int = {
    out(
      ujson.write(
        ujson.Obj(
          "kind" -> "refusal",
          "mode" -> mode,
          "status" -> "REFUSED",
          "problems" -> ujson.Arr.from(problems.map(ujson.Str(_)))
        )
      )
    )
    out(s"DONE mode=$mode status=REFUSED problems=${problems.size}")
    ExitCode.Refused
  }

  // ---- run directory

  sealed private trait RunLocation
  final private case class LocalRun(path: Path) extends RunLocation
  final private case class ObjectRun(bucket: String, prefix: String) extends RunLocation

  private val S3Uri = "s3://([a-z0-9][a-z0-9.-]{1,61}[a-z0-9])/(.*)".r

  private def runLocation(cmd: Command, s: LoadedSettings): Either[Vector[String], RunLocation] =
    cmd.runDirectory.orElse(s.services.runDirectory) match {
      case None =>
        Left(
          Vector(
            s"run directory: set --run-dir, ${IngestionSettings.RunDirectoryEnvVar}, or ${IngestionSettings.Root}.run-directory"
          )
        )
      case Some(S3Uri(bucket, prefix))      => Right(ObjectRun(bucket, prefix))
      case Some(p) if p.startsWith("s3://") => Left(Vector(s"run directory: malformed S3 URI '$p'"))
      case Some(p) =>
        val path = Paths.get(p)
        if (Files.isDirectory(path)) Right(LocalRun(path))
        else Left(Vector(s"run directory: '$p' is not a directory"))
    }

  private def scanner(s: LoadedSettings, retries: AtomicLong): JsonLinesRowSource =
    new JsonLinesRowSource(
      s.jsonl,
      Retrier(s.storage.retry),
      _ => { retries.incrementAndGet(); () }
    )

  // ---- plan

  private def plan(cmd: Command, s: LoadedSettings): Int =
    runLocation(cmd, s) match {
      case Left(p) => refuse("plan", p)
      case Right(_: ObjectRun) =>
        refuse(
          "plan",
          Vector(
            "plan mode is offline and reads only a local run directory; copy the run locally or use ingest"
          )
        )
      case Right(LocalRun(path)) =>
        val run = new LocalRunDirectory(path)
        val q = s.ingestion.queue
        val rowRetries = new AtomicLong
        val rows = scanner(s, rowRetries)
        val catalog = new ConfiguredIndexCatalog(s.storage.s3vectors.indexes.map(_.spec))
        val planned = for {
          header <- VectorManifestHeader.read(
            run,
            s.storage,
            catalog,
            q.selection.windows,
            "storage-loader.embedding-queue.selection.windows"
          )
          p <- EmbeddingPlanner.plan(run, header, rows, s.storage, q, s.rag.embedding.modelVersion)
          labels <- LabelLoader.load(
            run,
            header.manifest.runId,
            q.selection.windows,
            s.storage.s3.maxManifestBytes,
            s.services.labels,
            rows
          )
          suite <- RetrievalSmokeCases.load()
        } yield (header, p, labels, suite)
        planned match {
          case Left(problems) => refuse("plan", problems)
          case Right((header, p, labels, suite)) =>
            val provider = SummaryContentProvider.create(s.rag, labels.index)
            val items = p.batches.flatMap(_.items)
            var documents = 0L
            var inputChars = 0L
            var maxInputChars = 0
            var textBytes = 0L
            var maxTextBytes = 0
            val docsByIndex = scala.collection.mutable.Map.empty[String, Long].withDefaultValue(0L)
            val refused = Vector.newBuilder[(String, String)]
            items.foreach { item =>
              provider.prepare(item.row.source) match {
                case Left(why) =>
                  refused += (s"${item.row.sourceRef}/${item.row.source.sourceKey}" -> why)
                case Right(chunks) =>
                  chunks.foreach { c =>
                    documents += 1
                    docsByIndex(item.index) += 1
                    val n = c.embeddingInput.codePointCount(0, c.embeddingInput.length)
                    inputChars += n
                    maxInputChars = math.max(maxInputChars, n)
                    val b = c.text.getBytes(StandardCharsets.UTF_8).length
                    textBytes += b
                    maxTextBytes = math.max(maxTextBytes, b)
                  }
              }
            }
            val refusals = refused.result()
            val planKeys =
              items
                .map(i => (i.row.source.documentType, i.row.source.subjectId, i.row.source.window))
                .toSet
            val live = suite.cases.filter(_.liveEnabled)
            val missing = live.filterNot(c =>
              planKeys.contains((c.expectedDocumentType, c.expectedSubjectId, windowText(c.window)))
            )
            val listMax = q.summaryMaxRecords
            val scanRejects = p.scanRejects.size
            val duplicates = p.duplicates.map(_.occurrences).sum
            val clean = refusals.isEmpty && scanRejects == 0 && duplicates == 0
            val status = if (clean) "PLANNED" else "PLANNED_WITH_REJECTS"
            val desc = p.descriptor
            def counts(m: Map[String, Int]): ujson.Obj =
              ujson.Obj.from(m.toVector.sortBy(_._1).map { case (k, v) =>
                k -> ujson.Num(v.toDouble)
              })
            out(
              ujson.write(
                ujson.Obj(
                  "kind" -> "plan-summary",
                  "mode" -> "plan",
                  "status" -> status,
                  "offline" -> true,
                  "indexesVerified" -> false,
                  "runDirectory" -> run.describe,
                  "runId" -> desc.runId,
                  "snapshot" -> desc.snapshot,
                  "manifestSha256" -> header.manifestSha256,
                  "planId" -> desc.planId,
                  "modelVersion" -> desc.modelVersion,
                  "selection" -> ujson.Obj(
                    "rule" -> EmbeddingPlanner.SelectionVersion,
                    "windows" -> ujson.Arr.from(desc.windows.map(ujson.Str(_))),
                    "seed" -> desc.seed,
                    "maxItems" -> desc.maxItems,
                    "perIndexMaxItems" -> counts(desc.perIndexMaxItems)
                  ),
                  "bounds" -> ujson.Obj(
                    "maxItemsPerRun" -> q.maxItemsPerRun,
                    "embedBatchSize" -> q.embedBatchSize,
                    "concurrency" -> q.concurrency,
                    "timeBudgetSeconds" -> (q.timeBudgetMillis / 1000L).toDouble
                  ),
                  "batches" -> p.batches.size,
                  "itemsPlanned" -> p.items,
                  "itemsByIndex" -> counts(desc.itemsByIndex),
                  "scannedRows" -> p.scannedByIndex.values.sum,
                  "scannedByIndex" -> counts(p.scannedByIndex),
                  "scanRejects" -> scanRejects,
                  "scanRejectsListed" -> ujson.Arr.from(p.scanRejects.take(listMax).map { r =>
                    ujson
                      .Obj("subject" -> r.subject, "reason" -> r.reason.wire, "detail" -> r.detail)
                  }),
                  "duplicates" -> duplicates,
                  "duplicatesListed" -> ujson.Arr.from(p.duplicates.take(listMax).map { d =>
                    ujson.Obj(
                      "index" -> d.index,
                      "subject" -> d.subject,
                      "occurrences" -> d.occurrences
                    )
                  }),
                  "render" -> ujson.Obj(
                    "documents" -> documents.toDouble,
                    "documentsByIndex" -> ujson.Obj.from(
                      docsByIndex.toVector.sortBy(_._1).map { case (k, v) =>
                        k -> ujson.Num(v.toDouble)
                      }
                    ),
                    "refused" -> refusals.size,
                    "refusedListed" -> ujson.Arr.from(refusals.take(listMax).map {
                      case (subj, why) =>
                        ujson.Obj("subject" -> subj, "reason" -> why)
                    }),
                    "embeddingInputChars" -> inputChars.toDouble,
                    "maxEmbeddingInputChars" -> maxInputChars,
                    "textBytes" -> textBytes.toDouble,
                    "maxTextBytes" -> maxTextBytes
                  ),
                  "labels" -> ujson.Obj(
                    "researchers" -> labels.researchers,
                    "works" -> labels.works,
                    "venues" -> labels.venues
                  ),
                  "smokeCoverage" -> ujson.Obj(
                    "suite" -> suite.schemaVersion,
                    "suiteRunId" -> suite.runId,
                    "liveCases" -> live.size,
                    "inPlan" -> (live.size - missing.size),
                    "missing" -> ujson.Arr.from(missing.map(c => ujson.Str(c.id)))
                  ),
                  "rowSourceRetries" -> rowRetries.get.toDouble,
                  "cost" -> "NONE: plan mode makes no request"
                )
              )
            )
            out(
              s"DONE mode=plan status=$status runId=${desc.runId} planId=${desc.planId} " +
                s"itemsPlanned=${p.items} batches=${p.batches.size} scannedRows=${p.scannedByIndex.values.sum} " +
                s"scanRejects=$scanRejects duplicates=$duplicates documents=$documents " +
                s"renderRefused=${refusals.size} smokeInPlan=${live.size - missing.size}/${live.size} cost=NONE"
            )
            if (clean) ExitCode.Ok else ExitCode.Failed
        }
    }

  private def windowText(w: TimeWindow): String = s"${w.startYear}-${w.endYear}"

  // ---- ingest

  private def ingest(cmd: Command, s: LoadedSettings): Int =
    runLocation(cmd, s) match {
      case Left(p) => refuse("ingest", p)
      case Right(location) =>
        val rowRetries = new AtomicLong
        val rows = scanner(s, rowRetries)
        // Offline checks first: a local run's labels are read before any client exists.
        val localLabels: Option[Either[Vector[String], (RunDirectory, LoadedLabels)]] =
          location match {
            case LocalRun(path) =>
              val run = new LocalRunDirectory(path)
              Some(labelsOf(run, s, rows).map(l => (run, l)))
            case _ => None
          }
        localLabels match {
          case Some(Left(p)) => refuse("ingest", p)
          case _ =>
            val objects = backends.objectStore(s.region)
            val prepared = localLabels match {
              case Some(Right(pair)) => Right(pair)
              case _ =>
                val ObjectRun(bucket, prefix) = location: @unchecked
                val run = new ObjectStoreRunDirectory(
                  objects,
                  bucket,
                  prefix,
                  Retrier(s.storage.retry),
                  _ => { rowRetries.incrementAndGet(); () }
                )
                labelsOf(run, s, rows).map(l => (run, l))
            }
            prepared match {
              case Left(p) => refuse("ingest", p)
              case Right((run, labels)) =>
                backends
                  .embedding(s.rag.embedding, s.binding, s.ingestion.bedrock)
                  .flatMap(port =>
                    EmbeddingCheck
                      .compatible(port, s.rag.embedding)
                      .left
                      .map(Vector(_))
                      .map(_ => port)
                  ) match {
                  case Left(p) => refuse("ingest", p)
                  case Right(port) =>
                    val vb = backends.vectors(s.region, s.core.vectorBucket)
                    val catalog = new CountingCatalog(vb.catalog)
                    val items = new CountingItemStore(backends.items(s.region))
                    val ledger = new RunLedgerTable(
                      items,
                      s.runLedgerTable,
                      Retrier(s.storage.retry),
                      s.storage.dynamodb,
                      Clock.systemUTC(),
                      RunLedgerTable.newSessionId(),
                      IngestionApp.Producer
                    )
                    val texts = SummaryContentProvider.create(s.rag, labels.index)
                    val queue = new EmbeddingQueue(
                      EmbeddingQueuePorts(vb.store, catalog, objects, rows, texts, port, ledger),
                      s.buckets,
                      s.storage,
                      s.ingestion,
                      Retrier(s.storage.retry),
                      Retrier(s.ingestion.bedrock.retry),
                      ticker
                    )
                    val summary = queue.run(run)
                    reportIngest(s, summary, catalog.calls.get, items.itemsWritten.get)
                }
            }
        }
    }

  private def labelsOf(
      run: RunDirectory,
      s: LoadedSettings,
      rows: JsonLinesRowSource
  ): Either[Vector[String], LoadedLabels] =
    VectorManifestHeader
      .read(
        run,
        s.storage,
        new ConfiguredIndexCatalog(s.storage.s3vectors.indexes.map(_.spec)),
        s.ingestion.queue.selection.windows,
        "storage-loader.embedding-queue.selection.windows"
      )
      .flatMap(h =>
        LabelLoader.load(
          run,
          h.manifest.runId,
          s.ingestion.queue.selection.windows,
          s.storage.s3.maxManifestBytes,
          s.services.labels,
          rows
        )
      )

  private def reportIngest(
      s: LoadedSettings,
      summary: EmbeddingRunSummary,
      indexCalls: Long,
      ledgerItems: Long
  ): Int = {
    val cost = IngestionApp.ingestCost(s.services.pricing, summary, indexCalls, ledgerItems)
    out(summary.toJson)
    out(ujson.write(cost.toJson))
    val status = summary.status
    out(
      s"DONE mode=ingest status=$status runId=${summary.runId} planId=${summary.planId} " +
        s"itemsPlanned=${summary.itemsPlanned} itemsProcessed=${summary.itemsProcessed} " +
        s"batchesPending=${summary.batchesPending} embedded=${summary.vectorsEmbedded} " +
        s"unchanged=${summary.vectorsUnchanged} resumed=${summary.vectorsResumed} " +
        s"inIndexes=${summary.vectorsInIndexes} rejected=${summary.rejectsTotal} " +
        s"duplicates=${summary.duplicatesTotal} inputTokens=${summary.bedrock.inputTokens} " +
        s"putVectorsRequests=${summary.vectors.putRequests} s3ObjectsCreated=${summary.objects.objectsCreated} " +
        s"ledgerItems=$ledgerItems ledgerErrors=${summary.ledgerErrors.size} cost=${cost.token}"
    )
    status match {
      case EmbeddingRunSummary.Refused        => ExitCode.Refused
      case _ if summary.ledgerErrors.nonEmpty => ExitCode.Failed
      case EmbeddingRunSummary.Complete       => ExitCode.Ok
      case EmbeddingRunSummary.Stopped
          if !summary.stopReason.contains(EmbeddingRunSummary.StopCheckpointFailure) =>
        ExitCode.Stopped
      case _ => ExitCode.Failed
    }
  }

  // ---- smoke

  private def smoke(s: LoadedSettings): Int =
    RetrievalSmokeCases.load() match {
      case Left(p) => refuse("smoke", p)
      case Right(suite) =>
        backends
          .embedding(s.rag.embedding, s.binding, s.ingestion.bedrock)
          .flatMap(port =>
            EmbeddingCheck.compatible(port, s.rag.embedding).left.map(Vector(_)).map(_ => port)
          ) match {
          case Left(p) => refuse("smoke", p)
          case Right(rawPort) =>
            val vb = backends.vectors(s.region, s.core.vectorBucket)
            val catalog = new CountingCatalog(vb.catalog)
            VectorChecks.verifyIndexes(catalog, s.storage.s3vectors) match {
              case problems if problems.nonEmpty => refuse("smoke", problems)
              case _ =>
                val objects = backends.objectStore(s.region)
                val port = new CountingEmbeddingPort(rawPort)
                val timed = new TimedVectorQuery(
                  new BoundedVectorQuery(vb.search, s.storage.s3vectors, s.core.curatedBucket),
                  ticker,
                  s.services.smoke.maxLatencySamples
                )
                val capture = new CapturingQuery(timed)
                val harness =
                  new RetrievalSmokeHarness(new SemanticRetriever(port, s.rag.embedding, capture))
                val retrier = Retrier(s.storage.retry)
                val textReads = new AtomicLong
                val results = suite.cases.map { c =>
                  capture.reset()
                  val outcome = harness.run(c, SmokeMode.Live)
                  val hits =
                    if (outcome.status == SmokeStatus.Skipped) Vector.empty else capture.last
                  val checks = hits.map { h =>
                    textReads.incrementAndGet()
                    val check = retrier.run("GetObject", _ => ())(
                      objects.read(
                        ObjectLocation(h.text.bucket, h.text.key),
                        s.storage.s3vectors.maxTextBytes.toLong
                      )
                    ) match {
                      case Left(_)     => IngestionApp.TextError
                      case Right(None) => IngestionApp.TextMissing
                      case Right(Some(b)) =>
                        if ("sha256:" + Sha256.hex(b) == h.text.sha256) IngestionApp.TextVerified
                        else IngestionApp.TextMismatch
                    }
                    (h, check, h.modelVersion == s.rag.embedding.modelVersion)
                  }
                  val textOk = checks.forall { case (_, t, m) =>
                    t == IngestionApp.TextVerified && m
                  }
                  val status = outcome.status match {
                    case SmokeStatus.Skipped          => "SKIPPED"
                    case SmokeStatus.Passed if textOk => "PASSED"
                    case _                            => "FAILED"
                  }
                  (c, outcome, checks, status)
                }
                results.foreach { case (c, o, checks, status) =>
                  out(
                    ujson.write(
                      ujson.Obj(
                        "kind" -> "smoke-case",
                        "caseId" -> c.id,
                        "index" -> c.index,
                        "window" -> windowText(c.window),
                        "assertion" -> o.assertion.wire,
                        "k" -> c.k,
                        "status" -> status,
                        "retrievalStatus" -> o.status.wire,
                        "observedRank" -> o.observedRank.fold[ujson.Value](ujson.Null)(r =>
                          ujson.Num(r.toDouble)
                        ),
                        "detail" -> o.detail,
                        "expectedDocumentType" -> c.expectedDocumentType,
                        "expectedSubjectId" -> c.expectedSubjectId,
                        "hits" -> ujson.Arr.from(checks.zipWithIndex.map { case ((h, t, m), i) =>
                          ujson.Obj(
                            "rank" -> (i + 1),
                            "key" -> h.key,
                            "subjectId" -> h.subjectId,
                            "documentType" -> h.documentType,
                            "distance" -> h.distance.fold[ujson.Value](ujson.Null)(ujson.Num(_)),
                            "modelVersionMatches" -> m,
                            "textBucket" -> h.text.bucket,
                            "textKey" -> h.text.key,
                            "textSha256" -> h.text.sha256,
                            "textCheck" -> t
                          )
                        })
                      )
                    )
                  )
                }
                val passed = results.count(_._4 == "PASSED")
                val failed = results.count(_._4 == "FAILED")
                val skipped = results.count(_._4 == "SKIPPED")
                val all = results.flatMap(_._3)
                def textCount(t: String) = all.count(_._2 == t)
                val modelMismatch = all.count(!_._3)
                val textFailed = all.size - textCount(IngestionApp.TextVerified)
                val latency = timed.latency
                val overall = if (failed == 0 && passed > 0) "PASSED" else "FAILED"
                val cost = IngestionApp.smokeCost(
                  s.services.pricing,
                  port.inputTokens.get,
                  timed.queries,
                  catalog.calls.get,
                  textReads.get
                )
                out(
                  ujson.write(
                    ujson.Obj(
                      "kind" -> "smoke-summary",
                      "mode" -> "smoke",
                      "status" -> overall,
                      "suite" -> suite.schemaVersion,
                      "suiteRunId" -> suite.runId,
                      "modelVersion" -> s.rag.embedding.modelVersion,
                      "cases" -> results.size,
                      "passed" -> passed,
                      "failed" -> failed,
                      "skipped" -> skipped,
                      "hits" -> all.size,
                      "textChecks" -> ujson.Obj(
                        "verified" -> textCount(IngestionApp.TextVerified),
                        "mismatch" -> textCount(IngestionApp.TextMismatch),
                        "missing" -> textCount(IngestionApp.TextMissing),
                        "errors" -> textCount(IngestionApp.TextError),
                        "modelVersionMismatch" -> modelMismatch
                      ),
                      "queries" -> timed.queries.toDouble,
                      "latency" -> IngestionApp.latencyJson(latency),
                      "latencyByIndex" -> ujson.Obj.from(
                        timed.latencyByIndex.toVector.sortBy(_._1).map { case (i, l) =>
                          i -> IngestionApp.latencyJson(l)
                        }
                      ),
                      "samples" -> ujson.read(
                        upickle.default.write[Vector[QueryLatencySample]](timed.samples)
                      ),
                      "bedrock" -> ujson.Obj(
                        "invocations" -> port.invocations.get.toDouble,
                        "failedInvocations" -> port.failures.get.toDouble,
                        "inputTokens" -> port.inputTokens.get.toDouble
                      ),
                      "indexDescribeCalls" -> catalog.calls.get.toDouble,
                      "textReads" -> textReads.get.toDouble
                    )
                  )
                )
                out(ujson.write(cost.toJson))
                out(
                  s"DONE mode=smoke status=$overall cases=${results.size} passed=$passed failed=$failed " +
                    s"skipped=$skipped hits=${all.size} textVerified=${textCount(IngestionApp.TextVerified)} " +
                    s"textFailed=$textFailed queries=${timed.queries} " +
                    s"p50Ms=${IngestionApp.ms(latency.p50Millis)} p95Ms=${IngestionApp.ms(latency.p95Millis)} " +
                    s"cost=${cost.token}"
                )
                if (overall == "PASSED") ExitCode.Ok else ExitCode.Failed
            }
        }
    }
}

object IngestionApp {

  /** The RunLedger producer of this entry point. */
  val Producer = "services.embedding-ingestion"

  val TextVerified = "VERIFIED"
  val TextMismatch = "MISMATCH"
  val TextMissing = "MISSING"
  val TextError = "ERROR"

  def ms(d: Double): String = BigDecimal(d).setScale(3, BigDecimal.RoundingMode.HALF_UP).toString

  def latencyJson(l: LatencyStats): ujson.Obj =
    ujson.Obj(
      "count" -> l.count,
      "minMillis" -> l.minMillis,
      "p50Millis" -> l.p50Millis,
      "p95Millis" -> l.p95Millis,
      "maxMillis" -> l.maxMillis
    )

  /** The ingest estimate: tokens, S3 Vectors writes and storage, S3 requests, RunLedger writes. */
  def ingestCost(
      pricing: Pricing,
      summary: EmbeddingRunSummary,
      indexCalls: Long,
      ledgerItems: Long
  ): CostEstimate = {
    import CostEstimate.{BytesPerGb, line}
    val putBytes = BigDecimal(summary.vectors.putBytes)
    CostEstimate(
      pricing.currency,
      Vector(
        line(
          pricing,
          "Bedrock Titan input tokens",
          Pricing.BedrockTitanPer1kInputTokens,
          BigDecimal(summary.bedrock.inputTokens),
          "input tokens",
          BigDecimal(1000)
        ),
        line(
          pricing,
          "S3 Vectors PutVectors logical bytes",
          Pricing.S3VectorsPutPerGb,
          putBytes,
          "bytes",
          BytesPerGb
        ),
        line(
          pricing,
          "S3 Vectors storage of the vectors written, one month",
          Pricing.S3VectorsStoragePerGbMonth,
          putBytes,
          "byte-months",
          BytesPerGb
        ),
        line(
          pricing,
          "S3 Vectors GetVectors and GetIndex requests",
          Pricing.S3VectorsGetPer1kRequests,
          BigDecimal(summary.vectors.getRequests + indexCalls),
          "requests",
          BigDecimal(1000)
        ),
        line(
          pricing,
          "S3 PUT-class requests (text objects and checkpoints)",
          Pricing.S3PutPer1k,
          BigDecimal(summary.objects.writeRequests),
          "requests",
          BigDecimal(1000)
        ),
        line(
          pricing,
          "S3 GET-class requests (HEAD and GET)",
          Pricing.S3GetPer1k,
          BigDecimal(summary.objects.headRequests + summary.objects.readRequests),
          "requests",
          BigDecimal(1000)
        ),
        line(
          pricing,
          "DynamoDB RunLedger item writes (1 write unit per item assumed)",
          Pricing.DynamoDbWritePerMillion,
          BigDecimal(ledgerItems),
          "items",
          BigDecimal(1000000)
        )
      ),
      "Excludes reads of a run directory in S3, request data transfer, and any free tier. " +
        "GB = 2^30 bytes. PutVectors bytes are storage's logical-size estimate."
    )
  }

  /** The smoke estimate: query embeddings, QueryVectors, GetIndex, and text GETs. */
  def smokeCost(
      pricing: Pricing,
      inputTokens: Long,
      queries: Long,
      indexCalls: Long,
      textReads: Long
  ): CostEstimate = {
    import CostEstimate.line
    CostEstimate(
      pricing.currency,
      Vector(
        line(
          pricing,
          "Bedrock Titan input tokens (query embeddings)",
          Pricing.BedrockTitanPer1kInputTokens,
          BigDecimal(inputTokens),
          "input tokens",
          BigDecimal(1000)
        ),
        line(
          pricing,
          "S3 Vectors QueryVectors requests",
          Pricing.S3VectorsQueryPer1kRequests,
          BigDecimal(queries),
          "requests",
          BigDecimal(1000)
        ),
        line(
          pricing,
          "S3 Vectors GetIndex requests",
          Pricing.S3VectorsGetPer1kRequests,
          BigDecimal(indexCalls),
          "requests",
          BigDecimal(1000)
        ),
        line(
          pricing,
          "S3 GET requests (hit texts)",
          Pricing.S3GetPer1k,
          BigDecimal(textReads),
          "requests",
          BigDecimal(1000)
        )
      ),
      "Excludes the QueryVectors per-TB data-processing charge and data transfer. " +
        "GB = 2^30 bytes."
    )
  }
}

/**
 * The executable: `scholarchain.services.ingestion.EmbeddingIngestionMain <mode> [flags]`. Output
 * goes to standard output (UTF-8); logging is configured to standard error at WARN.
 */
object EmbeddingIngestionMain {
  def main(args: Array[String]): Unit = {
    val stdout = new PrintStream(new FileOutputStream(FileDescriptor.out), true, "UTF-8")
    val code =
      new IngestionApp(sys.env, SdkBackends, line => stdout.println(line), Ticker.system)
        .run(args.toVector)
    stdout.flush()
    sys.exit(code)
  }
}
