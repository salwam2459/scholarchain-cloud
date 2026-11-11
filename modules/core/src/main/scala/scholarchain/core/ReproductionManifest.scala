package scholarchain.core

import upickle.default.{macroRW, ReadWriter}

import upickle.implicits.key

/**
 * The command-line arguments of a Spark pipeline run, under their command-line names. `master` is
 * `null` on the wire when the run did not pass `--master` (on EMR it must not).
 */
final case class ReproductionArguments(
    config: String,
    @key("hadoop-export") hadoopExport: String,
    @key("er-decisions") erDecisions: String,
    @key("output-root") outputRoot: String,
    @key("checkpoint-dir") checkpointDir: String,
    @key("path-benchmarks") pathBenchmarks: String,
    nonce: String,
    @key("code-version") codeVersion: String,
    snapshot: String,
    master: Option[String]
)

object ReproductionArguments {
  implicit val rw: ReadWriter[ReproductionArguments] = macroRW

  implicit val validator: Validator[ReproductionArguments] =
    Validator.instance[ReproductionArguments] { (a, path) =>
      import Checks._
      nonEmpty(s"$path.config", a.config) ++
        nonEmpty(s"$path.hadoop-export", a.hadoopExport) ++
        nonEmpty(s"$path.er-decisions", a.erDecisions) ++
        nonEmpty(s"$path.output-root", a.outputRoot) ++
        nonEmpty(s"$path.checkpoint-dir", a.checkpointDir) ++
        nonEmpty(s"$path.path-benchmarks", a.pathBenchmarks) ++
        nonEmpty(s"$path.nonce", a.nonce) ++
        nonEmpty(s"$path.code-version", a.codeVersion) ++
        nonEmpty(s"$path.snapshot", a.snapshot) ++
        optionalNonEmpty(s"$path.master", a.master)
    }
}

/**
 * The configuration of a run: the file and its content hash, the effective settings (one
 * `key=value` line each, in canonical order), and their digest. `configDigest` must equal
 * [[Sha256.contentHash]] of the settings joined by `\n`.
 */
final case class ReproductionConfig(
    file: String,
    fileSha256: String,
    configDigest: String,
    configDigestRule: String,
    environmentOverridesSet: Vector[String],
    settings: Vector[String]
)

object ReproductionConfig {
  implicit val rw: ReadWriter[ReproductionConfig] = macroRW

  implicit val validator: Validator[ReproductionConfig] = Validator.instance[ReproductionConfig] {
    (c, path) =>
      import Checks._
      val digestChecks = ReproductionManifest.hash(s"$path.configDigest", c.configDigest)
      val settingsChecks =
        if (c.settings eq null) present(s"$path.settings", c.settings)
        else
          when(c.settings.isEmpty)(
            error(s"$path.settings", ValidationCode.InvalidValue, "no settings")
          ) ++ each(s"$path.settings", c.settings)((s, p) => nonEmpty(p, s))
      nonEmpty(s"$path.file", c.file) ++
        ReproductionManifest.hash(s"$path.fileSha256", c.fileSha256) ++
        digestChecks ++
        nonEmpty(s"$path.configDigestRule", c.configDigestRule) ++
        each(s"$path.environmentOverridesSet", c.environmentOverridesSet)((e, p) =>
          nonEmpty(p, e)
        ) ++
        distinct(s"$path.environmentOverridesSet", c.environmentOverridesSet) ++
        settingsChecks ++
        when(digestChecks.isEmpty && settingsChecks.isEmpty) {
          val expected = Sha256.contentHash(c.settings.mkString("\n"))
          when(expected != c.configDigest)(
            error(
              s"$path.configDigest",
              ValidationCode.InvalidValue,
              s"configDigest '${c.configDigest}' != recomputed from settings '$expected'"
            )
          )
        }
  }
}

/** The path-benchmark input: file, content hash, and number of benchmark pairs. */
final case class ReproductionBenchmarks(file: String, sha256: String, pairs: Long)

object ReproductionBenchmarks {
  implicit val rw: ReadWriter[ReproductionBenchmarks] = macroRW

  implicit val validator: Validator[ReproductionBenchmarks] =
    Validator.instance[ReproductionBenchmarks] { (b, path) =>
      import Checks._
      nonEmpty(s"$path.file", b.file) ++
        ReproductionManifest.hash(s"$path.sha256", b.sha256) ++
        atLeast(s"$path.pairs", b.pairs, 0L)
    }
}

/** The run IDs of the upstream stages whose outputs the run read. */
final case class UpstreamRuns(hadoopRunId: String, erRunId: String)

object UpstreamRuns {
  implicit val rw: ReadWriter[UpstreamRuns] = macroRW

  implicit val validator: Validator[UpstreamRuns] = Validator.instance[UpstreamRuns] { (u, path) =>
    import Checks._
    stableId(s"$path.hadoopRunId", u.hadoopRunId, Vector(IdNamespace.Run)) ++
      stableId(s"$path.erRunId", u.erRunId, Vector(IdNamespace.Run))
  }
}

/**
 * The inputs of a run. `files` has one `<path> <bytes> <sha256>` line per input data file.
 * `inputManifestDigest` must equal [[ReproductionInputs.inputManifestDigestOf]] of the record.
 */
final case class ReproductionInputs(
    inputManifestDigest: String,
    inputManifestRule: String,
    exportManifestSha256: String,
    erSummarySha256: String,
    pathBenchmarks: ReproductionBenchmarks,
    upstreamRuns: UpstreamRuns,
    fileCount: Long,
    files: Vector[String]
)

object ReproductionInputs {
  implicit val rw: ReadWriter[ReproductionInputs] = macroRW

  /**
   * The input-manifest text without its final newline: `export-manifest <hash>`,
   * `er-summary <hash>`, `path-benchmarks <hash>`, then the `files` lines, joined by `\n`.
   */
  def inputManifestText(i: ReproductionInputs): String =
    (Vector(
      s"export-manifest ${i.exportManifestSha256}",
      s"er-summary ${i.erSummarySha256}",
      s"path-benchmarks ${i.pathBenchmarks.sha256}"
    ) ++ i.files).mkString("\n")

  def inputManifestDigestOf(i: ReproductionInputs): String =
    Sha256.contentHash(inputManifestText(i))

  /** A file line: a relative path, a byte length of at least 0, and a content hash. */
  def fileLineErrors(path: String, line: String): Vector[ValidationError] = {
    import Checks._
    nonEmpty(path, line) match {
      case e if e.nonEmpty => e
      case _ =>
        line.split(" ", -1).toVector match {
          case Vector(p, bytes, sha) =>
            LoadManifestChecks.relativePath(path, p) ++
              when(!bytes.matches("[0-9]{1,18}"))(
                error(path, ValidationCode.InvalidValue, s"byte length is not a count: '$bytes'")
              ) ++
              when(!Sha256.isContentHash(sha))(
                error(path, ValidationCode.InvalidValue, s"missing or malformed sha256 in '$line'")
              )
          case _ =>
            error(
              path,
              ValidationCode.InvalidValue,
              s"not a '<path> <bytes> <sha256>' line: '$line'"
            )
        }
    }
  }

  implicit val validator: Validator[ReproductionInputs] = Validator.instance[ReproductionInputs] {
    (i, path) =>
      import Checks._
      val hashChecks =
        ReproductionManifest.hash(s"$path.exportManifestSha256", i.exportManifestSha256) ++
          ReproductionManifest.hash(s"$path.erSummarySha256", i.erSummarySha256) ++
          nested(s"$path.pathBenchmarks", i.pathBenchmarks)
      val fileChecks =
        if (i.files eq null) present(s"$path.files", i.files)
        else
          each(s"$path.files", i.files)((l, p) => fileLineErrors(p, l)) ++
            distinct(s"$path.files", i.files) ++
            when(i.fileCount != i.files.size.toLong)(
              error(
                s"$path.fileCount",
                ValidationCode.InvalidValue,
                s"fileCount ${i.fileCount} != number of files ${i.files.size}"
              )
            )
      val digestChecks =
        ReproductionManifest.hash(s"$path.inputManifestDigest", i.inputManifestDigest)
      digestChecks ++
        nonEmpty(s"$path.inputManifestRule", i.inputManifestRule) ++
        hashChecks ++
        nested(s"$path.upstreamRuns", i.upstreamRuns) ++
        atLeast(s"$path.fileCount", i.fileCount, 0L) ++
        fileChecks ++
        when(digestChecks.isEmpty && hashChecks.isEmpty && fileChecks.isEmpty) {
          val expected = inputManifestDigestOf(i)
          when(expected != i.inputManifestDigest)(
            error(
              s"$path.inputManifestDigest",
              ValidationCode.InvalidValue,
              s"inputManifestDigest '${i.inputManifestDigest}' != recomputed '$expected'"
            )
          )
        }
  }
}

/** Spark execution settings of a run. `adaptiveExecution` is the Spark configuration string. */
final case class ReproductionSparkSettings(
    shufflePartitions: Int,
    outputPartitions: Int,
    adaptiveExecution: String,
    checkpointDir: String
)

object ReproductionSparkSettings {
  implicit val rw: ReadWriter[ReproductionSparkSettings] = macroRW

  implicit val validator: Validator[ReproductionSparkSettings] =
    Validator.instance[ReproductionSparkSettings] { (s, path) =>
      import Checks._
      atLeast(s"$path.shufflePartitions", s.shufflePartitions.toLong, 1L) ++
        atLeast(s"$path.outputPartitions", s.outputPartitions.toLong, 1L) ++
        nonEmpty(s"$path.adaptiveExecution", s.adaptiveExecution) ++
        nonEmpty(s"$path.checkpointDir", s.checkpointDir)
    }
}

/** The outputs of a run, relative to the run directory. */
final case class ReproductionOutputs(
    tables: Vector[String],
    loadManifests: Vector[String],
    reports: Vector[String]
)

object ReproductionOutputs {
  implicit val rw: ReadWriter[ReproductionOutputs] = macroRW

  implicit val validator: Validator[ReproductionOutputs] =
    Validator.instance[ReproductionOutputs] { (o, path) =>
      import Checks._
      def list(p: String, xs: Vector[String]): Errors =
        if (xs eq null) present(p, xs)
        else
          when(xs.isEmpty)(error(p, ValidationCode.InvalidValue, "list is empty")) ++
            each(p, xs)((x, q) => nonEmpty(q, x)) ++ distinct(p, xs)
      list(s"$path.tables", o.tables) ++
        list(s"$path.loadManifests", o.loadManifests) ++
        list(s"$path.reports", o.reports)
    }
}

/**
 * The reproduction manifest of a Spark run (schema `spark-reproduction-manifest-v1`, file
 * `_reports/reproduction-manifest.json`): everything needed to rerun the run. Wire shape: identical
 * to what Spark writes (field names, order, and JSON types).
 *
 * Provenance: the manifest does not embed a [[Provenance]] record (see [[ProvenancePolicy]]). It
 * carries the run identity itself, which the validator checks, and the run's [[RunManifest]]
 * (listed in `outputs.reports`) carries the run's Provenance.
 *
 * Rules checked by the validator:
 *
 *   - supported schema version; `runId` is a run ID; `attemptNonce` is a [[RunNonce]];
 *   - `inputFingerprint` equals [[RunFingerprint.of]](stage, codeVersion,
 *     inputs.inputManifestDigest, config.configDigest), and `runId` equals
 *     [[RunId.fromFingerprint]](inputFingerprint, attemptNonce), as for the RunManifest;
 *   - `config.configDigest` recomputes from `config.settings`, and `inputs.inputManifestDigest`
 *     recomputes from the input hashes and file lines; every hash is `sha256:<64 lowercase hex>`;
 *   - `startedAt` is an ISO-8601 instant; the other text fields are non-empty;
 *   - `windows` is a non-empty list of distinct canonical `YYYY-YYYY` labels (start <= end);
 *     `temporalComparisons` are distinct `<from>><to>` pairs of those windows;
 *   - the arguments agree with the record: `nonce` = attemptNonce, `code-version` = codeVersion,
 *     `snapshot` = snapshot, `config` = config.file, `path-benchmarks` =
 *     inputs.pathBenchmarks.file, `checkpoint-dir` = spark.checkpointDir.
 */
final case class ReproductionManifest(
    schemaVersion: String,
    runId: String,
    attemptNonce: String,
    inputFingerprint: String,
    stage: String,
    mainClass: String,
    codeVersion: String,
    snapshot: String,
    startedAt: String,
    sparkVersion: String,
    scalaVersion: String,
    master: String,
    arguments: ReproductionArguments,
    config: ReproductionConfig,
    windows: Vector[String],
    inclusionRule: String,
    temporalComparisons: Vector[String],
    inputs: ReproductionInputs,
    spark: ReproductionSparkSettings,
    outputs: ReproductionOutputs,
    rerun: String
)

object ReproductionManifest {
  implicit val rw: ReadWriter[ReproductionManifest] = macroRW

  /** The file of the manifest, relative to the run directory. */
  val RelativePath: String = "_reports/reproduction-manifest.json"

  /** A required content hash: null is MISSING_FIELD, a malformed value INVALID_VALUE. */
  def hash(path: String, value: String): Vector[ValidationError] =
    if (value eq null) Checks.present(path, value) else Checks.contentHash(path, Some(value))

  private def agree(path: String, label: String, a: String, b: String): Vector[ValidationError] =
    Checks.when((a ne null) && (b ne null) && a != b)(
      Checks.error(path, ValidationCode.InvalidValue, s"'$a' differs from $label '$b'")
    )

  implicit val validator: Validator[ReproductionManifest] =
    Validator.instance[ReproductionManifest] { (m, path) =>
      import Checks._
      val nonceChecks =
        if (m.attemptNonce eq null) present(s"$path.attemptNonce", m.attemptNonce)
        else
          when(!RunNonce.isValid(m.attemptNonce))(
            error(
              s"$path.attemptNonce",
              ValidationCode.MalformedId,
              "attemptNonce must be 32 lowercase hex characters (128 bits)"
            )
          )
      val inputDigest =
        if ((m.inputs ne null) && Sha256.isContentHash(m.inputs.inputManifestDigest))
          Some(m.inputs.inputManifestDigest)
        else None
      val configDigest =
        if ((m.config ne null) && Sha256.isContentHash(m.config.configDigest))
          Some(m.config.configDigest)
        else None
      val fingerprintChecks =
        hash(s"$path.inputFingerprint", m.inputFingerprint) match {
          case e if e.nonEmpty => e
          case _ =>
            (inputDigest, configDigest) match {
              case (Some(i), Some(c)) if (m.stage ne null) && (m.codeVersion ne null) =>
                RunFingerprint.of(m.stage, m.codeVersion, i, c) match {
                  case Left(reason) =>
                    error(s"$path.inputFingerprint", ValidationCode.IdMismatch, reason)
                  case Right(expected) =>
                    when(expected != m.inputFingerprint)(
                      error(
                        s"$path.inputFingerprint",
                        ValidationCode.IdMismatch,
                        s"stored fingerprint '${m.inputFingerprint}' != recomputed '$expected'"
                      )
                    )
                }
              case _ => none
            }
        }
      val runIdChecks = stableId(s"$path.runId", m.runId, Vector(IdNamespace.Run))
      val windowChecks = LoadManifestChecks.windowLabels(s"$path.windows", m.windows)
      val comparisonChecks =
        if (m.temporalComparisons eq null)
          present(s"$path.temporalComparisons", m.temporalComparisons)
        else
          distinct(s"$path.temporalComparisons", m.temporalComparisons) ++
            each(s"$path.temporalComparisons", m.temporalComparisons) { (c, p) =>
              nonEmpty(p, c) match {
                case e if e.nonEmpty => e
                case _ =>
                  c.split(">", -1).toVector match {
                    case Vector(from, to) =>
                      LoadManifestChecks.windowLabel(p, from) ++
                        LoadManifestChecks.windowLabel(p, to) ++
                        when(
                          windowChecks.isEmpty && !(m.windows.contains(from) && m.windows
                            .contains(to))
                        )(
                          error(
                            p,
                            ValidationCode.InvalidWindow,
                            s"'$c' compares undeclared windows"
                          )
                        )
                    case _ =>
                      error(p, ValidationCode.InvalidValue, s"not a '<from>><to>' comparison: '$c'")
                  }
              }
            }
      val argumentAgreement =
        if (m.arguments eq null) none
        else
          agree(s"$path.arguments.nonce", "attemptNonce", m.arguments.nonce, m.attemptNonce) ++
            agree(
              s"$path.arguments.code-version",
              "codeVersion",
              m.arguments.codeVersion,
              m.codeVersion
            ) ++
            agree(s"$path.arguments.snapshot", "snapshot", m.arguments.snapshot, m.snapshot) ++
            (if (m.config eq null) none
             else
               agree(
                 s"$path.arguments.config",
                 "config.file",
                 m.arguments.config,
                 m.config.file
               )) ++
            (if ((m.inputs eq null) || (m.inputs.pathBenchmarks eq null)) none
             else
               agree(
                 s"$path.arguments.path-benchmarks",
                 "inputs.pathBenchmarks.file",
                 m.arguments.pathBenchmarks,
                 m.inputs.pathBenchmarks.file
               )) ++
            (if (m.spark eq null) none
             else
               agree(
                 s"$path.arguments.checkpoint-dir",
                 "spark.checkpointDir",
                 m.arguments.checkpointDir,
                 m.spark.checkpointDir
               ))
      schemaVersion(s"$path.schemaVersion", m.schemaVersion, SchemaVersions.ReproductionManifest) ++
        runIdChecks ++
        nonceChecks ++
        fingerprintChecks ++
        when(
          runIdChecks.isEmpty && nonceChecks.isEmpty && fingerprintChecks.isEmpty &&
            Sha256.isContentHash(m.inputFingerprint)
        )(
          recomputedId(
            s"$path.runId",
            m.runId,
            RunId.fromFingerprint(m.inputFingerprint, m.attemptNonce)
          )
        ) ++
        nonEmpty(s"$path.stage", m.stage) ++
        nonEmpty(s"$path.mainClass", m.mainClass) ++
        nonEmpty(s"$path.codeVersion", m.codeVersion) ++
        nonEmpty(s"$path.snapshot", m.snapshot) ++
        instant(s"$path.startedAt", m.startedAt) ++
        nonEmpty(s"$path.sparkVersion", m.sparkVersion) ++
        nonEmpty(s"$path.scalaVersion", m.scalaVersion) ++
        nonEmpty(s"$path.master", m.master) ++
        nested(s"$path.arguments", m.arguments) ++
        argumentAgreement ++
        nested(s"$path.config", m.config) ++
        windowChecks ++
        nonEmpty(s"$path.inclusionRule", m.inclusionRule) ++
        comparisonChecks ++
        nested(s"$path.inputs", m.inputs) ++
        nested(s"$path.spark", m.spark) ++
        nested(s"$path.outputs", m.outputs) ++
        nonEmpty(s"$path.rerun", m.rerun)
    }
}
