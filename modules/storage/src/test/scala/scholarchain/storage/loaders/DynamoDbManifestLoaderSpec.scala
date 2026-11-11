package scholarchain.storage.loaders

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core._
import scholarchain.storage.fakes._
import scholarchain.storage.items._
import scholarchain.storage.ports._

class DynamoDbManifestLoaderSpec extends AnyFunSuite {
  private val fixture = DynamoRunFixture.build()
  private val runId = SparkRunFixture.RunIdValue

  final private class Env(overrides: String = "") {
    val dynamo = new DynamoEnv(overrides)
    val ledger = new InMemoryLedger
    val loader = new DynamoDbManifestLoader(
      dynamo.registry,
      dynamo.names.artifactRegistry,
      dynamo.settings,
      ledger
    )
    def registered: Vector[Item] = dynamo.store.items(dynamo.names.artifactRegistry)
  }

  private val unique = DynamoRunFixture.Specs.map(_.table).filterNot(DynamoRunFixture.NonUnique)

  test("mappings whose item key does not cover the declared unique key are refused, not loaded") {
    val env = new Env
    val report = env.loader.load(fixture.directory())
    assert(report.status == StagingStatus.Incomplete, report)
    assert(report.rejected.size == 3, report.rejected.map(r => r.reason.wire + " " + r.detail))
    val refused = report.rejected.filter(_.reason == RejectReason.NonUniqueItemKey)
    assert(refused.map(_.key.sortValue).toSet == DynamoRunFixture.NonUnique.map("dynamodb#" + _))
    val pq = refused.find(_.key.sortValue == "dynamodb#path-queries").get.detail
    assert(pq.contains("(benchmarkId, window)") && pq.contains("missing: queryId"))
    val pe = refused.find(_.key.sortValue == "dynamodb#path-evidence").get.detail
    assert(pe.contains("missing: hopId, window"))
    val tc = refused.find(_.key.sortValue == "dynamodb#researcher-temporal-changes").get.detail
    assert(tc.contains("missing: window"))
    // Nothing of a refused table reaches the store; every other table is registered.
    assert(env.registered.flatMap(_.string("tableName")).toSet == unique.toSet)
    assert(report.created.size == unique.size)
    val rejectedEvents = env.ledger.events.collect {
      case r: LoadEvent.Rejected if r.reason == RejectReason.NonUniqueItemKey => r
    }
    assert(rejectedEvents.size == 3)
    assert(
      env.ledger.events.last == LoadEvent.Finished(runId, "dynamodb", "memory:run", 8, 0, 3, false)
    )
  }

  test("registered artifacts carry the validated item key, the export table, and full provenance") {
    val env = new Env
    env.loader.load(fixture.directory())
    val e = env.dynamo.registry
      .get(runId, LoadTarget.DynamoDb, "researcher-collaboration-stats")
      .toOption
      .flatten
      .get
    assert(e.itemKey.contains(("researcherId", "window")))
    assert(e.table == fixture.manifest.items.head.table)
    assert(e.provenance == fixture.runManifest.provenance)
    assert(e.snapshot == SparkRunFixture.Snapshot && e.stage == SparkRunFixture.Stage)
    val item =
      env.registered.find(_.string("tableName").contains("researcher-collaboration-stats")).get
    val p = ItemProvenance.decode(item).toOption.get
    assert(p.sourceDataset == SourceType.ScholarChain && p.runId == runId)
    assert(
      p.sourceRecordId == SparkRunFixture.UpstreamRunId && p.snapshot == SparkRunFixture.Snapshot
    )
    assert(p.policyVersion.contains("er-v1+identity-v1"))
    assert(item.string(Attr.SchemaVersion).contains(Tables.ArtifactRegistry.itemSchemaVersion))
    val (all, more) = env.dynamo.registry.list(runId, Some(LoadTarget.DynamoDb)).toOption.get
    assert(all.size == 8 && !more)
    val paged = new Env("scholarchain.storage-loader.dynamodb.query-page-limit = 5")
    paged.loader.load(fixture.directory())
    val (page, hasMore) = paged.dynamo.registry.list(runId, None).toOption.get
    assert(page.size == 5 && hasMore)
  }

  test("reloading the same manifest is idempotent: every registration is Unchanged") {
    val env = new Env
    env.loader.load(fixture.directory())
    val before = env.registered
    val second = env.loader.load(fixture.directory())
    assert(second.created.isEmpty)
    assert(second.unchanged.size == unique.size)
    assert(second.conflicts.isEmpty)
    assert(env.registered == before)
    assert(
      env.ledger.events.last == LoadEvent.Finished(runId, "dynamodb", "memory:run", 0, 8, 3, false)
    )
  }

  test("a manifest of only unique-key mappings loads Complete and reloads Complete") {
    val env = new Env
    val clean = DynamoRunFixture.build(
      DynamoRunFixture.Specs.filterNot(s => DynamoRunFixture.NonUnique(s.table))
    )
    assert(env.loader.load(clean.directory()).status == StagingStatus.Complete)
    val again = env.loader.load(clean.directory())
    assert(again.status == StagingStatus.Complete && again.unchanged.size == 8)
  }

  test(
    "a changed description of an already registered table is a Conflict and is not overwritten"
  ) {
    val env = new Env
    val clean = DynamoRunFixture.build(DynamoRunFixture.Specs.take(1))
    env.loader.load(clean.directory())
    val before = env.registered
    val changedSpec = DynamoRunFixture.Specs.head.copy(
      columns = DynamoRunFixture.Specs.head.columns :+ ("extra" -> "bigint")
    )
    val changed = DynamoRunFixture.build(Vector(changedSpec))
    val report = env.loader.load(changed.directory())
    assert(report.status == StagingStatus.Incomplete)
    assert(report.conflicts.size == 1)
    assert(env.registered == before)
    assert(env.ledger.events.exists {
      case r: LoadEvent.Rejected => r.reason == RejectReason.KeyConflict
      case _                     => false
    })
  }

  test("a tampered or missing data file rejects that table before registration") {
    val env = new Env
    val dir = fixture.directory()
    val first = fixture.manifest.items.head.table.files.head.path
    dir.files(first) = dir.files(first).map(b => (b ^ 1).toByte) // same length, other content
    dir.files.remove(fixture.manifest.items(1).table.files.head.path)
    val report = env.loader.load(dir)
    val reasons = report.rejected.map(r => r.key.sortValue -> r.reason).toMap
    assert(reasons("dynamodb#researcher-collaboration-stats") == RejectReason.HashMismatch)
    assert(reasons("dynamodb#researcher-components") == RejectReason.SourceMissing)
    assert(!env.registered.exists(_.string("tableName").contains("researcher-collaboration-stats")))
  }

  test(
    "a manifest of another target, an invalid manifest, or a disagreeing run manifest is refused"
  ) {
    val env = new Env
    val dir = fixture.directory()
    val s3 = SparkRunFixture.build().manifest
    dir.files(LoadManifest.relativePath(LoadTarget.DynamoDb)) =
      TestSupport.utf8(upickle.default.write[LoadManifest](s3))
    val wrong = env.loader.load(dir)
    assert(
      wrong.status == StagingStatus.Refused && wrong.refusal.exists(
        _.contains("expected 'dynamodb'")
      )
    )

    val bad = fixture.directory()
    val broken = fixture.manifest.copy(items =
      fixture.manifest.items.map(m => m.copy(sortKeyColumn = "absent"))
    )
    bad.files(LoadManifest.relativePath(LoadTarget.DynamoDb)) =
      TestSupport.utf8(upickle.default.write[LoadManifest](broken))
    assert(env.loader.load(bad).status == StagingStatus.Refused)

    val mismatch = fixture.directory()
    val other = fixture.manifest.copy(snapshot = "other-snapshot")
    mismatch.files(LoadManifest.relativePath(LoadTarget.DynamoDb)) =
      TestSupport.utf8(upickle.default.write[LoadManifest](other))
    val refused = env.loader.load(mismatch)
    assert(
      refused.status == StagingStatus.Refused && refused.refusal.exists(_.contains("snapshot"))
    )

    assert(env.registered.isEmpty)
    assert(env.ledger.events.collect { case r: LoadEvent.ManifestRefused => r }.size == 3)
  }

  test("ledger write failures make the load Incomplete and are reported") {
    val env = new Env
    env.ledger.failWith = Some(StorageError.Permanent("BatchWriteItem", "down"))
    val clean = DynamoRunFixture.build(DynamoRunFixture.Specs.take(1))
    val report = env.loader.load(clean.directory())
    assert(report.status == StagingStatus.Incomplete && report.ledgerErrors.nonEmpty)
  }
}

class ItemKeyCoverageSpec extends AnyFunSuite {
  private def mapping(spec: DynamoRunFixture.Spec) =
    DynamoRunFixture.mapping(spec, scala.collection.mutable.Map.empty)

  test("an item key that covers the declared key and the partition column is accepted") {
    DynamoRunFixture.Specs.filterNot(s => DynamoRunFixture.NonUnique(s.table)).foreach { s =>
      assert(ItemKeyCoverage.check(mapping(s)) == Right(()), s.table)
    }
  }

  test("a key missing a declared key column or the window is refused") {
    DynamoRunFixture.Specs.filter(s => DynamoRunFixture.NonUnique(s.table)).foreach { s =>
      assert(ItemKeyCoverage.check(mapping(s)).isLeft, s.table)
    }
  }

  test("a table without a unique key, or with key columns of a non-key type, is refused") {
    val base = DynamoRunFixture.Specs.head
    val m = mapping(base)
    assert(
      ItemKeyCoverage
        .check(m.copy(table = m.table.copy(uniqueKey = false)))
        .left
        .exists(_.contains("no unique key"))
    )
    val doubleKey = mapping(
      DynamoRunFixture.Spec(
        "scores",
        Vector("score"),
        Vector("score" -> "double", "window" -> "string"),
        "score",
        "window"
      )
    )
    assert(ItemKeyCoverage.check(doubleKey).left.exists(_.contains("unsupported types")))
  }
}
