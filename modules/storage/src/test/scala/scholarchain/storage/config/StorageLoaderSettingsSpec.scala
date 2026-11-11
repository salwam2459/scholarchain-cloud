package scholarchain.storage.config

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{ConfigGroup, ConfigLoader, StorageSettings, VectorIndexNames}
import scholarchain.storage.fakes.TestSupport
import scholarchain.storage.ports.{DistanceMetric, VectorDataType, VectorIndexSpec}
import scholarchain.storage.retry.RetryPolicy
import scholarchain.storage.vectors.VectorMetadataSchema

class StorageLoaderSettingsSpec extends AnyFunSuite {
  private def load(hocon: String, names: VectorIndexNames = TestSupport.indexNames) =
    StorageLoaderSettings.fromConfig(ConfigFactory.parseString(hocon).resolve(), names)

  test("a complete section loads every value from configuration") {
    val s = load(TestSupport.settingsHocon()).fold(e => fail(e.mkString("; ")), identity)
    assert(s.retry == RetryPolicy(3, 100, 1000))
    assert(s.s3.rootPrefix == "scholarchain/test")
    assert(s.s3.singlePutMaxBytes == 64 && s.s3.multipartPartBytes == 16 && s.s3.maxParts == 1000)
    assert(s.s3.maxKeyBytes == 1024 && s.s3.maxMetadataBytes == 2048)
  }

  test("a missing key, a placeholder, or a non-integer fails closed and names the key") {
    val missing = load("scholarchain.storage-loader { settings-version = 1 }")
    assert(
      missing.left.exists(_.exists(_.contains("scholarchain.storage-loader.retry.max-attempts")))
    )
    assert(missing.left.exists(_.exists(_.contains("scholarchain.storage-loader.s3.max-parts"))))
    val placeholder =
      load(TestSupport.settingsHocon("scholarchain.storage-loader.s3.root-prefix = \"__UNSET__\""))
    assert(placeholder.left.exists(_.exists(_.contains("s3.root-prefix: still __UNSET__"))))
    val text = load(TestSupport.settingsHocon("scholarchain.storage-loader.s3.max-parts = many"))
    assert(text.left.exists(_.exists(_.contains("not an integer"))))
  }

  test("inconsistent size bounds are refused") {
    val belowMin =
      load(TestSupport.settingsHocon("scholarchain.storage-loader.s3.multipart-part-bytes = 8"))
    assert(belowMin.left.exists(_.exists(_.contains("below min-part-bytes"))))
    val unreachable =
      load(TestSupport.settingsHocon("scholarchain.storage-loader.s3.max-object-bytes = 16001"))
    assert(unreachable.left.exists(_.exists(_.contains("cannot be written in max-parts"))))
    val retry =
      load(TestSupport.settingsHocon("scholarchain.storage-loader.retry.max-delay-ms = 10"))
    assert(retry.left.exists(_.exists(_.contains("max-delay-ms"))))
    val version =
      load(TestSupport.settingsHocon("scholarchain.storage-loader.settings-version = 2"))
    assert(version.left.exists(_.exists(_.contains("unsupported version 2"))))
  }

  test("an unsafe root prefix is refused") {
    Vector("/lead", "trail/", "a//b", "a b", "a/../b").foreach { p =>
      val r =
        load(TestSupport.settingsHocon(s"scholarchain.storage-loader.s3.root-prefix = \"$p\""))
      assert(r.left.exists(_.exists(_.contains("root-prefix"))), p)
    }
  }

  test("the dynamodb section loads table names and every bound from configuration") {
    val s = load(TestSupport.settingsHocon()).fold(e => fail(e.mkString("; ")), identity)
    val d = s.dynamodb
    assert(
      d.tables == DynamoDbTableNames(
        "RunLedger",
        "EntityLinkCache",
        "QuerySession",
        "EvidenceBundle",
        "ArtifactRegistry"
      )
    )
    assert(d.querySessionTtlSeconds == 3600 && d.maxItemBytes == 20000)
    assert(d.maxPartitionKeyBytes == 2048 && d.maxSortKeyBytes == 1024)
    assert(d.batchWriteMaxItems == 4 && d.batchWriteMaxBytes == 80000)
    assert(d.ledgerBufferMaxItems == 50 && d.queryPageLimit == 10)
    assert(
      DynamoDbTableNames.resolve("dev-", d.tables).all.forall(_.startsWith("dev-"))
    )
  }

  test("a missing, placeholder, unsafe, duplicate, or inconsistent dynamodb value fails closed") {
    val missing = load("scholarchain.storage-loader { settings-version = 1 }")
    assert(missing.left.exists(_.exists(_.contains("dynamodb.tables.run-ledger"))))
    assert(missing.left.exists(_.exists(_.contains("dynamodb.query-session-ttl-seconds"))))
    val unset = load(
      TestSupport.settingsHocon(
        "scholarchain.storage-loader.dynamodb.tables.query-session = \"__UNSET__\""
      )
    )
    assert(unset.left.exists(_.exists(_.contains("query-session: still __UNSET__"))))
    val unsafe = load(
      TestSupport.settingsHocon("scholarchain.storage-loader.dynamodb.tables.run-ledger = \"a b\"")
    )
    assert(unsafe.left.exists(_.exists(_.contains("dynamodb.tables.run-ledger"))))
    val dup = load(
      TestSupport.settingsHocon(
        "scholarchain.storage-loader.dynamodb.tables.run-ledger = \"QuerySession\""
      )
    )
    assert(dup.left.exists(_.exists(_.contains("distinct"))))
    val batch = load(
      TestSupport.settingsHocon("scholarchain.storage-loader.dynamodb.batch-write-max-bytes = 10")
    )
    assert(batch.left.exists(_.exists(_.contains("below max-item-bytes"))))
    val buffer = load(
      TestSupport.settingsHocon("scholarchain.storage-loader.dynamodb.ledger-buffer-max-items = 2")
    )
    assert(buffer.left.exists(_.exists(_.contains("below batch-write-max-items"))))
    val ttl = load(
      TestSupport.settingsHocon(
        "scholarchain.storage-loader.dynamodb.query-session-ttl-seconds = 0"
      )
    )
    assert(ttl.left.exists(_.exists(_.contains("query-session-ttl-seconds: must be >= 1"))))
  }

  test("the neptune section loads loader options, windows, and every bound from configuration") {
    val n = load(TestSupport.settingsHocon()).fold(e => fail(e.mkString("; ")), identity).neptune
    assert(
      n.loader == NeptuneLoaderOptions(
        "arn:aws:iam::000000000000:role/test-neptune-load",
        "opencypher",
        "AUTO",
        failOnError = true,
        "MEDIUM",
        updateSingleCardinalityProperties = false,
        queueRequest = true
      )
    )
    assert(n.windows == Vector("2001-2002", "2003-2004", "2001-2004"))
    assert(n.metricsWindow == "2001-2004" && n.coauthorSupportTable == "coauthor-edge-support")
    assert(n.pollIntervalMillis == 50 && n.maxPolls == 5 && n.errorsPerPage == 10)
    assert(n.maxRowsPerTable == 1000 && n.maxRowsPerFile == 3 && n.maxPropertyValueBytes == 512)
    assert(n.maxPathDepth == 3 && n.maxResultLimit == 25)
  }

  test("a missing, placeholder, or invalid neptune value fails closed and names the key") {
    def bad(o: String, expect: String) = {
      val r = load(TestSupport.settingsHocon(s"scholarchain.storage-loader.neptune.$o"))
      assert(r.left.exists(_.exists(_.contains(expect))), (o, r))
    }
    bad("mode = \"OVERWRITE\"", "neptune.mode: must be one of AUTO, NEW, RESUME")
    bad("parallelism = \"MAX\"", "neptune.parallelism: must be one of")
    bad("format = \"csv\"", "neptune.format: must be one of opencypher")
    bad("load-role-arn = \"__UNSET__\"", "load-role-arn: still __UNSET__")
    bad("load-role-arn = \"arn:aws:iam::123:user/x\"", "not an IAM role ARN")
    bad("fail-on-error = maybe", "fail-on-error: must be true or false")
    bad("windows = []", "neptune.windows: empty")
    bad("windows = [\"2001-2002\", \"2001-2002\"]", "not distinct")
    bad("windows = [\"2002-2001\"]", "start year is after end year")
    bad("windows = [\"2001 - 2002\"]", "not canonical")
    bad("metrics-window = \"1999-2000\"", "is not one of neptune.windows")
    bad("max-polls = 0", "neptune.max-polls: must be >= 1")
    bad("max-path-depth = 0", "neptune.max-path-depth: must be >= 1")
    val missing = load("scholarchain.storage-loader { settings-version = 1 }")
    assert(missing.left.exists(_.exists(_.contains("neptune.load-role-arn"))))
    assert(missing.left.exists(_.exists(_.contains("neptune.windows"))))
  }

  test("buckets come from core's storage group: raw zone in the raw bucket, the rest in curated") {
    val core =
      StorageSettings(
        "raw-b",
        "sample-b",
        "curated-b",
        "neptune",
        "prefix",
        "vec-b",
        TestSupport.indexNames
      )
    assert(S3Buckets.fromCore(core) == S3Buckets("raw-b", "curated-b"))
  }

  test("the s3vectors section defines the five required indexes from configuration") {
    val s = load(TestSupport.settingsHocon()).fold(e => fail(e.mkString("; ")), identity)
    val v = s.s3vectors
    assert(v.indexes.map(_.logicalName) == S3VectorsSettings.RequiredIndexes)
    val profile = v.index("researcher-profile-v1").get
    assert(
      profile.spec == VectorIndexSpec(
        "test-researcher-profile-v1",
        4,
        DistanceMetric.Cosine,
        VectorDataType.Float32,
        VectorMetadataSchema.NonFilterableKeys
      )
    )
    assert(v.indexForDocumentType("WORK").map(_.logicalName).contains("paper-abstract-v1"))
    assert(v.batchSize == 2 && v.maxVectorsPerPut == 500 && v.maxTopK == 5)
    assert(v.columns == VectorColumns("summaryKind", "subjectId", "summaryVersion"))
  }

  test("a missing, placeholder, or inconsistent s3vectors value fails closed") {
    def errs(o: String) = load(TestSupport.settingsHocon(o)).left.getOrElse(Vector.empty)
    val p = "scholarchain.storage-loader.s3vectors"
    val idx = s"$p.indexes.paper-abstract-v1"
    assert(errs(s"$p.batch-size = 501").exists(_.contains("exceeds max-vectors-per-put")))
    assert(errs(s"$idx.dimension = 5000").exists(_.contains("outside [1, 4096]")))
    assert(errs(s"$idx.dimension = \"__UNSET__\"").exists(_.contains("still __UNSET__")))
    assert(errs(s"$idx.distance-metric = dotproduct").exists(_.contains("distance-metric")))
    assert(errs(s"$idx.data-type = float16").exists(_.contains("data-type")))
    assert(
      errs(s"$idx.document-types = [\"RESEARCHER_PROFILE\"]").exists(
        _.contains("more than one index")
      )
    )
    assert(errs(s"$idx.non-filterable-keys = [\"textKey\"]").exists(_.contains("must be exactly")))
    assert(
      errs(s"$p.max-filterable-metadata-bytes = 4096").exists(
        _.contains("exceeds max-metadata-bytes")
      )
    )
    assert(errs(s"$p.max-metadata-keys = 5").exists(_.contains("is below the 18 keys")))
    assert(errs(s"$p.max-key-bytes = 10").exists(_.contains("below the vector key length 70")))
    assert(errs(s"$p.windows = [\"2001-02\"]").exists(_.contains("s3vectors.windows")))
    val missing =
      load("scholarchain.storage-loader { settings-version = 1 }").left.getOrElse(Vector.empty)
    assert(missing.exists(_.contains(s"$p.indexes: must be an object keyed by exactly core's")))
    assert(missing.exists(_.contains(s"$p.indexes.topic-institution-summary-v1.dimension")))
    assert(missing.exists(_.contains(s"$p.max-top-k")))
  }

  test("each physical index name comes from core's vector-indexes, keyed by logical name") {
    val names = VectorIndexNames(
      researcherProfile = "env-a-profiles",
      collaborationCommunity = "env-a-communities",
      paperAbstract = "env-a-abstracts",
      collaborationPath = "env-a-paths",
      topicInstitutionSummary = "env-a-topics"
    )
    val v =
      load(TestSupport.settingsHocon(), names).fold(e => fail(e.mkString("; ")), identity).s3vectors
    assert(v.indexes.map(i => i.logicalName -> i.spec.name) == names.byLogicalName)
    assert(v.index("paper-abstract-v1").map(_.spec.name).contains("env-a-abstracts"))
    assert(v.indexForDocumentType("COMMUNITY").map(_.spec.name).contains("env-a-communities"))
    // The spec half is unchanged by the names: only `name` differs from the default names' load.
    val d = load(TestSupport.settingsHocon()).fold(e => fail(e.mkString("; ")), identity).s3vectors
    assert(v.indexes.map(_.spec.copy(name = "")) == d.indexes.map(_.spec.copy(name = "")))
    assert(S3VectorsSettings.RequiredIndexes == VectorIndexNames.LogicalNames)
  }

  test("names resolved by core's loader (file and environment override) reach the index specs") {
    val coreFile =
      """scholarchain {
        |  config-version = 1
        |  environment = "test"
        |  aws.region = "test-region-placeholder"
        |  storage {
        |    raw-bucket = "test-raw", sample-bucket = "test-sample", curated-bucket = "test-curated"
        |    neptune-endpoint = "test-neptune", dynamodb-table-prefix = "test-", vector-bucket = "test-vec"
        |    vector-indexes {
        |      researcher-profile-v1 = "file-profiles"
        |      collaboration-community-v1 = "file-communities"
        |      paper-abstract-v1 = "file-abstracts"
        |      collaboration-path-v1 = "file-paths"
        |      topic-institution-summary-v1 = "file-topics"
        |    }
        |  }
        |}
        |""".stripMargin + TestSupport.settingsHocon()
    val file = ConfigLoader.parseText(coreFile).fold(e => fail(e.toString), identity)
    val defaults = ConfigLoader.defaults.fold(e => fail(e.toString), identity)
    val env = Map("SCHOLARCHAIN_VECTOR_INDEX_PAPER_ABSTRACT_V1" -> "env-abstracts")
    val storage = ConfigLoader
      .resolve(env, Some(file), defaults, Set(ConfigGroup.Storage))
      .fold(e => fail(e.toString), identity)
      .config
      .storage
      .get
    val v = StorageLoaderSettings
      .fromConfig(file.resolve(), storage.vectorIndexes)
      .fold(e => fail(e.mkString("; ")), identity)
      .s3vectors
    assert(
      v.indexes.map(_.spec.name) ==
        Vector("file-profiles", "file-communities", "env-abstracts", "file-paths", "file-topics")
    )
    assert(storage.vectorBucket == "test-vec")
  }

  test("the storage-loader spec set must be exactly core's five logical indexes") {
    val p = "scholarchain.storage-loader.s3vectors.indexes"
    val extra = load(
      TestSupport.settingsHocon(
        s"""$p.venue-summary-v1 = $${vectorIndexDefaults} { document-types = ["VENUE"] }"""
      )
    ).left.getOrElse(Vector.empty)
    assert(
      extra.exists(_.contains(s"$p.venue-summary-v1: unknown vector index 'venue-summary-v1'"))
    )
    val withoutPath = ConfigFactory
      .parseString(TestSupport.settingsHocon())
      .resolve()
      .withoutPath(s"$p.collaboration-path-v1")
    val missing = StorageLoaderSettings
      .fromConfig(withoutPath, TestSupport.indexNames)
      .left
      .getOrElse(Vector.empty)
    assert(missing.exists(_.contains(s"$p.collaboration-path-v1.dimension")))
    assert(missing.exists(_.contains(s"$p.collaboration-path-v1.document-types")))
    val notObject = load(TestSupport.settingsHocon(s"""$p = "all""""))
    assert(notObject.left.exists(_.exists(_.contains(s"$p: must be an object"))))
  }

  test("an index-name in the storage-loader section is refused and points at core's key") {
    val idx = "scholarchain.storage-loader.s3vectors.indexes.paper-abstract-v1"
    val r = load(TestSupport.settingsHocon(s"""$idx.index-name = "test-paper-abstract-v1""""))
    assert(
      r.left.exists(
        _.exists(e =>
          e.contains(s"$idx.index-name: removed") &&
            e.contains("scholarchain.storage.vector-indexes.paper-abstract-v1")
        )
      ),
      r
    )
    val typo = load(TestSupport.settingsHocon(s"$idx.dimensions = 4"))
    assert(typo.left.exists(_.exists(_.contains(s"$idx.dimensions: unknown index spec key"))))
  }

  test("an empty, placeholder, malformed, or duplicate physical name from core fails closed") {
    val n = TestSupport.indexNames
    def errs(names: VectorIndexNames) =
      load(TestSupport.settingsHocon(), names).left.getOrElse(Vector.empty)
    val key = "scholarchain.storage.vector-indexes"
    assert(
      errs(n.copy(paperAbstract = "")).exists(
        _.contains(s"$key.paper-abstract-v1: no physical index name")
      )
    )
    assert(
      errs(n.copy(collaborationPath = "__UNSET__")).exists(
        _.contains(s"$key.collaboration-path-v1: no physical index name")
      )
    )
    assert(
      errs(n.copy(topicInstitutionSummary = "Bad_Name")).exists(
        _.contains(s"$key.topic-institution-summary-v1: must be 3-63")
      )
    )
    assert(
      errs(n.copy(paperAbstract = n.researcherProfile)).exists(
        _.contains(s"$key: physical index names must be distinct")
      )
    )
  }
}
