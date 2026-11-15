package scholarchain.services.runtime

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.runtime.RuntimeTestSupport.*

/**
 * The `--manifest` location is checked when the command line is parsed (Phase 13 repair of
 * R-P13-LOADER-USAGE): a location that is not a usable S3 URI or local path is USAGE (exit 2) on
 * every platform, never an unexpected FAILED (exit 1), and nothing is read or built.
 */
class LoaderLocationSpec extends AnyFunSuite {

  private val Rel = "_reports/load-manifests/dynamodb.json"

  private def run(m: String, env: Map[String, String] = Env) = {
    val out = mutable.Buffer.empty[String]
    val b = new RecordingLoaderBackends
    val code = new LoaderApp(env, b, l => out += l)
      .run(Vector("dynamodb", "--manifest", m, "--run-id", RunIdValue))
    (code, out.toVector, b)
  }

  test("an s3: typo, an upper-case scheme, or a malformed S3 URI is USAGE before configuration") {
    Vector(
      s"s3:/test-curated-bucket/r/$Rel",
      s"s3:test-curated-bucket/r/$Rel",
      s"S3://test-curated-bucket/r/$Rel",
      s"s3://UPPER/r/$Rel",
      s"s3:///$Rel"
    ).foreach { m =>
      // no configuration at all: the usage problem is still found first
      val (code, out, b) = run(m, Map.empty)
      assert(code == LoaderExit.Usage, s"$m -> $code $out")
      assert(out.last == "DONE target=unknown status=USAGE exit=2", out)
      assert(ujson.read(out.head)("problems").arr.exists(_.str == "--manifest: malformed S3 URI"))
      assert(b.calls.isEmpty, b.calls)
      assert(!out.head.contains("test-curated-bucket"), "the location is echoed")
    }
  }

  test("a '.' or '..' segment in an S3 run directory is USAGE, unread") {
    Vector(
      s"s3://test-curated-bucket/runs/../other/$Rel",
      s"s3://test-curated-bucket/../$Rel",
      s"s3://test-curated-bucket/runs/./r1/$Rel",
      s"s3://test-curated-bucket/runs/r1/../r2/$Rel"
    ).foreach { m =>
      val (code, out, b) = run(m)
      assert(code == LoaderExit.Usage, s"$m -> $code $out")
      assert(b.calls.isEmpty, b.calls)
    }
    // dots inside a segment are ordinary key characters
    assert(LoaderCommand.locationProblem("s3://test-curated-bucket/runs/v1.2..3").isEmpty)
    assert(LoaderCommand.locationProblem("s3://test-curated-bucket/runs/r1").isEmpty)
  }

  test("a path this platform cannot form is USAGE; a well-formed missing one is USAGE too") {
    assert(
      LoaderCommand
        .locationProblem("bad\u0000path")
        .contains(
          "--manifest: not a valid local path on this platform"
        )
    )
    val (code, out, b) = run(s"/no/such/loader/run/$Rel")
    assert(code == LoaderExit.Usage, out)
    assert(b.calls.isEmpty)
  }
}
