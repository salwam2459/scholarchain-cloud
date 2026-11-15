package scholarchain.services.runtime

import java.io.{FileDescriptor, FileOutputStream, IOException, PrintStream}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import java.time.Clock

import scala.util.Try
import scala.util.control.NonFatal

import com.typesafe.config.Config

import scholarchain.core.{LoadManifest, LoadTarget, RunId}
import scholarchain.core.config.{ConfigGroup, ConfigLoader, StorageSettings}
import scholarchain.storage.config._
import scholarchain.storage.dynamodb.DynamoDbItemStore
import scholarchain.storage.items.{ArtifactRegistryTable, ConditionalItemWriter, ItemWriteOutcome}
import scholarchain.storage.items.RunLedgerTable
import scholarchain.storage.loaders._
import scholarchain.storage.neptune.{NeptuneBulkLoader, NeptuneData}
import scholarchain.storage.objects.{
  LocalRunDirectory,
  ObjectStoreRunDirectory,
  VersionedObjectWriter,
  WriteOutcome
}
import scholarchain.storage.ports._
import scholarchain.storage.retry.{Retrier, Sleeper}
import scholarchain.storage.rows.JsonLinesRowSource
import scholarchain.storage.s3.S3ObjectStore
import scholarchain.storage.serving.ServingRowLoader

/**
 * The exit codes of [[LoaderMain]]. Every run prints one JSON summary line and one `DONE` line.
 *
 * | code | name              | meaning                                                                                                                                                                             | retry?                                             |
 * |:-----|:------------------|:------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|:---------------------------------------------------|
 * | 0    | OK                | the load completed (or was already complete: every write Unchanged)                                                                                                                 | no                                                 |
 * | 1    | FAILED            | an unexpected failure inside the entry point                                                                                                                                        | inspect                                            |
 * | 2    | USAGE             | the command line is invalid; nothing was read                                                                                                                                       | no                                                 |
 * | 3    | CONFIG_REFUSED    | the configuration was refused; no store was contacted                                                                                                                               | no                                                 |
 * | 4    | VALIDATION_FAILED | the manifest, its run ID, a file, a row, or a stored item was refused, a write conflicted, or a Neptune load job failed                                                             | no (fix the data or decide)                        |
 * | 5    | RETRYABLE         | only transient store failures: the store was unavailable, retries were exhausted, a Neptune job did not finish or its status was unreadable, or the run ledger could not be written | yes, the same command (every loader is idempotent) |
 */
object LoaderExit {
  val Ok = 0
  val Failed = 1
  val Usage = 2
  val ConfigRefused = 3
  val ValidationFailed = 4
  val Retryable = 5

  def name(code: Int): String = code match {
    case Ok               => "OK"
    case Failed           => "FAILED"
    case Usage            => "USAGE"
    case ConfigRefused    => "CONFIG_REFUSED"
    case ValidationFailed => "VALIDATION_FAILED"
    case Retryable        => "RETRYABLE"
    case _                => "UNKNOWN"
  }

  /** Reject reasons a rerun can clear without any data change. */
  val RetryableReasons: Set[RejectReason] =
    Set(RejectReason.StoreFailure, RejectReason.LoadNotFinished)

  def transient(e: StorageError): Boolean = e match {
    case _: StorageError.RetriesExhausted => true
    case other                            => other.transient
  }

  private def itemFailures(os: Vector[ItemWriteOutcome]): (Int, Int) =
    os.foldLeft((0, 0)) {
      case ((p, r), ItemWriteOutcome.Rejected(_, _, reason, _)) =>
        if (RetryableReasons.contains(reason)) (p, r + 1) else (p + 1, r)
      case ((p, r), _: ItemWriteOutcome.Conflict) => (p + 1, r)
      case (acc, _)                               => acc
    }

  private def decide(permanent: Int, retryable: Int): Int =
    if (permanent > 0) ValidationFailed else if (retryable > 0) Retryable else Ok

  /** The exit code of a DynamoDB (registration or serving-row) load report. */
  def of(r: ItemLoadReport): Int = r.status match {
    case StagingStatus.Refused => ValidationFailed
    case _ =>
      val (p1, r1) = itemFailures(r.outcomes)
      val (p2, r2) = itemFailures(r.rowFailures)
      val code = decide(p1 + p2, r1 + r2 + r.ledgerErrors.size)
      if (code == Ok && r.status != StagingStatus.Complete) Retryable else code
  }

  /** The exit code of a Neptune load report. */
  def of(r: GraphLoadReport): Int = r.status match {
    case StagingStatus.Refused => ValidationFailed
    case _ =>
      val rows = r.rejects.map(_.reason)
      val staged = r.staged.collect { case w: WriteOutcome.Rejected => w.reason }
      val (pr, rr) = (rows ++ staged).partition(x => !RetryableReasons.contains(x))
      val parts = r.parts.map {
        case LoadPartResult.StartFailed(_, e) => if (transient(e)) (0, 1) else (1, 0)
        case LoadPartResult.Ran(_, _, o) =>
          o match {
            case _: JobOutcome.Completed => (0, 0)
            case _: JobOutcome.Failed    => (1, 0)
            case _                       => (0, 1)
          }
        case _ => (0, 0)
      }
      val (pg, rg) = itemFailures(r.registrations)
      val code = decide(
        pr.size + parts.map(_._1).sum + pg,
        rr.size + parts.map(_._2).sum + rg + r.ledgerErrors.size
      )
      if (code == Ok && r.status != StagingStatus.Complete) Retryable else code
  }
}

/** The parsed loader command line. */
final case class LoaderCommand(
    target: String,
    manifest: String,
    runId: String,
    configFile: Option[String]
) {

  /** The load manifest the target reads (the serving rows come from the DynamoDB manifest). */
  def manifestTarget: LoadTarget =
    if (target == LoaderCommand.Neptune) LoadTarget.Neptune else LoadTarget.DynamoDb

  /** The run directory: the manifest location without its fixed relative path. */
  def runDirectory: Either[String, String] = {
    val rel = LoadManifest.relativePath(manifestTarget)
    val m = manifest.replace('\\', '/')
    if (m.endsWith("/" + rel) && m.length > rel.length + 1)
      Right(manifest.substring(0, manifest.length - rel.length - 1))
    else Left(s"--manifest must end with /$rel for target $target")
  }
}

object LoaderCommand {
  val DynamoDb = "dynamodb"
  val ServingRows = "serving-rows"
  val Neptune = "neptune"
  val Targets: Vector[String] = Vector(DynamoDb, ServingRows, Neptune)

  val Usage: String =
    "usage: <dynamodb | serving-rows | neptune> --manifest <s3://bucket/prefix/_reports/load-manifests/<dynamodb|neptune>.json or a local path> --run-id <run:v1:...> [--config <file>]"

  /** `s3://<bucket>/<prefix>`: a bucket name of 3 to 63 lower-case letters, digits, `.`, `-`. */
  val S3Uri: scala.util.matching.Regex = "s3://([a-z0-9][a-z0-9.-]{1,61}[a-z0-9])/(.*)".r

  /**
   * Why the run directory `dir` (the manifest location without its fixed relative path) is no
   * usable location, checked before anything is read (USAGE): a location that starts with `s3:` in
   * any case must be a well-formed S3 URI whose prefix has no `.` or `..` segment (S3 keys are
   * literal, so such a segment would never mean what it says); anything else must be a path this
   * platform can form (on Windows `s3:/bucket/...` cannot). The value is never echoed.
   */
  def locationProblem(dir: String): Option[String] =
    dir match {
      case S3Uri(_, prefix) =>
        if (prefix.split("/", -1).exists(s => s == "." || s == ".."))
          Some("--manifest: an S3 URI with a '.' or '..' segment")
        else None
      case p if p.take(3).equalsIgnoreCase("s3:") => Some("--manifest: malformed S3 URI")
      case p =>
        try { java.nio.file.Paths.get(p); None }
        catch {
          case _: java.nio.file.InvalidPathException =>
            Some("--manifest: not a valid local path on this platform")
        }
    }

  def parse(args: Vector[String]): Either[Vector[String], LoaderCommand] = {
    val errors = Vector.newBuilder[String]
    var target: Option[String] = None
    val flags = scala.collection.mutable.Map.empty[String, String]
    var i = 0
    while (i < args.size) {
      args(i) match {
        case f @ ("--manifest" | "--run-id" | "--config") =>
          if (i + 1 >= args.size || args(i + 1).startsWith("--")) errors += s"$f needs a value"
          else if (flags.contains(f)) { errors += s"$f given twice"; i += 1 }
          else { flags(f) = args(i + 1); i += 1 }
        case t if Targets.contains(t) && target.isEmpty => target = Some(t)
        case other => errors += s"unexpected argument '${other.take(64)}'"
      }
      i += 1
    }
    if (target.isEmpty) errors += s"a target is required: ${Targets.mkString(", ")}"
    if (!flags.contains("--manifest")) errors += "--manifest is required"
    flags.get("--run-id") match {
      case None => errors += "--run-id is required"
      case Some(r) if !RunId.isWellFormed(r) =>
        errors += "--run-id is not a core run ID (run:v1:...)"
      case _ => ()
    }
    val cmd = for {
      t <- target
      m <- flags.get("--manifest")
      r <- flags.get("--run-id")
    } yield LoaderCommand(t, m, r, flags.get("--config"))
    cmd.foreach { c =>
      c.runDirectory match {
        case Left(p)    => errors += p
        case Right(dir) => locationProblem(dir).foreach(errors += _)
      }
    }
    val all = errors.result()
    if (all.nonEmpty) Left(all :+ Usage) else Right(cmd.get)
  }
}

/** The networked ports of the loaders (fakes in tests, storage's SDK adapters in production). */
trait LoaderBackends {
  def items(region: String): ItemStore
  def objects(region: String): ObjectStore
  def bulkLoader(endpoint: String, region: String): GraphBulkLoader
}

/** storage's AWS SDK adapters; credentials from the SDK default chain (the ECS task role). */
object SdkLoaderBackends extends LoaderBackends {
  def items(region: String): ItemStore = new DynamoDbItemStore(DynamoDbItemStore.client(region))
  def objects(region: String): ObjectStore = new S3ObjectStore(S3ObjectStore.client(region))
  def bulkLoader(endpoint: String, region: String): GraphBulkLoader =
    new NeptuneBulkLoader(NeptuneData.client(endpoint, region))
}

/** The loader settings, read offline. */
final case class LoaderSettings(
    region: String,
    core: StorageSettings,
    storage: StorageLoaderSettings,
    jsonl: JsonLinesSettings,
    keyScan: ItemKeyScanSettings,
    serving: Option[(ServingTableNames, ServingLoadSettings)]
) {
  def tables: DynamoDbTableNames =
    DynamoDbTableNames.resolve(core.dynamoDbTablePrefix, storage.dynamodb.tables)
}

/**
 * The loader entry point logic (Phase 13): it wires storage's [[DynamoDbManifestLoader]] (with its
 * [[ItemKeyScan]], and with [[ServingRowLoader]] for `serving-rows`) and [[NeptuneManifestLoader]]
 * from configuration, and changes none of their behavior.
 *
 * Before any loader runs, the manifest at `--manifest` is read (bounded by the target's
 * `max-manifest-bytes`) and its `runId` must equal `--run-id`; a different run is refused
 * (VALIDATION_FAILED) before anything is written. A transient failure reading it is RETRYABLE.
 * Every bound comes from the deployment file: storage-loader `retry`, `s3`, `dynamodb`, `neptune`,
 * `jsonl`, `item-key-scan`, and for `serving-rows` `serving.tables` and `serving.load`.
 */
final class LoaderApp(
    env: Map[String, String],
    backends: LoaderBackends,
    out: String => Unit,
    clock: Clock = Clock.systemUTC()
) {

  def run(args: Vector[String]): Int =
    LoaderCommand.parse(args) match {
      case Left(problems) =>
        finish("unknown", LoaderExit.Usage, ujson.Obj("problems" -> arr(problems)))
      case Right(cmd) =>
        try
          settings(cmd) match {
            case Left(problems) =>
              finish(cmd.target, LoaderExit.ConfigRefused, ujson.Obj("problems" -> arr(problems)))
            case Right(s) => load(cmd, s)
          }
        catch {
          case NonFatal(e) =>
            finish(cmd.target, LoaderExit.Failed, ujson.Obj("error" -> e.getClass.getName))
        }
    }

  private def arr(xs: Vector[String]) = ujson.Arr.from(xs.map(ujson.Str(_)))

  private def finish(target: String, code: Int, detail: ujson.Obj): Int = {
    val name = LoaderExit.name(code)
    detail("kind") = "loader-summary"
    detail("target") = target
    detail("status") = name
    detail("exitCode") = code
    out(ujson.write(detail))
    out(s"DONE target=$target status=$name exit=$code")
    code
  }

  private def settings(cmd: LoaderCommand): Either[Vector[String], LoaderSettings] =
    DeploymentConfig.path(env, cmd.configFile).flatMap { path =>
      val effective = env.updated(ConfigLoader.ConfigFileEnvVar, path)
      ConfigLoader.load(effective, Set(ConfigGroup.Storage)) match {
        case Left(errors) => Left(errors.map(e => s"${e.key}: ${e.message}"))
        case Right(loaded) =>
          loaded.config.storage match {
            case None => Left(Vector("core configuration: storage group missing"))
            case Some(core) =>
              DeploymentConfig
                .load(path, effective)
                .flatMap(file => fromFile(cmd, loaded.config.aws.region, core, file))
          }
      }
    }

  private def fromFile(
      cmd: LoaderCommand,
      region: String,
      core: StorageSettings,
      file: Config
  ): Either[Vector[String], LoaderSettings] = {
    val storage = StorageLoaderSettings.fromConfig(file, core.vectorIndexes)
    val jsonl = RowSourceSettings.jsonLines(file)
    val scan = RowSourceSettings.itemKeyScan(file)
    val serving: Either[Vector[String], Option[(ServingTableNames, ServingLoadSettings)]] =
      if (cmd.target != LoaderCommand.ServingRows) Right(None)
      else
        (ServingSettings.tables(file), ServingSettings.load(file)) match {
          case (Right(t), Right(l)) =>
            Right(Some((ServingTableNames.resolve(core.dynamoDbTablePrefix, t), l)))
          case (a, b) => Left(a.left.toOption.toVector.flatten ++ b.left.toOption.toVector.flatten)
        }
    val problems = Vector(storage, jsonl, scan, serving).flatMap(_.left.toOption).flatten
    if (problems.nonEmpty) Left(problems.distinct)
    else
      Right(
        LoaderSettings(
          region,
          core,
          storage.toOption.get,
          jsonl.toOption.get,
          scan.toOption.get,
          serving.toOption.get
        )
      )
  }

  private def load(cmd: LoaderCommand, s: LoaderSettings): Int = {
    val retrier = Retrier(s.storage.retry)
    val dir = cmd.runDirectory.toOption.get
    lazy val objects = backends.objects(s.region)
    val run: Either[String, RunDirectory] = LoaderCommand.locationProblem(dir) match {
      case Some(p) => Left(p)
      case None =>
        dir match {
          case LoaderCommand.S3Uri(bucket, prefix) =>
            Right(new ObjectStoreRunDirectory(objects, bucket, prefix, retrier, _ => ()))
          case p if Files.isDirectory(Paths.get(p)) => Right(new LocalRunDirectory(Paths.get(p)))
          case _ => Left("--manifest: the run directory does not exist")
        }
    }
    run match {
      case Left(p) => finish(cmd.target, LoaderExit.Usage, ujson.Obj("problems" -> arr(Vector(p))))
      case Right(r) =>
        val bound =
          if (cmd.target == LoaderCommand.Neptune) s.storage.s3.maxManifestBytes
          else s.storage.dynamodb.maxManifestBytes
        checkRunId(r, cmd, bound) match {
          case Left((code, why)) =>
            finish(
              cmd.target,
              code,
              ujson.Obj("runDirectory" -> r.describe, "problems" -> arr(Vector(why)))
            )
          case Right(()) => execute(cmd, s, r, retrier, objects)
        }
    }
  }

  /** Reads the manifest's `runId` and compares it with `--run-id`. */
  private def checkRunId(
      run: RunDirectory,
      cmd: LoaderCommand,
      maxBytes: Long
  ): Either[(Int, String), Unit] = {
    val path = LoadManifest.relativePath(cmd.manifestTarget)
    run.source(path) match {
      case Left(e) if LoaderExit.transient(e) =>
        Left(
          (LoaderExit.Retryable, s"$path: the store is unavailable (${e.getClass.getSimpleName})")
        )
      case Left(e)     => Left((LoaderExit.ValidationFailed, s"$path: ${e.getClass.getSimpleName}"))
      case Right(None) => Left((LoaderExit.ValidationFailed, s"$path: missing"))
      case Right(Some(src)) if src.length > maxBytes =>
        Left((LoaderExit.ValidationFailed, s"$path: above max-manifest-bytes $maxBytes"))
      case Right(Some(src)) =>
        val bytes =
          try {
            val in = src.openStream()
            try Right(in.readNBytes(maxBytes.toInt + 1))
            finally in.close()
          } catch { case e: IOException => Left(e.getClass.getSimpleName) }
        bytes match {
          case Left(why) => Left((LoaderExit.Retryable, s"$path: read failed ($why)"))
          case Right(b) =>
            Try(ujson.read(new String(b, StandardCharsets.UTF_8))("runId").str).toOption match {
              case None =>
                Left((LoaderExit.ValidationFailed, s"$path: no runId (not a load manifest)"))
              case Some(id) if id != cmd.runId =>
                Left((LoaderExit.ValidationFailed, s"$path: the manifest's runId is not --run-id"))
              case Some(_) => Right(())
            }
        }
    }
  }

  private def execute(
      cmd: LoaderCommand,
      s: LoaderSettings,
      run: RunDirectory,
      retrier: Retrier,
      objects: => ObjectStore
  ): Int = {
    val items = backends.items(s.region)
    val dynamo = s.storage.dynamodb
    val writer = new ConditionalItemWriter(items, retrier, dynamo)
    val registry = new ArtifactRegistryTable(items, s.tables.artifactRegistry, writer, dynamo)
    val rows = new JsonLinesRowSource(s.jsonl, retrier, _ => ())
    val ledger = new RunLedgerTable(
      items,
      s.tables.runLedger,
      retrier,
      dynamo,
      clock,
      RunLedgerTable.newSessionId(),
      s"services.loader.${cmd.target}"
    )
    cmd.target match {
      case LoaderCommand.Neptune =>
        val loader = new NeptuneManifestLoader(
          new VersionedObjectWriter(objects, retrier, s.storage.s3),
          objects,
          S3Buckets.fromCore(s.core),
          backends.bulkLoader(s.core.neptuneEndpoint, s.region),
          rows,
          registry,
          s.storage,
          s.region,
          retrier,
          Sleeper.thread,
          ledger
        )
        val r = loader.load(run)
        val code = verified(LoaderExit.of(r), r.runId, cmd)
        finish(
          cmd.target,
          code,
          ujson.Obj(
            "runDirectory" -> run.describe,
            "runId" -> r.runId.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
            "loadStatus" -> r.status.wire,
            "nodes" -> r.nodes,
            "edges" -> r.edges,
            "rowRejects" -> r.rejects.size,
            "parts" -> arr(r.parts.map(partText)),
            "registrations" -> r.registrations.size,
            "refusal" -> arr(r.refusal),
            "ledgerErrors" -> r.ledgerErrors.size
          )
        )
      case target =>
        val serving = s.serving.map { case (t, l) => new ServingRowLoader(writer, rows, t, l) }
        val loader = new DynamoDbManifestLoader(
          registry,
          s.tables.artifactRegistry,
          s.storage,
          ledger,
          Some(ItemKeyScan(rows, s.keyScan)),
          serving
        )
        val r = loader.load(run)
        val code = verified(LoaderExit.of(r), r.runId, cmd)
        finish(
          target,
          code,
          ujson.Obj(
            "runDirectory" -> run.describe,
            "runId" -> r.runId.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
            "loadStatus" -> r.status.wire,
            "created" -> r.created.size,
            "unchanged" -> r.unchanged.size,
            "conflicts" -> r.conflicts.size,
            "rejected" -> r.rejected.size,
            "servedTables" -> r.rows.size,
            "rowFailures" -> r.rowFailures.size,
            "refusal" -> arr(r.refusal),
            "ledgerErrors" -> r.ledgerErrors.size
          )
        )
    }
  }

  /** A report of another run than `--run-id` is a validation failure, whatever else it says. */
  private def verified(code: Int, reported: Option[String], cmd: LoaderCommand): Int =
    if (reported.exists(_ != cmd.runId)) LoaderExit.ValidationFailed else code

  private def partText(p: LoadPartResult): String = p match {
    case LoadPartResult.AlreadyLoaded(part, _) => s"$part:ALREADY_LOADED"
    case LoadPartResult.Ran(part, _, o)        => s"$part:${o.getClass.getSimpleName.toUpperCase}"
    case LoadPartResult.StartFailed(part, e)   => s"$part:START_FAILED:${e.getClass.getSimpleName}"
    case LoadPartResult.NotAttempted(part, _)  => s"$part:NOT_ATTEMPTED"
  }
}

/**
 * The executable: `scholarchain.services.runtime.LoaderMain <dynamodb | serving-rows | neptune>
 * --manifest <location> --run-id <run ID> [--config <file>]`; exit codes in [[LoaderExit]].
 */
object LoaderMain {
  def main(args: Array[String]): Unit = {
    val stdout = new PrintStream(new FileOutputStream(FileDescriptor.out), true, "UTF-8")
    val code =
      new LoaderApp(sys.env, SdkLoaderBackends, line => stdout.println(line)).run(args.toVector)
    stdout.flush()
    sys.exit(code)
  }
}
