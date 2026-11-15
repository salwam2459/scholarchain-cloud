package scholarchain.tests.runtime

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.runtime.{LoaderApp, LoaderExit}
import scholarchain.storage.ports.ObjectLocation
import scholarchain.tests.runtime.RuntimeKit.*

/**
 * Phase 13 adversarial suite for the loader entry point `scholarchain.services.runtime.LoaderMain`
 * (owner of the code under test: service-engineer; WO-13-01 `LoaderExit` table).
 *
 * Requirements:
 *   - R-P13-LOADER-USAGE: a missing, duplicate, valueless, or unknown argument, a second target, or
 *     a manifest path of another target is USAGE (exit 2); nothing is read and no networked port is
 *     even built.
 *   - R-P13-LOADER-CONFIG: a refused configuration is CONFIG_REFUSED (exit 3) before any store is
 *     contacted; a usage problem is reported first (exit 2) even when the configuration is bad.
 *   - R-P13-LOADER-RUNID: the manifest's `runId` must equal `--run-id`; a manifest of another run,
 *     one without a runId, one that is not JSON, or one above `max-manifest-bytes` is
 *     VALIDATION_FAILED (exit 4) with only reads done: no item, object, or Neptune write, and the
 *     item store and bulk loader are never built.
 *   - R-P13-LOADER-TRAVERSAL: a manifest location with `..` segments never writes, never succeeds,
 *     and never reaches another bucket than the one named.
 *   - R-P13-LOADER-BOUNDED: an over-long argument is refused without being echoed back whole.
 *   - R-P13-LOADER-SECRET: no output line contains the API key value of the task environment.
 *   - Every run prints exactly one JSON summary line, then `DONE target=... status=... exit=<n>`.
 */
class LoaderMainHostileSpec extends AnyFunSuite {

  private val S3Dyn = "s3://p13-curated-bucket/runs/r1/_reports/load-manifests/dynamodb.json"
  private val S3Nep = "s3://p13-curated-bucket/runs/r1/_reports/load-manifests/neptune.json"

  private def run(env: Map[String, String], b: RecordingLoaderBackends, args: String*) = {
    val out = mutable.Buffer.empty[String]
    val code = new LoaderApp(env, b, line => out += line).run(args.toVector)
    (code, out.toVector)
  }

  /** The output contract: one JSON summary with the same exit code, then the DONE line. */
  private def assertContract(code: Int, out: Vector[String]): ujson.Value = {
    assert(out.size == 2, out)
    val s = ujson.read(out.head)
    assert(s("kind").str == "loader-summary", s)
    assert(s("exitCode").num.toInt == code, s)
    assert(s("status").str == LoaderExit.name(code), s)
    assert(
      out.last == s"DONE target=${s("target").str} status=${LoaderExit.name(code)} exit=$code",
      out
    )
    assert(!out.mkString.contains(ApiKeyValue), "R-P13-LOADER-SECRET: the API key was printed")
    s
  }

  private def plant(b: RecordingLoaderBackends, uri: String, json: String): Unit = {
    val rest = uri.stripPrefix("s3://")
    val (bucket, key) = rest.splitAt(rest.indexOf('/'))
    b.objectStore.plant(
      ObjectLocation(bucket, key.drop(1)),
      json.getBytes(StandardCharsets.UTF_8),
      Map.empty
    )
  }

  private def localRun(target: String, json: String): (Path, String) = {
    val dir = Files.createTempDirectory("p13-loader-run")
    val m = dir.resolve("_reports").resolve("load-manifests").resolve(s"$target.json")
    Files.createDirectories(m.getParent)
    Files.write(m, json.getBytes(StandardCharsets.UTF_8))
    (dir, m.toString)
  }

  private val Right1 = s"""{"runId":"$RunIdValue"}"""

  // ------------------------------------------------------------------ USAGE (exit 2)

  test("R-P13-LOADER-USAGE: missing, duplicate, valueless, unknown, or extra arguments exit 2") {
    val b = new RecordingLoaderBackends
    val cases: Vector[Vector[String]] = Vector(
      Vector(),
      Vector("dynamodb"),
      Vector("--manifest", S3Dyn, "--run-id", RunIdValue),
      Vector("dynamodb", "--run-id", RunIdValue),
      Vector("dynamodb", "--manifest", S3Dyn),
      Vector("dynamodb", "--manifest", S3Dyn, "--manifest", S3Dyn, "--run-id", RunIdValue),
      Vector("dynamodb", "--manifest", S3Dyn, "--run-id", RunIdValue, "--run-id", RunIdValue),
      Vector("dynamodb", "--manifest", S3Dyn, "--run-id", OtherRunId, "--run-id", RunIdValue),
      Vector(
        "dynamodb",
        "--manifest",
        S3Dyn,
        "--run-id",
        RunIdValue,
        "--config",
        "a",
        "--config",
        "b"
      ),
      Vector("dynamodb", "dynamodb", "--manifest", S3Dyn, "--run-id", RunIdValue),
      Vector("dynamodb", "neptune", "--manifest", S3Dyn, "--run-id", RunIdValue),
      Vector("dynamodb", "--manifest", "--run-id", RunIdValue),
      Vector("dynamodb", "--manifest", S3Dyn, "--run-id", "--config", "x"),
      Vector("dynamodb", "--manifest", S3Dyn, "--run-id", RunIdValue, "--config"),
      Vector("dynamodb", "--manifest", S3Dyn, "--run-id", RunIdValue, "--execute"),
      Vector("dynamodb", "--manifest", S3Dyn, "--run-id", RunIdValue, "--force"),
      Vector("DYNAMODB", "--manifest", S3Dyn, "--run-id", RunIdValue),
      Vector("dynamodb", "--MANIFEST", S3Dyn, "--run-id", RunIdValue),
      Vector("dynamodb", "--manifest=" + S3Dyn, "--run-id", RunIdValue),
      Vector("dynamodb", "--manifest", S3Dyn, "--run-id", "run:v1:not-hex"),
      Vector("dynamodb", "--manifest", S3Dyn, "--run-id", RunIdValue.toUpperCase),
      Vector("dynamodb", "--manifest", S3Dyn, "--run-id", s"$RunIdValue "),
      Vector("dynamodb", "--manifest", S3Dyn, "--run-id", s"$RunIdValue\n"),
      Vector("dynamodb", "--manifest", S3Dyn, "--run-id", "")
    )
    cases.foreach { args =>
      val (code, out) = run(Env, b, args*)
      assert(code == LoaderExit.Usage, s"$args -> $code $out")
      val s = assertContract(code, out)
      assert(s("problems").arr.nonEmpty, s)
    }
    assert(b.obtained.isEmpty, s"a networked port was built for a usage error: ${b.obtained}")
  }

  test("R-P13-LOADER-USAGE: a manifest path of another target, or a near-miss path, exits 2") {
    val b = new RecordingLoaderBackends
    val base = "s3://p13-curated-bucket/runs/r1"
    val cases: Vector[(String, String)] = Vector(
      "dynamodb" -> S3Nep,
      "serving-rows" -> S3Nep,
      "neptune" -> S3Dyn,
      "dynamodb" -> s"$base/_reports/load-manifests/dynamodb.json.bak",
      "dynamodb" -> s"$base/_reports/load-manifests/dynamodb.json/",
      "dynamodb" -> s"$base/_reports/load-manifests/DYNAMODB.json",
      "dynamodb" -> s"$base/_reports/load-manifests/xdynamodb.json",
      "dynamodb" -> s"$base/_reports/load-manifest/dynamodb.json",
      "dynamodb" -> s"$base/dynamodb.json",
      "dynamodb" -> "_reports/load-manifests/dynamodb.json",
      "dynamodb" -> "/_reports/load-manifests/dynamodb.json",
      "neptune" -> s"$base/_reports/load-manifests/neptune.jsonl",
      "dynamodb" -> ""
    )
    cases.foreach { case (target, m) =>
      val (code, out) = run(Env, b, target, "--manifest", m, "--run-id", RunIdValue)
      assert(code == LoaderExit.Usage, s"$target $m -> $code $out")
      assertContract(code, out)
    }
    assert(b.obtained.isEmpty, b.obtained)
  }

  test("R-P13-LOADER-USAGE: a malformed S3 URI or a missing local run directory exits 2, unread") {
    val b = new RecordingLoaderBackends
    val rel = "_reports/load-manifests/dynamodb.json"
    Vector(
      s"s3:///$rel",
      s"s3://UPPER-Bucket/r/$rel",
      s"s3://a/$rel",
      s"s3://-bad-/r/$rel",
      s"/no/such/p13/run/dir/$rel"
    ).foreach { m =>
      val (code, out) = run(Env, b, "dynamodb", "--manifest", m, "--run-id", RunIdValue)
      assert(code == LoaderExit.Usage, s"$m -> $code $out")
      assertContract(code, out)
    }
    assert(b.objectStore.calls.isEmpty, b.objectStore.calls)
    assert(!b.obtained.contains("items") && !b.obtained.contains("bulkLoader"), b.obtained)
  }

  test("R-P13-LOADER-USAGE: a location that is no valid local path (s3:/ typo) is 2, never 1") {
    // An operator typo with one slash ("s3:/bucket/...") is not an S3 URI, so it is taken as a
    // local path. Where the platform cannot even form that path (a ':' on Windows), the command
    // line is still invalid: USAGE (2), not an unexpected FAILED (1).
    val b = new RecordingLoaderBackends
    val rel = "_reports/load-manifests/dynamodb.json"
    Vector(s"s3:/p13-curated-bucket/r/$rel", s"s3:p13-curated-bucket/r/$rel").foreach { m =>
      val (code, out) = run(Env, b, "dynamodb", "--manifest", m, "--run-id", RunIdValue)
      assert(code == LoaderExit.Usage, s"$m -> $code $out")
      assertContract(code, out)
    }
    assert(b.obtained.isEmpty, b.obtained)
  }

  test("R-P13-LOADER-BOUNDED: over-long arguments are refused (exit 2) and never echoed whole") {
    val b = new RecordingLoaderBackends
    val huge = "x" * (1 << 20)
    val cases = Vector(
      Vector("dynamodb", "--manifest", S3Dyn, "--run-id", RunIdValue, huge),
      Vector(huge, "--manifest", S3Dyn, "--run-id", RunIdValue),
      Vector("dynamodb", "--manifest", S3Dyn, "--run-id", "run:v1:" + ("a" * 100000)),
      Vector("dynamodb", "--manifest", S3Dyn, "--run-id", RunIdValue, "--" + huge)
    )
    cases.foreach { args =>
      val (code, out) = run(Env, b, args*)
      assert(code == LoaderExit.Usage, s"${args.map(_.take(40))} -> $code")
      assertContract(code, out)
      assert(out.forall(_.length < 8192), s"an output line has ${out.map(_.length).max} chars")
    }
    assert(b.obtained.isEmpty, b.obtained)
  }

  // ------------------------------------------------------------------ CONFIG_REFUSED (exit 3)

  test("R-P13-LOADER-CONFIG: a refused configuration exits 3 before any store is contacted") {
    val b = new RecordingLoaderBackends
    plant(b, S3Dyn, Right1)
    val bad = Vector(
      Env - "SCHOLARCHAIN_CONFIG_FILE",
      Env + ("SCHOLARCHAIN_CONFIG_FILE" -> "   "),
      Env + ("SCHOLARCHAIN_CONFIG_FILE" -> "/no/such/p13/scholarchain.conf"),
      Env - "SCHOLARCHAIN_NEPTUNE_LOAD_ROLE_ARN",
      Env - "SCHOLARCHAIN_S3_ROOT_PREFIX",
      Env - "SCHOLARCHAIN_AWS_REGION",
      Env + ("SCHOLARCHAIN_CONFIG_FILE" -> standalone(
        "scholarchain { config-version = 1 "
      ).toString),
      Env + ("SCHOLARCHAIN_CONFIG_FILE" -> overlay("scholarchain.config-version = 99").toString),
      Env + ("SCHOLARCHAIN_CONFIG_FILE" ->
        overlay("scholarchain.storage-loader.retry.max-attempts = 0").toString),
      Env + ("SCHOLARCHAIN_CONFIG_FILE" ->
        overlay("scholarchain.storage-loader.dynamodb.max-manifest-bytes = -1").toString)
    )
    bad.zipWithIndex.foreach { case (env, i) =>
      Vector("dynamodb", "serving-rows").foreach { target =>
        val (code, out) = run(env, b, target, "--manifest", S3Dyn, "--run-id", RunIdValue)
        assert(code == LoaderExit.ConfigRefused, s"case $i $target -> $code $out")
        val s = assertContract(code, out)
        assert(s("problems").arr.nonEmpty, s)
      }
    }
    assert(b.obtained.isEmpty, s"R-P13-LOADER-CONFIG: a store was contacted: ${b.obtained}")
    assert(b.objectStore.calls.isEmpty, b.objectStore.calls)
  }

  test("R-P13-LOADER-CONFIG: --config overrides the environment file; a bad --config exits 3") {
    val b = new RecordingLoaderBackends
    Vector("/no/such/p13/file.conf", standalone("not = [valid").toString).foreach { c =>
      val (code, out) =
        run(Env, b, "dynamodb", "--manifest", S3Dyn, "--run-id", RunIdValue, "--config", c)
      assert(code == LoaderExit.ConfigRefused, s"$c -> $code $out")
      assertContract(code, out)
    }
    assert(b.obtained.isEmpty, b.obtained)
  }

  test("R-P13-LOADER-CONFIG: a usage error is reported first (exit 2) even with no configuration") {
    val b = new RecordingLoaderBackends
    val (code, out) = run(Map.empty, b, "dynamodb", "--manifest", S3Nep, "--run-id", RunIdValue)
    assert(code == LoaderExit.Usage, out)
    assertContract(code, out)
    assert(b.obtained.isEmpty)
  }

  // ------------------------------------------------------------------ run-ID check (exit 4)

  private val WrongManifests: Vector[(String, String)] = Vector(
    "another run" -> s"""{"runId":"$OtherRunId"}""",
    "upper-cased run ID" -> s"""{"runId":"${RunIdValue.toUpperCase}"}""",
    "run ID with a trailing space" -> s"""{"runId":"$RunIdValue "}""",
    "run ID as a prefix" -> s"""{"runId":"${RunIdValue.dropRight(1)}"}""",
    "no runId" -> """{"schemaVersion":"load-manifest-v1"}""",
    "runId of another type" -> """{"runId":12345}""",
    "runId null" -> """{"runId":null}""",
    "nested runId only" -> s"""{"meta":{"runId":"$RunIdValue"}}""",
    "not JSON" -> ("runId: " + RunIdValue),
    "empty file" -> "",
    "JSON array" -> s"""[{"runId":"$RunIdValue"}]"""
  )

  test("R-P13-LOADER-RUNID: an S3 manifest of another run is exit 4 with reads only") {
    Vector("dynamodb" -> S3Dyn, "serving-rows" -> S3Dyn, "neptune" -> S3Nep).foreach {
      case (target, uri) =>
        WrongManifests.foreach { case (why, json) =>
          val b = new RecordingLoaderBackends
          plant(b, uri, json)
          val (code, out) = run(Env, b, target, "--manifest", uri, "--run-id", RunIdValue)
          assert(code == LoaderExit.ValidationFailed, s"$target, $why -> $code $out")
          assertContract(code, out)
          assert(b.mutations.isEmpty, s"$target, $why: written before the run-ID check")
          assert(
            b.obtained.toSet == Set("objects"),
            s"$target, $why: built ${b.obtained} before the run-ID check"
          )
          assert(b.objectStore.calls.nonEmpty, "the manifest must have been read")
        }
    }
  }

  test("R-P13-LOADER-RUNID: a local manifest of another run is exit 4 and builds no store") {
    Vector("dynamodb" -> "dynamodb", "serving-rows" -> "dynamodb", "neptune" -> "neptune").foreach {
      case (target, file) =>
        WrongManifests.foreach { case (why, json) =>
          val b = new RecordingLoaderBackends
          val (_, m) = localRun(file, json)
          val (code, out) = run(Env, b, target, "--manifest", m, "--run-id", RunIdValue)
          assert(code == LoaderExit.ValidationFailed, s"$target, $why -> $code $out")
          assertContract(code, out)
          assert(b.obtained.isEmpty, s"$target, $why: built ${b.obtained}")
        }
    }
  }

  test("R-P13-LOADER-RUNID: a missing manifest is exit 4; one above max-manifest-bytes is exit 4") {
    val b = new RecordingLoaderBackends
    val (code, out) = run(Env, b, "dynamodb", "--manifest", S3Dyn, "--run-id", RunIdValue)
    assert(code == LoaderExit.ValidationFailed, out)
    assert(assertContract(code, out)("problems")(0).str.endsWith("missing"))
    assert(b.mutations.isEmpty)
    val small = overlay(
      "scholarchain.storage-loader.dynamodb.max-manifest-bytes = 64\n" +
        "scholarchain.storage-loader.s3.max-manifest-bytes = 64"
    ).toString
    val padded = s"""{"runId":"$RunIdValue","pad":"${"p" * 200}"}"""
    Vector("dynamodb" -> S3Dyn, "neptune" -> S3Nep).foreach { case (target, uri) =>
      val c = new RecordingLoaderBackends
      plant(c, uri, padded)
      val (code2, out2) =
        run(Env, c, target, "--manifest", uri, "--run-id", RunIdValue, "--config", small)
      assert(code2 == LoaderExit.ValidationFailed, s"$target -> $code2 $out2")
      assert(assertContract(code2, out2)("problems")(0).str.contains("max-manifest-bytes"))
      assert(c.mutations.isEmpty && !c.obtained.contains("items"), c.obtained)
    }
  }

  test("R-P13-LOADER-RUNID: duplicate runId keys never let another run's manifest load") {
    // The entry point reads one runId value (the last duplicate). When that one is --run-id, the
    // storage loader decodes the manifest itself and refuses it; its only write is then its own
    // refusal record in the run ledger (as for any refused manifest, see the control case), never
    // an artifact-registry or serving write. Otherwise the run is VALIDATION_FAILED unread.
    Vector(
      s"""{"runId":"$OtherRunId","runId":"$RunIdValue"}""",
      s"""{"runId":"$RunIdValue","runId":"$OtherRunId"}"""
    ).foreach { json =>
      val b = new RecordingLoaderBackends
      plant(b, S3Dyn, json)
      val (code, out) = run(Env, b, "dynamodb", "--manifest", S3Dyn, "--run-id", RunIdValue)
      assert(code != LoaderExit.Ok, s"$json -> exit 0: $out")
      assert(
        Set(LoaderExit.ValidationFailed, LoaderExit.Usage).contains(code),
        s"$json -> $code $out"
      )
      val s = assertContract(code, out)
      val nonLedger = b.mutations.filterNot(_.endsWith(":p13-RunLedger"))
      assert(nonLedger.isEmpty, s"$json: ${b.mutations}")
      if (b.mutations.nonEmpty) assert(s("loadStatus").str == "REFUSED", s)
    }
  }

  test("R-P13-LOADER-RUNID: a transient failure reading the manifest is RETRYABLE (5), unwritten") {
    val b = new RecordingLoaderBackends
    plant(b, S3Dyn, Right1)
    b.objectStore.failAlways(
      "head",
      scholarchain.storage.ports.StorageError.Transient("HeadObject", "503 SlowDown")
    )
    val fast = overlay(
      "scholarchain.storage-loader.retry { max-attempts = 2, base-delay-ms = 1, max-delay-ms = 2 }"
    ).toString
    val (code, out) =
      run(Env, b, "dynamodb", "--manifest", S3Dyn, "--run-id", RunIdValue, "--config", fast)
    assert(code == LoaderExit.Retryable, out)
    assertContract(code, out)
    assert(b.mutations.isEmpty && !b.obtained.contains("items"))
  }

  // ------------------------------------------------------------------ traversal

  test(
    "R-P13-LOADER-TRAVERSAL: '..' in an S3 manifest location never writes or leaves the bucket"
  ) {
    val rel = "_reports/load-manifests/dynamodb.json"
    Vector(
      s"s3://p13-curated-bucket/runs/../../other/$rel",
      s"s3://p13-curated-bucket/../$rel",
      s"s3://p13-curated-bucket/runs/r1/../r2/$rel",
      s"s3://p13-curated-bucket/runs/./r1/$rel",
      s"s3://p13-curated-bucket/runs//r1/$rel",
      s"s3://p13-curated-bucket/runs/%2e%2e/r1/$rel"
    ).foreach { m =>
      val b = new RecordingLoaderBackends
      // A manifest of the right run at the normalized location must not be what is read.
      plant(b, "s3://p13-curated-bucket/other/" + rel, Right1)
      plant(b, "s3://p13-curated-bucket/runs/r2/" + rel, Right1)
      plant(b, "s3://p13-curated-bucket/runs/r1/" + rel, Right1)
      plant(b, "s3://p13-curated-bucket/" + rel, Right1)
      val (code, out) = run(Env, b, "dynamodb", "--manifest", m, "--run-id", RunIdValue)
      assert(Set(LoaderExit.Usage, LoaderExit.ValidationFailed).contains(code), s"$m -> $code")
      assertContract(code, out)
      assert(b.mutations.isEmpty, s"$m: ${b.mutations}")
      assert(!b.obtained.contains("items") && !b.obtained.contains("bulkLoader"), b.obtained)
    }
  }

  test("R-P13-LOADER-TRAVERSAL: '..' in a local manifest location never writes or succeeds") {
    val (dir, _) = localRun("dynamodb", Right1)
    val rel = "_reports/load-manifests/dynamodb.json"
    Vector(
      s"$dir/../${dir.getFileName}/../no-such-p13-run/$rel",
      s"$dir/../../../../../../../../../../no-such-p13-run/$rel"
    ).foreach { m =>
      val b = new RecordingLoaderBackends
      val (code, out) = run(Env, b, "dynamodb", "--manifest", m, "--run-id", RunIdValue)
      assert(Set(LoaderExit.Usage, LoaderExit.ValidationFailed).contains(code), s"$m -> $code")
      assertContract(code, out)
      assert(b.obtained.isEmpty, b.obtained)
    }
  }

  // ------------------------------------------------------------------ positive control

  test("control: a manifest of the right run passes the run-ID check and reaches the loader") {
    val b = new RecordingLoaderBackends
    plant(b, S3Dyn, Right1)
    val (code, out) = run(Env, b, "dynamodb", "--manifest", S3Dyn, "--run-id", RunIdValue)
    val s = assertContract(code, out)
    // The bare manifest is not a complete load manifest: storage's loader refuses it (exit 4), but
    // only after the entry point accepted its run ID and built the loader.
    assert(code == LoaderExit.ValidationFailed, out)
    assert(s("loadStatus").str == "REFUSED", s)
    assert(b.obtained.contains("items"), b.obtained)
  }
}
