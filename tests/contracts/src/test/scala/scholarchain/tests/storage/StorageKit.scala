package scholarchain.tests.storage

import java.nio.charset.StandardCharsets
import java.time.{Clock, Instant, ZoneOffset}

import com.typesafe.config.ConfigFactory
import scholarchain.core.*
import scholarchain.core.config.VectorIndexNames
import scholarchain.storage.config.{S3Buckets, StorageLoaderSettings}
import scholarchain.storage.items.*
import scholarchain.storage.objects.{ObjectProvenance, VersionedObjectWriter}
import scholarchain.storage.ports.*
import scholarchain.storage.retry.{Retrier, RetryPolicy}
import scholarchain.storage.vectors.VectorMetadataSchema

/**
 * Settings, identifiers, and record builders shared by the Phase 7 storage suites (owner:
 * test-engineer). Every value is synthetic; no bucket, account, endpoint, or secret is real. The
 * settings HOCON below is written for these suites (it is not copied from the storage module's
 * tests) and states every key the storage settings loader requires.
 */
object StorageKit {

  def utf8(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_8)
  def text(b: Array[Byte]): String = new String(b, StandardCharsets.UTF_8)
  def sha(b: Array[Byte]): String = "sha256:" + Sha256.hex(b)

  val IndexNames: Map[String, String] = Map(
    "researcher-profile-v1" -> "adv-researcher-profile-v1",
    "collaboration-community-v1" -> "adv-collaboration-community-v1",
    "paper-abstract-v1" -> "adv-paper-abstract-v1",
    "collaboration-path-v1" -> "adv-collaboration-path-v1",
    "topic-institution-summary-v1" -> "adv-topic-institution-summary-v1"
  )

  /**
   * Core's physical index names (`storage.vector-indexes.<logical>`) for these suites, built from
   * [[IndexNames]]. Since Phase 7 repair 02 the storage loader takes physical names only from core.
   */
  def vectorIndexNames(names: Map[String, String] = IndexNames): VectorIndexNames =
    VectorIndexNames(
      researcherProfile = names("researcher-profile-v1"),
      collaborationCommunity = names("collaboration-community-v1"),
      paperAbstract = names("paper-abstract-v1"),
      collaborationPath = names("collaboration-path-v1"),
      topicInstitutionSummary = names("topic-institution-summary-v1")
    )
  val DocTypes: Map[String, String] = Map(
    "researcher-profile-v1" -> "RESEARCHER_PROFILE",
    "collaboration-community-v1" -> "COMMUNITY",
    "paper-abstract-v1" -> "WORK",
    "collaboration-path-v1" -> "COLLABORATION_PATH",
    // Phase 8 decision: topic-institution-summary-v1 holds INSTITUTION documents only.
    "topic-institution-summary-v1" -> "INSTITUTION"
  )
  val Dimension = 3

  /** One index spec block (no physical name: that is core's). `extra` is appended inside it. */
  def indexSpec(logical: String, extra: String = ""): String = {
    val nonFilterable =
      VectorMetadataSchema.NonFilterableKeys.toVector.sorted.map(k => s"\"$k\"").mkString(", ")
    s"""$logical { dimension = $Dimension, distance-metric = "cosine",
       |  data-type = "float32", non-filterable-keys = [$nonFilterable],
       |  document-types = ["${DocTypes(logical)}"] $extra }""".stripMargin
  }

  /** The five spec blocks, one per core logical index. */
  def defaultSpecBlocks: Vector[String] = IndexNames.keys.toVector.sorted.map(l => indexSpec(l))

  def hocon(overrides: String): String = hocon(overrides, defaultSpecBlocks)

  /** The settings HOCON with the given `s3vectors.indexes` spec blocks. */
  def hocon(overrides: String, specBlocks: Vector[String]): String = {
    val indexes = specBlocks.mkString("\n")
    s"""scholarchain.storage-loader {
       |  settings-version = 1
       |  retry { max-attempts = 3, base-delay-ms = 10, max-delay-ms = 25 }
       |  s3 {
       |    root-prefix = "adv/test"
       |    single-put-max-bytes = 1024
       |    multipart-part-bytes = 256
       |    min-part-bytes = 256
       |    max-parts = 100
       |    max-object-bytes = 25600
       |    max-key-bytes = 1024
       |    max-metadata-bytes = 2048
       |    max-manifest-bytes = 1000000
       |  }
       |  dynamodb {
       |    tables {
       |      run-ledger = "adv-RunLedger"
       |      entity-link-cache = "adv-EntityLinkCache"
       |      query-session = "adv-QuerySession"
       |      evidence-bundle = "adv-EvidenceBundle"
       |      artifact-registry = "adv-ArtifactRegistry"
       |    }
       |    query-session-ttl-seconds = 7200
       |    max-item-bytes = 20000
       |    max-partition-key-bytes = 2048
       |    max-sort-key-bytes = 1024
       |    batch-write-max-items = 3
       |    batch-write-max-bytes = 60000
       |    ledger-buffer-max-items = 40
       |    query-page-limit = 10
       |    max-manifest-bytes = 1000000
       |  }
       |  neptune {
       |    load-role-arn = "arn:aws:iam::000000000000:role/adv-neptune-load"
       |    format = "opencypher"
       |    mode = "AUTO"
       |    fail-on-error = true
       |    parallelism = "LOW"
       |    update-single-cardinality-properties = false
       |    queue-request = true
       |    windows = ["2001-2002"]
       |    metrics-window = "2001-2002"
       |    coauthor-support-table = "coauthor-edge-support"
       |    poll-interval-ms = 0
       |    max-polls = 3
       |    errors-per-page = 4
       |    max-rows-per-table = 100
       |    max-rows-per-file = 2
       |    max-property-value-bytes = 256
       |    max-path-depth = 3
       |    max-result-limit = 20
       |  }
       |  s3vectors {
       |    windows = ["2001-2002"]
       |    columns { document-type = "summaryKind", subject-id = "subjectId", source-version = "summaryVersion" }
       |    batch-size = 2
       |    max-vectors-per-put = 500
       |    max-request-bytes = 50000
       |    max-get-keys = 100
       |    max-key-bytes = 1024
       |    min-dimension = 1
       |    max-dimension = 4096
       |    max-metadata-bytes = 2048
       |    max-filterable-metadata-bytes = 1024
       |    max-metadata-keys = 50
       |    max-non-filterable-keys = 10
       |    max-list-values = 4
       |    max-value-bytes = 256
       |    max-text-bytes = 2048
       |    max-top-k = 5
       |    max-rows-per-table = 100
       |    indexes {
       |$indexes
       |    }
       |  }
       |}
       |$overrides
       |""".stripMargin
  }

  /** Loads the storage settings without throwing, for the configuration adversarial cases. */
  def loadSettings(
      overrides: String = "",
      specBlocks: Vector[String] = defaultSpecBlocks,
      names: VectorIndexNames = vectorIndexNames()
  ): Either[Vector[String], StorageLoaderSettings] =
    StorageLoaderSettings.fromConfig(
      ConfigFactory.parseString(hocon(overrides, specBlocks)).resolve(),
      names
    )

  def settings(overrides: String = ""): StorageLoaderSettings =
    loadSettings(overrides)
      .fold(e => throw new IllegalStateException(e.mkString("\n")), identity)

  lazy val Settings: StorageLoaderSettings = settings()
  val Buckets: S3Buckets = S3Buckets(raw = "adv-raw-bucket", curated = "adv-curated-bucket")

  def retrier(sleeper: NoSleep = new NoSleep, attempts: Int = 3): Retrier =
    new Retrier(RetryPolicy(attempts, 10L, 25L), sleeper, FullJitter)

  val FixedInstant: Instant = Instant.parse("2026-11-01T12:00:00Z")
  def clockAt(i: Instant): Clock = Clock.fixed(i, ZoneOffset.UTC)

  // ---- DynamoDB tables over one fake store

  def tableNames: Map[String, KeySchema] = {
    val t = Settings.dynamodb.tables
    Map(
      t.runLedger -> Tables.RunLedger.keys,
      t.entityLinkCache -> Tables.EntityLinkCache.keys,
      t.querySession -> Tables.QuerySession.keys,
      t.evidenceBundle -> Tables.EvidenceBundle.keys,
      t.artifactRegistry -> Tables.ArtifactRegistry.keys
    )
  }

  final class Dynamo(val store: FakeItemStore, val sleeper: NoSleep, attempts: Int = 3) {
    val limits = Settings.dynamodb
    val names = limits.tables
    val retrierUsed: Retrier = retrier(sleeper, attempts)
    val writer = new ConditionalItemWriter(store, retrierUsed, limits)
    var now: Instant = FixedInstant
    val clock: Clock = new Clock {
      def getZone = ZoneOffset.UTC
      override def withZone(z: java.time.ZoneId): Clock = this
      def instant(): Instant = now
    }
    val links = new EntityLinkCacheTable(store, names.entityLinkCache, writer, limits)
    val sessions = new QuerySessionTable(store, names.querySession, writer, limits, clock)
    val bundles = new EvidenceBundleTable(store, names.evidenceBundle, writer, limits)
    val artifacts = new ArtifactRegistryTable(store, names.artifactRegistry, writer, limits)
    def ledger(session: String = "0123456789abcdef0123456789abcdef"): RunLedgerTable =
      new RunLedgerTable(
        store,
        names.runLedger,
        retrierUsed,
        limits,
        clock,
        session,
        "adv-test-loader"
      )
  }

  def dynamo(attempts: Int = 3): Dynamo =
    new Dynamo(new FakeItemStore(tableNames), new NoSleep, attempts)

  /**
   * The stored bundle item of `b`, selected by its key (queryId, bundleId), never by position:
   * since Phase 10 the EvidenceBundle table also holds evidence pointer items
   * (`evidence#<evidenceId>`, `<bundleId>`), which sort before ordinary query IDs.
   */
  def storedBundleItem(dy: Dynamo, b: EvidenceBundle): Item = {
    val k = Tables.EvidenceBundle.keys
    val hits = dy.store
      .items(dy.names.evidenceBundle)
      .filter(i =>
        i.string(k.partitionKey).contains(b.queryId) && i.string(k.sortKey).contains(b.bundleId)
      )
    assert(hits.size == 1, s"expected exactly one bundle item for ${b.queryId}/${b.bundleId}")
    assert(hits.head.string(EvidenceBundleTable.Record).isDefined, "selected item is not a bundle")
    hits.head
  }

  def objectWriter(store: ObjectStore, sleeper: NoSleep = new NoSleep): VersionedObjectWriter =
    new VersionedObjectWriter(store, retrier(sleeper), Settings.s3)

  // ---- Identifiers

  private def orThrow[A](e: Either[String, A]): A =
    e.fold(m => throw new IllegalStateException(m), identity)

  /** Researcher-identity IDs in canonical (ascending) order: r(0) < r(1) < r(2) < ... */
  lazy val Researchers: Vector[String] =
    (1 to 6)
      .map(i => orThrow(ResearcherId.identity("identity-v1", s"adv-anchor-$i")))
      .sorted
      .toVector
  def r(i: Int): String = Researchers(i)

  def work(key: String): String = orThrow(WorkId.of(WorkIdNamespace.DblpKey, key))
  def mention(key: String, pos: Int): String = orThrow(MentionId.of(SourceType.Dblp, key, pos))

  val CoauthorPolicy = "coauthor-v1"
  val Window = "2001-2002"
  val TW: TimeWindow = TimeWindow(2001, 2002)

  def coauthorEdgeId(a: String, b: String, w: TimeWindow = TW, p: String = CoauthorPolicy): String =
    orThrow(CoauthorEdgeId.of(a, b, w, p))

  val Stage = "spark.collaboration-pipeline"
  val CodeVersion = "0a1b2c3d4e5f60718293a4b5c6d7e8f901234567"
  val Snapshot = "adv-synthetic-2026-11"
  val Nonce = "fedcba9876543210fedcba9876543210"
  val InputDigest: String = Sha256.contentHash("adversarial input manifest")
  val ConfigDigest: String = Sha256.contentHash("adversarial settings")
  lazy val Fingerprint: String = orThrow(
    RunFingerprint.of(Stage, CodeVersion, InputDigest, ConfigDigest)
  )
  lazy val RunIdValue: String = orThrow(RunId.fromFingerprint(Fingerprint, Nonce))
  lazy val OtherRunId: String =
    orThrow(RunId.fromFingerprint(Fingerprint, "00000000000000000000000000000001"))

  def provenance(runId: String = RunIdValue, recordId: String = "adv-record-1"): Provenance =
    Provenance(
      "provenance-v1",
      SourceType.ScholarChain,
      recordId,
      Snapshot,
      runId,
      Stage,
      Some("er-v1+coauthor-v1"),
      Vector.empty
    )

  def objectProvenance(recordId: String = "adv-record-1"): ObjectProvenance =
    ObjectProvenance(
      SourceType.ScholarChain,
      recordId,
      "authored/window=2001-2002/part-00000.parquet",
      Snapshot,
      RunIdValue,
      Stage,
      "spark-load-manifest-v1",
      Some("er-v1+coauthor-v1")
    )

  // ---- Core records for the DynamoDB tables

  def decision(
      source: String = mention("conf/adv/A1", 1),
      target: String = r(0),
      confidence: Double = 0.97,
      policy: String = "er-v1",
      runId: String = RunIdValue
  ): MatchDecision =
    MatchDecision(
      "match-decision-v1",
      orThrow(MatchDecisionId.of(source, target, policy, runId)),
      source,
      target,
      Map("nameSimilarity" -> 0.93),
      Vector("orcid-match"),
      MatchOutcome.Accepted,
      confidence,
      Vector("ORCID_EQUAL"),
      policy,
      None,
      None,
      "2026-11-01T10:00:00Z",
      runId,
      provenance(runId, source)
    )

  def plan(queryId: String = "q-adv-1", question: String = "Who collaborates with A?"): QueryPlan =
    QueryPlan(
      SchemaVersions.QueryPlan.current,
      queryId,
      question,
      Vector(QueryIntent.DirectCoauthors),
      Vector(QueryOperation.ResolveResearchers),
      Vector("A. Researcher"),
      Some(TW),
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      None,
      QueryLimits(10, 5, 3, 20),
      "planner-v1"
    )

  def evidenceItem(
      target: String,
      score: Double = 0.5,
      uri: String = "s3://adv/x"
  ): EvidenceItem = {
    val p = provenance(recordId = s"ev-$target")
    val id = orThrow(
      EvidenceId.of(
        EvidenceType.SourceRecord,
        target,
        None,
        uri,
        None,
        None,
        None,
        None,
        None,
        None,
        None,
        None,
        p
      )
    )
    EvidenceItem(
      SchemaVersions.EvidenceItem.current,
      id,
      EvidenceType.SourceRecord,
      target,
      None,
      uri,
      None,
      None,
      None,
      None,
      None,
      None,
      None,
      score,
      None,
      None,
      p
    )
  }

  def bundle(
      queryId: String = "q-adv-1",
      items: Vector[EvidenceItem] = Vector(evidenceItem(r(0)))
  ): EvidenceBundle =
    EvidenceBundle(
      SchemaVersions.EvidenceBundle.current,
      orThrow(EvidenceBundleId.of(queryId, items.map(_.evidenceId))),
      queryId,
      items,
      truncated = false,
      provenance(recordId = s"bundle-$queryId")
    )

  def answer(b: EvidenceBundle, summary: String = "A collaborates with B."): AnswerResponse =
    AnswerResponse(
      "answer-response-v1",
      b.queryId,
      summary,
      Vector(
        AnswerClaim(
          "answer-claim-v1",
          "c1",
          summary,
          b.items.map(_.evidenceId).take(1),
          VerificationStatus.Verified,
          None
        )
      ),
      b.bundleId,
      VerificationStatus.Verified,
      Vector("prompt-v1"),
      Vector("model-v1")
    )

  def exportTable(
      name: String,
      files: Vector[(String, Array[Byte])],
      rows: Map[String, Long]
  ): ExportTable = {
    val fs = files.map { case (p, b) => ExportFile(p, b.length.toLong, sha(b)) }.sortBy(_.path)
    ExportTable(
      name,
      name,
      "parquet",
      "window",
      Vector("id"),
      uniqueKey = true,
      rows.values.sum,
      rows,
      0L,
      Vector(ExportColumn("id", "string"), ExportColumn("window", "string")),
      fs.size.toLong,
      fs.map(_.bytes).sum,
      ExportTable.checksumOf(fs),
      fs
    )
  }

  def artifact(table: ExportTable, target: LoadTarget = LoadTarget.DynamoDb): ArtifactEntry =
    ArtifactEntry(
      RunIdValue,
      target,
      table,
      Some(("id", "window")),
      Stage,
      CodeVersion,
      Snapshot,
      "spark-load-manifest-v1",
      Sha256.contentHash("lm"),
      Sha256.contentHash("rm"),
      provenance()
    )
}
