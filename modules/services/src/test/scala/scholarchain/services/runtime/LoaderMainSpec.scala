package scholarchain.services.runtime

import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.api.MemoryItemStore
import scholarchain.services.ingestion.MemObjects
import scholarchain.services.runtime.RuntimeTestSupport.*
import scholarchain.storage.items.{ItemWriteOutcome, Tables}
import scholarchain.storage.loaders._
import scholarchain.storage.ports._

/** The loader entry point: arguments, run-ID check, loader wiring, and exit codes (no AWS). */
class LoaderMainSpec extends AnyFunSuite {

  /** Objects whose every HEAD fails transiently (an unavailable S3). */
  final class UnavailableObjects extends ObjectStore {
    private val inner = new MemObjects
    def head(location: ObjectLocation): Either[StorageError, Option[ObjectHead]] =
      Left(StorageError.Transient("HeadObject", "503 SlowDown"))
    def openStream(location: ObjectLocation): Either[StorageError, InputStream] =
      Left(StorageError.Transient("GetObject", "503 SlowDown"))
    def putIfAbsent(
        location: ObjectLocation,
        body: Array[Byte],
        sha256Base64: String,
        metadata: Map[String, String]
    ) = inner.putIfAbsent(location, body, sha256Base64, metadata)
    def createMultipartUpload(l: ObjectLocation, m: Map[String, String]) =
      inner.createMultipartUpload(l, m)
    def uploadPart(u: MultipartUpload, n: Int, b: Array[Byte], s: String) =
      inner.uploadPart(u, n, b, s)
    def completeMultipartUploadIfAbsent(u: MultipartUpload, p: Vector[UploadedPart]) =
      inner.completeMultipartUploadIfAbsent(u, p)
    def abortMultipartUpload(u: MultipartUpload) = inner.abortMultipartUpload(u)
    def read(location: ObjectLocation, maxBytes: Long) =
      Left(StorageError.Transient("GetObject", "503 SlowDown"))
  }

  final class Backends(objectStore: ObjectStore = new MemObjects) extends LoaderBackends {
    val calls: mutable.Buffer[String] = mutable.Buffer.empty
    val store = new MemoryItemStore(Map.empty)
    def items(region: String): ItemStore = { calls += "items"; store }
    def objects(region: String): ObjectStore = { calls += "objects"; objectStore }
    def bulkLoader(endpoint: String, region: String): GraphBulkLoader = {
      calls += "bulkLoader"
      new GraphBulkLoader {
        def start(request: BulkLoadRequest): Either[StorageError, String] =
          Left(StorageError.Permanent("StartLoaderJob", "not in tests"))
        def status(
            loadId: String,
            includeErrors: Boolean,
            errorsPerPage: Int
        ): Either[StorageError, LoadJobStatus] =
          Left(StorageError.Permanent("GetLoaderJobStatus", "not in tests"))
      }
    }
  }

  private def run(env: Map[String, String], b: LoaderBackends, args: String*) = {
    val out = mutable.Buffer.empty[String]
    val code = new LoaderApp(env, b, line => out += line).run(args.toVector)
    (code, out.toVector)
  }

  private def summary(out: Vector[String]) = ujson.read(out.head)

  /** A run directory whose load manifest for `target` holds `json`. */
  private def runDir(target: String, json: String): (Path, String) = {
    val dir = Files.createTempDirectory("loader-run")
    val m = dir.resolve("_reports").resolve("load-manifests").resolve(s"$target.json")
    Files.createDirectories(m.getParent)
    Files.write(m, json.getBytes(StandardCharsets.UTF_8))
    (dir, m.toString)
  }

  private val Ok = s"""{"runId":"$RunIdValue"}"""

  test("argument parsing: target, --manifest, and --run-id are required (exit 2, nothing read)") {
    val b = new Backends
    val m = "s3://bucket-a/runs/r1/_reports/load-manifests/dynamodb.json"
    Vector(
      Vector("--manifest", m, "--run-id", RunIdValue),
      Vector("dynamodb", "--run-id", RunIdValue),
      Vector("dynamodb", "--manifest", m),
      Vector("dynamodb", "--manifest", m, "--run-id", "run-1"),
      Vector("dynamodb", "--manifest", m, "--run-id"),
      Vector("dynamodb", "--manifest", m, "--run-id", RunIdValue, "--execute"),
      Vector("neptune", "--manifest", m, "--run-id", RunIdValue),
      Vector(
        "dynamodb",
        "--manifest",
        "s3://bucket-a/runs/r1/dynamodb.json",
        "--run-id",
        RunIdValue
      )
    ).foreach { args =>
      val (code, out) = run(Env, b, args*)
      assert(code == LoaderExit.Usage, args)
      assert(out.last == "DONE target=unknown status=USAGE exit=2", args)
    }
    assert(b.calls.isEmpty)
    val ok = LoaderCommand.parse(Vector("serving-rows", "--manifest", m, "--run-id", RunIdValue))
    assert(ok.map(_.runDirectory) == Right(Right("s3://bucket-a/runs/r1")))
    val nep = "s3://bucket-a/runs/r1/_reports/load-manifests/neptune.json"
    assert(
      LoaderCommand.parse(Vector("neptune", "--manifest", nep, "--run-id", RunIdValue)).isRight
    )
  }

  test("configuration problems exit 3 before any store is contacted") {
    val b = new Backends
    val (dir, m) = runDir("dynamodb", Ok)
    val (code, out) = run(
      Env - "SCHOLARCHAIN_NEPTUNE_LOAD_ROLE_ARN",
      b,
      "dynamodb",
      "--manifest",
      m,
      "--run-id",
      RunIdValue
    )
    assert(code == LoaderExit.ConfigRefused)
    assert(summary(out)("problems").arr.exists(_.str.contains("load-role-arn")))
    val (code2, _) = run(
      Env - "SCHOLARCHAIN_CONFIG_FILE",
      b,
      "neptune",
      "--manifest",
      m.replace("dynamodb.json", "neptune.json"),
      "--run-id",
      RunIdValue
    )
    assert(code2 == LoaderExit.ConfigRefused)
    assert(b.calls.isEmpty)
    assert(Files.isDirectory(dir))
  }

  test("a manifest of another run, or none, is VALIDATION_FAILED (exit 4) before any write") {
    val b = new Backends
    val other = "run:v1:" + ("cd" * 32)
    val (_, m) = runDir("dynamodb", s"""{"runId":"$other"}""")
    val (code, out) = run(Env, b, "dynamodb", "--manifest", m, "--run-id", RunIdValue)
    assert(code == LoaderExit.ValidationFailed)
    assert(summary(out)("problems")(0).str.contains("runId is not --run-id"))
    val (_, n) = runDir("dynamodb", Ok)
    val missing = n.replace("dynamodb.json", "neptune.json")
    val (code2, out2) = run(Env, b, "neptune", "--manifest", missing, "--run-id", RunIdValue)
    assert(
      code2 == LoaderExit.ValidationFailed && summary(out2)("problems")(0).str.endsWith("missing")
    )
    assert(!b.calls.contains("items"))
  }

  test("each target runs its storage loader: an invalid manifest of the right run is refused") {
    Vector("dynamodb", "serving-rows", "neptune").foreach { target =>
      val b = new Backends
      val file = if (target == "neptune") "neptune" else "dynamodb"
      val (_, m) = runDir(file, Ok)
      val (code, out) = run(Env, b, target, "--manifest", m, "--run-id", RunIdValue)
      assert(code == LoaderExit.ValidationFailed, out)
      val s = summary(out)
      assert(s("loadStatus").str == "REFUSED", s)
      assert(s("refusal").arr.nonEmpty, s)
      assert(s("target").str == target)
      assert(out.last == s"DONE target=$target status=VALIDATION_FAILED exit=4")
      assert(b.calls.contains("items"))
      assert(b.calls.contains("bulkLoader") == (target == "neptune"))
    }
  }

  test("an unavailable store while reading the manifest is RETRYABLE (exit 5)") {
    val b = new Backends(new UnavailableObjects)
    val dir = Files.createTempDirectory("loader-conf")
    val conf = overlay(
      dir,
      "scholarchain.storage-loader.retry { max-attempts = 2, base-delay-ms = 1, max-delay-ms = 2 }"
    )
    val (code, out) = run(
      Env,
      b,
      "dynamodb",
      "--manifest",
      "s3://bucket-a/runs/r1/_reports/load-manifests/dynamodb.json",
      "--run-id",
      RunIdValue,
      "--config",
      conf.toString
    )
    assert(code == LoaderExit.Retryable, out)
    assert(!out.mkString.contains("SlowDown"))
  }

  private val key = ItemKey(Tables.ArtifactRegistry.keys, RunIdValue, "dynamodb#t")
  private def rejected(r: RejectReason) = ItemWriteOutcome.Rejected("t", key, r, "d")

  test("exit code of a DynamoDB report: complete, retryable store failures, permanent rejects") {
    def report(
        status: StagingStatus,
        os: Vector[ItemWriteOutcome],
        ledger: Vector[String] = Vector.empty
    ) =
      ItemLoadReport(Some(RunIdValue), status, os, Vector.empty, ledger)
    val created = ItemWriteOutcome.Created("t", key, "sha256:x", 1L)
    assert(LoaderExit.of(report(StagingStatus.Complete, Vector(created))) == LoaderExit.Ok)
    assert(
      LoaderExit.of(report(StagingStatus.Refused, Vector.empty)) == LoaderExit.ValidationFailed
    )
    assert(
      LoaderExit.of(
        report(StagingStatus.Incomplete, Vector(rejected(RejectReason.StoreFailure)))
      ) ==
        LoaderExit.Retryable
    )
    assert(
      LoaderExit.of(report(StagingStatus.Incomplete, Vector(created), Vector("ledger down"))) ==
        LoaderExit.Retryable
    )
    assert(
      LoaderExit.of(
        report(
          StagingStatus.Incomplete,
          Vector(rejected(RejectReason.StoreFailure), rejected(RejectReason.HashMismatch))
        )
      ) == LoaderExit.ValidationFailed
    )
    val conflict = ItemWriteOutcome.Conflict("t", key, Some("sha256:a"), "sha256:b", "differs")
    assert(
      LoaderExit.of(
        report(StagingStatus.Incomplete, Vector(conflict))
      ) == LoaderExit.ValidationFailed
    )
  }

  test("exit code of a Neptune report: unfinished jobs retry, failed jobs and bad rows do not") {
    def report(parts: Vector[LoadPartResult], rejects: Vector[RejectReason] = Vector.empty) =
      GraphLoadReport(
        Some(RunIdValue),
        if (parts.forall(_.isInstanceOf[LoadPartResult.AlreadyLoaded]) && rejects.isEmpty)
          StagingStatus.Complete
        else StagingStatus.Incomplete,
        1,
        1,
        rejects.map(r => scholarchain.storage.graph.RowReject("row", r, "d")),
        Vector.empty,
        parts,
        Vector.empty,
        Vector.empty,
        Vector.empty
      )
    val marker = ObjectLocation("b", "k")
    val status = LoadJobStatus("l1", "LOAD_FAILED", 1L, 0L, 0L, 1L, Vector.empty)
    assert(
      LoaderExit.of(report(Vector(LoadPartResult.AlreadyLoaded("nodes", marker)))) == LoaderExit.Ok
    )
    assert(
      LoaderExit.of(
        report(
          Vector(
            LoadPartResult.Ran("nodes", "l1", JobOutcome.NotFinished("l1", "LOAD_IN_PROGRESS", 120))
          )
        )
      ) ==
        LoaderExit.Retryable
    )
    assert(
      LoaderExit.of(
        report(Vector(LoadPartResult.Ran("nodes", "l1", JobOutcome.Failed(status, 3, None))))
      ) ==
        LoaderExit.ValidationFailed
    )
    assert(
      LoaderExit.of(
        report(Vector(LoadPartResult.StartFailed("nodes", StorageError.Transient("Start", "x"))))
      ) ==
        LoaderExit.Retryable
    )
    assert(
      LoaderExit.of(
        report(
          Vector(LoadPartResult.StartFailed("nodes", StorageError.Permanent("Start", "denied")))
        )
      ) ==
        LoaderExit.ValidationFailed
    )
    assert(
      LoaderExit.of(
        report(
          Vector(LoadPartResult.AlreadyLoaded("nodes", marker)),
          Vector(RejectReason.DanglingEdge)
        )
      ) ==
        LoaderExit.ValidationFailed
    )
  }
}
