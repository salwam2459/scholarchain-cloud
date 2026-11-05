package scholarchain.core

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

/**
 * Run IDs and every other stable ID must be timestamp-independent and must not generate their own
 * randomness (the run attempt nonce is supplied by the caller). This spec scans the production
 * sources that define the ID formulas and the run manifest for any clock or random-number API.
 */
class IdDeterminismSpec extends AnyFunSuite {

  /** Production files that hold ID and run-ID code. */
  private val scannedFiles = Vector("StableIds.scala", "Runs.scala")

  /** Each pattern names a JDK or Scala clock, date, UUID, or random API. Case-sensitive. */
  private val forbidden: Vector[(String, String)] = Vector(
    "System\\s*\\.\\s*currentTimeMillis" -> "System.currentTimeMillis",
    "\\bnanoTime\\b" -> "nanoTime",
    "\\bjava\\s*\\.\\s*time\\b" -> "java.time",
    "\\bInstant\\b" -> "Instant",
    "\\bLocalDate(Time)?\\b" -> "LocalDate/LocalDateTime",
    "\\b(Zoned|Offset)DateTime\\b" -> "ZonedDateTime/OffsetDateTime",
    "\\bClock\\b" -> "Clock",
    "\\bnew\\s+Date\\b" -> "new Date",
    "\\bjava\\s*\\.\\s*util\\s*\\.\\s*Date\\b" -> "java.util.Date",
    "\\bjava\\s*\\.\\s*sql\\s*\\.\\s*Timestamp\\b" -> "java.sql.Timestamp",
    "\\bCalendar\\b" -> "Calendar",
    "\\bUUID\\b" -> "UUID",
    "\\brandomUUID\\b" -> "randomUUID",
    "\\b(Secure|ThreadLocal|Splittable)?Random\\b" -> "Random",
    "\\bMath\\s*\\.\\s*random\\b" -> "Math.random",
    "\\bnextLong\\b|\\bnextInt\\b|\\bnextBytes\\b" -> "random generator call"
  )

  /** Every forbidden API mentioned in `text`. */
  private def findings(text: String): Vector[String] =
    forbidden.collect { case (regex, name) if regex.r.findFirstIn(text).isDefined => name }

  private val coreScalaDir: File = {
    val rel = "modules/core/src/main/scala/scholarchain/core"
    Vector(new File(rel), new File(System.getProperty("user.dir"), rel))
      .find(_.isDirectory)
      .getOrElse(fail(s"core sources not found from ${System.getProperty("user.dir")}"))
  }

  test("the scanner detects each forbidden API (so the scan below can fail)") {
    val planted = Vector(
      "val t = System.currentTimeMillis()",
      "val n = System.nanoTime()",
      "import java.time.Instant",
      "Instant.now()",
      "LocalDate.now()",
      "LocalDateTime.now()",
      "ZonedDateTime.now()",
      "OffsetDateTime.now()",
      "Clock.systemUTC()",
      "new Date()",
      "java.util.Date",
      "java.sql.Timestamp",
      "Calendar.getInstance()",
      "UUID.randomUUID()",
      "new scala.util.Random(1)",
      "new SecureRandom()",
      "ThreadLocalRandom.current()",
      "Math.random()",
      "rng.nextLong()"
    )
    planted.foreach(code => assert(findings(code).nonEmpty, code))
    assert(findings("val nonce = attemptNonce; // never read a clock").isEmpty)
  }

  test("ID and run-ID sources reference no clock, date, UUID, or random API") {
    val results = scannedFiles.map { name =>
      val f = new File(coreScalaDir, name)
      assert(f.isFile, s"missing scanned file ${f.getPath}")
      val text = new String(Files.readAllBytes(f.toPath), StandardCharsets.UTF_8)
      (name, text)
    }
    // Make sure the scanned files really hold the ID code.
    assert(results.exists { case (_, t) => t.contains("object RunId") })
    assert(results.exists { case (_, t) => t.contains("object EvidenceId") })
    assert(results.exists { case (_, t) => t.contains("case class RunManifest") })
    val found = results.flatMap { case (name, text) => findings(text).map(f => s"$name: $f") }
    assert(found.isEmpty, found.mkString("\n"))
  }

  test("run IDs are a pure function of the fingerprint and the caller's nonce") {
    val a = RunId.fromFingerprint(Fixtures.fingerprint, Fixtures.Nonce1)
    val b = RunId.fromFingerprint(Fixtures.fingerprint, Fixtures.Nonce1)
    assert(a == b && a == Right(Fixtures.runId))
    assert(RunId.fromFingerprint(Fixtures.fingerprint, Fixtures.Nonce2) == Right(Fixtures.runId2))
  }
}
