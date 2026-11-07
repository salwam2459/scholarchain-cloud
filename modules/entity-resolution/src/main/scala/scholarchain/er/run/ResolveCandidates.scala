package scholarchain.er.run

import java.io.{
  BufferedReader,
  BufferedWriter,
  FileInputStream,
  FileOutputStream,
  InputStream,
  InputStreamReader,
  OutputStreamWriter
}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.security.{DigestInputStream, MessageDigest}
import java.util.zip.{GZIPInputStream, GZIPOutputStream}

import scala.collection.mutable

import scholarchain.core.{MatchOutcome, RunId, Sha256, Wire, WorkRecord}
import scholarchain.core.resolution.{MatchCandidate, MatchCandidateKind, OrcidProfile}
import scholarchain.er.context.EntityContext
import scholarchain.er.policy.{Decided, DecisionEngine, ErPolicy, MatchPath, RunStamp}

/** Command-line arguments of [[ResolveCandidates]]. */
final case class ResolveArgs(
    candidates: Vector[Path],
    works: Vector[Path],
    orcidProfiles: Vector[Path],
    output: Path,
    attemptNonce: String,
    decidedAt: String
)

object ResolveArgs {
  val Usage: String =
    "usage: ResolveCandidates --candidates <dir> [--candidates <dir>...] [--works <dir>...] " +
      "[--orcid-profiles <dir>...] --output <new dir> --attempt-nonce <32 hex> " +
      "--decided-at <ISO-8601 UTC instant>"

  def parse(args: Vector[String]): Either[String, ResolveArgs] = {
    val multi = mutable.LinkedHashMap.empty[String, Vector[String]]
    def loop(rest: List[String]): Either[String, Unit] = rest match {
      case Nil => Right(())
      case flag :: value :: tail if flag.startsWith("--") =>
        multi.update(flag, multi.getOrElse(flag, Vector.empty) :+ value); loop(tail)
      case other :: _ => Left(s"unexpected argument '$other'\n$Usage")
    }
    def one(flag: String): Either[String, String] = multi.get(flag) match {
      case Some(Vector(v)) => Right(v)
      case Some(_)         => Left(s"$flag given more than once")
      case None            => Left(s"$flag is required\n$Usage")
    }
    val known = Set(
      "--candidates",
      "--works",
      "--orcid-profiles",
      "--output",
      "--attempt-nonce",
      "--decided-at"
    )
    for {
      _ <- loop(args.toList)
      _ <- multi.keys.find(k => !known.contains(k)).map(k => s"unknown flag $k\n$Usage").toLeft(())
      out <- one("--output")
      nonce <- one("--attempt-nonce")
      at <- one("--decided-at")
      cands = multi.getOrElse("--candidates", Vector.empty).map(Paths.get(_))
      _ <- if (cands.isEmpty) Left(s"--candidates is required\n$Usage") else Right(())
    } yield ResolveArgs(
      cands,
      multi.getOrElse("--works", Vector.empty).map(Paths.get(_)),
      multi.getOrElse("--orcid-profiles", Vector.empty).map(Paths.get(_)),
      Paths.get(out),
      nonce,
      at
    )
  }
}

/** Per-kind outcome and path counts of one run (the run summary). */
final class RunCounts {
  val byKindOutcome: mutable.Map[(String, String), Long] = mutable.Map.empty
  val byKindPathOutcome: mutable.Map[(String, String, String), Long] = mutable.Map.empty
  val byKindReason: mutable.Map[(String, String), Long] = mutable.Map.empty
  val byKindDerivation: mutable.Map[(String, String), Long] = mutable.Map.empty
  val llmBand: mutable.Map[String, Long] = mutable.Map.empty

  private def inc[K](m: mutable.Map[K, Long], k: K): Unit = m.update(k, m.getOrElse(k, 0L) + 1L)

  def add(d: Decided): Unit = {
    val k = d.kind.wire
    val o = d.decision.decision.wire
    inc(byKindOutcome, k -> o)
    inc(byKindPathOutcome, (k, d.path.token, o))
    d.decision.reasonCodes.distinct.foreach(r => inc(byKindReason, k -> r))
    d.decision.rulesFired
      .find(_.startsWith("features."))
      .foreach(r => inc(byKindDerivation, k -> r))
    if (d.llmBandEligible) inc(llmBand, k)
  }

  def toJson: ujson.Obj = {
    val kinds = MatchCandidateKind.values.map(_.wire)
    ujson.Obj.from(kinds.map { k =>
      val total = byKindOutcome.collect { case ((`k`, _), n) => n }.sum
      val unresolved = byKindOutcome.getOrElse(k -> MatchOutcome.Unresolved.wire, 0L)
      k -> ujson.Obj(
        "total" -> ujson.Num(total.toDouble),
        "byOutcome" -> ujson.Obj.from(
          MatchOutcome.values.map(o =>
            o.wire -> ujson.Num(byKindOutcome.getOrElse(k -> o.wire, 0L).toDouble)
          )
        ),
        "byPath" -> ujson.Obj.from(MatchPath.all.map { p =>
          p.token -> ujson.Obj.from(MatchOutcome.values.map { o =>
            o.wire -> ujson.Num(byKindPathOutcome.getOrElse((k, p.token, o.wire), 0L).toDouble)
          })
        }),
        "unresolvedRate" -> ujson.Num(if (total == 0) 0.0 else unresolved.toDouble / total),
        "llmBandEligible" -> ujson.Num(llmBand.getOrElse(k, 0L).toDouble),
        "featureDerivation" -> ujson.Obj.from(
          byKindDerivation.toVector
            .collect { case ((`k`, r), n) => r -> ujson.Num(n.toDouble) }
            .sortBy(_._1)
        ),
        "reasonCodes" -> ujson.Obj.from(
          byKindReason.toVector
            .collect { case ((`k`, r), n) => r -> ujson.Num(n.toDouble) }
            .sortBy(_._1)
        )
      )
    })
  }
}

/**
 * Batch runner: decides every J06 candidate and writes core MatchDecision JSON lines.
 *
 * Inputs are core contracts only: MatchCandidate (J06 `candidates/`), WorkRecord (J01 and J02
 * `works/`), OrcidProfile (J02 `orcid-profiles/`), as gzip or plain JSON lines in `part-*` files.
 * Files are read in sorted path order and candidates are streamed, so the output is a function of
 * the inputs, the policy, the nonce, and `--decided-at`. The run ID is core `RunId.of(stage, code
 * version, input digest, policy digest, nonce)`.
 *
 * Output (a new directory; an existing one is refused):
 * `decisions/kind=<k>/outcome=<OUTCOME>/part-00000.jsonl.gz`, `rejects/candidates.jsonl` (lines
 * that are not valid candidates), `_reports/summary.json`, and `_SUCCESS`. No AWS call is made.
 */
object ResolveCandidates {

  def main(args: Array[String]): Unit =
    run(args.toVector, sys.env) match {
      case Right(summary) => println(ujson.write(summary, indent = 2))
      case Left(errors) =>
        errors.foreach(e => System.err.println(s"error: $e"))
        sys.exit(2)
    }

  /** The `part-*` files under a directory, recursively, in sorted path order. */
  def partFiles(root: Path): Vector[Path] =
    if (!Files.isDirectory(root)) Vector.empty
    else {
      val s = Files.walk(root)
      try {
        val it = s.iterator()
        val b = Vector.newBuilder[Path]
        while (it.hasNext) {
          val p = it.next()
          if (Files.isRegularFile(p) && p.getFileName.toString.startsWith("part-")) b += p
        }
        b.result().sortBy(p => root.relativize(p).toString.replace('\\', '/'))
      } finally s.close()
    }

  private def open(p: Path): InputStream = {
    val in = new FileInputStream(p.toFile)
    if (p.getFileName.toString.endsWith(".gz")) new GZIPInputStream(in, 1 << 16) else in
  }

  /** Calls `f` for every non-blank line with its 1-based line number. */
  def eachLine(p: Path)(f: (String, Long) => Unit): Unit = {
    val r = new BufferedReader(new InputStreamReader(open(p), StandardCharsets.UTF_8), 1 << 16)
    try {
      var n = 0L
      var line = r.readLine()
      while (line != null) {
        n += 1
        if (line.trim.nonEmpty) f(line, n)
        line = r.readLine()
      }
    } finally r.close()
  }

  private def fileSha(p: Path): String = {
    val md = MessageDigest.getInstance("SHA-256")
    val in = new DigestInputStream(new FileInputStream(p.toFile), md)
    try {
      val buf = new Array[Byte](1 << 16)
      while (in.read(buf) >= 0) ()
    } finally in.close()
    md.digest().map(b => f"${b & 0xff}%02x").mkString
  }

  /** Digest of every input file: role, index of the root, relative path, and content hash. */
  def inputDigest(roles: Vector[(String, Vector[Path])]): String = {
    val lines = roles.flatMap { case (role, roots) =>
      roots.zipWithIndex.flatMap { case (root, i) =>
        partFiles(root).map(p =>
          s"$role[$i]/${root.relativize(p).toString.replace('\\', '/')}\t${fileSha(p)}"
        )
      }
    }
    Sha256.contentHash(lines.mkString("\n"))
  }

  def run(rawArgs: Vector[String], env: Map[String, String]): Either[Vector[String], ujson.Obj] =
    for {
      args <- ResolveArgs.parse(rawArgs).left.map(Vector(_))
      _ <-
        if (Files.exists(args.output))
          Left(Vector(s"output ${args.output} exists; refusing to overwrite"))
        else Right(())
      policy <- ErPolicy.load(env)
      roles = Vector(
        "candidates" -> args.candidates,
        "works" -> args.works,
        "orcid-profiles" -> args.orcidProfiles
      )
      runId <- RunId
        .of(
          DecisionEngine.Producer,
          policy.provenanceVersion,
          inputDigest(roles),
          Sha256.contentHash(policy.render),
          args.attemptNonce
        )
        .left
        .map(Vector(_))
      summary <- execute(args, policy, RunStamp(runId, args.decidedAt))
    } yield summary

  private def execute(
      args: ResolveArgs,
      policy: ErPolicy,
      stamp: RunStamp
  ): Either[Vector[String], ujson.Obj] = {
    var contextRejects = 0L
    var worksRead = 0L
    var profilesRead = 0L
    val workIter = args.works.iterator.flatMap(partFiles).flatMap { p =>
      val b = Vector.newBuilder[WorkRecord]
      eachLine(p) { (line, _) =>
        Wire.decode[WorkRecord](line) match {
          case Right(w) => worksRead += 1; b += w
          case Left(_)  => contextRejects += 1
        }
      }
      b.result()
    }
    val profileIter = args.orcidProfiles.iterator.flatMap(partFiles).flatMap { p =>
      val b = Vector.newBuilder[OrcidProfile]
      eachLine(p) { (line, _) =>
        Wire.decode[OrcidProfile](line) match {
          case Right(o) => profilesRead += 1; b += o
          case Left(_)  => contextRejects += 1
        }
      }
      b.result()
    }
    val ctx = EntityContext.build(workIter, profileIter, Map.empty)

    Files.createDirectories(args.output)
    val writers = mutable.LinkedHashMap.empty[(String, String), BufferedWriter]
    def writerFor(kind: String, outcome: String): BufferedWriter =
      writers.getOrElseUpdate(
        kind -> outcome, {
          val dir = args.output.resolve(s"decisions/kind=$kind/outcome=$outcome")
          Files.createDirectories(dir)
          new BufferedWriter(
            new OutputStreamWriter(
              new GZIPOutputStream(
                new FileOutputStream(dir.resolve("part-00000.jsonl.gz").toFile),
                1 << 16
              ),
              StandardCharsets.UTF_8
            ),
            1 << 16
          )
        }
      )
    val rejectsDir = args.output.resolve("rejects")
    Files.createDirectories(rejectsDir)
    val rejects =
      Files.newBufferedWriter(rejectsDir.resolve("candidates.jsonl"), StandardCharsets.UTF_8)
    val counts = new RunCounts
    var read = 0L
    var rejected = 0L
    val files = args.candidates.flatMap(partFiles)
    try {
      files.foreach { p =>
        eachLine(p) { (line, n) =>
          read += 1
          val result = Wire
            .decode[MatchCandidate](line)
            .left
            .map(_.map(e => s"${e.path}: ${e.code} ${e.message}"))
            .flatMap(c => DecisionEngine.decide(c, ctx, policy, stamp))
          result match {
            case Right(d) =>
              counts.add(d)
              val w = writerFor(d.kind.wire, d.decision.decision.wire)
              w.write(Wire.encode(d.decision))
              w.newLine()
            case Left(errors) =>
              rejected += 1
              rejects.write(
                ujson.write(
                  ujson.Obj(
                    "file" -> p.getFileName.toString,
                    "line" -> ujson.Num(n.toDouble),
                    "errors" -> ujson.Arr.from(errors.map(ujson.Str(_)))
                  )
                )
              )
              rejects.newLine()
          }
        }
      }
    } finally {
      writers.values.foreach(_.close())
      rejects.close()
    }
    val s = policy.settings
    val summary = ujson.Obj(
      "schemaVersion" -> "er-decision-summary-v1",
      "runId" -> stamp.runId,
      "decidedAt" -> stamp.decidedAt,
      "policyVersion" -> policy.policyVersion,
      "provenanceVersion" -> policy.provenanceVersion,
      "modelVersion" -> ujson.Null,
      "promptVersion" -> ujson.Null,
      "thresholds" -> ujson.Obj(
        "accept" -> s.acceptThreshold,
        "reject" -> s.rejectThreshold,
        "llmBandMin" -> s.llmBandMin,
        "llmBandMax" -> s.llmBandMax
      ),
      "inputs" -> ujson.Obj(
        "candidateFiles" -> ujson.Num(files.size.toDouble),
        "candidatesRead" -> ujson.Num(read.toDouble),
        "candidatesRejected" -> ujson.Num(rejected.toDouble),
        "worksRead" -> ujson.Num(worksRead.toDouble),
        "contextWorks" -> ujson.Num(ctx.works.size.toDouble),
        "contextMentions" -> ujson.Num(ctx.mentions.size.toDouble),
        "orcidProfilesRead" -> ujson.Num(profilesRead.toDouble),
        "contextRecordsRejected" -> ujson.Num(contextRejects.toDouble)
      ),
      "byKind" -> counts.toJson
    )
    val reports = args.output.resolve("_reports")
    Files.createDirectories(reports)
    Files.write(
      reports.resolve("summary.json"),
      ujson.write(summary, indent = 2).getBytes(StandardCharsets.UTF_8)
    )
    Files.write(args.output.resolve("_SUCCESS"), Array.emptyByteArray)
    Right(summary)
  }

  /** Reads every decision line under an output directory (used by tests). */
  def readDecisions(output: Path): Vector[String] = {
    val dir = output.resolve("decisions")
    val b = Vector.newBuilder[String]
    partFiles(dir).foreach(p => eachLine(p)((l, _) => b += l))
    b.result()
  }
}
