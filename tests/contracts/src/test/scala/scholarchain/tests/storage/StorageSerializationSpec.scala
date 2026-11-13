package scholarchain.tests.storage

import java.nio.file.{Files, Path, Paths}

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.storage.graph.*
import scholarchain.storage.items.*
import scholarchain.storage.loaders.S3StagingManifest
import scholarchain.storage.objects.{ObjectMetadata, StoredMetadata}
import scholarchain.storage.ports.*
import scholarchain.storage.vectors.{VectorMetadata, VectorMetadataSchema}
import scholarchain.tests.storage.StorageKit.*

/**
 * Category 1, serialization and deserialization of every storage wire form (Phase 7 "Required
 * tests": serialization and deserialization).
 *
 * Requirements covered:
 *   - R-SER-S3: S3 object user metadata (`ObjectMetadata`) and the staging manifest
 *     (`s3-staging-manifest-v1`) round-trip exactly; S3's lower-cased metadata keys decode.
 *   - R-SER-DDB: every DynamoDB item type (EntityLinkCache, QuerySession, EvidenceBundle,
 *     ArtifactRegistry, RunLedger) decodes back to the record that was written, through this
 *     suite's own item store; all six RunLedger event types round-trip.
 *   - R-SER-CSV: Neptune openCypher CSV node and edge rows round-trip with quoting (quotes, commas,
 *     non-ASCII, number-looking strings), typed numbers and booleans, deterministic bytes.
 *   - R-SER-VEC: vector metadata `vector-metadata-v1` round-trips with and without optional keys.
 *   - R-SER-LM: the core load manifests Spark writes (core fixtures) decode through core's
 *     `Wire.decode[LoadManifest]`, re-encode to the same value, and carry the columns storage
 *     relies on.
 */
class StorageSerializationSpec extends AnyFunSuite {

  // ------------------------------------------------------------------ S3 object metadata

  test("R-SER-S3: object metadata encode/decode round-trips, with and without policy version") {
    Vector(objectProvenance(), objectProvenance().copy(policyVersion = None)).foreach { p =>
      val m = StoredMetadata(Sha256.contentHash("body"), 4L, p)
      val encoded = ObjectMetadata.encode(m)
      assert(ObjectMetadata.decode(encoded) == Right(m))
      assert(encoded.contains(ObjectMetadata.PolicyVersion) == p.policyVersion.isDefined)
      assert(ObjectMetadata.check(encoded, Settings.s3.maxMetadataBytes).isEmpty)
      assert(encoded.keys.forall(k => k == k.toLowerCase && k.startsWith("sc-")), encoded.keys)
    }
  }

  test("R-SER-S3: metadata read back with mixed-case keys (as an SDK may surface them) decodes") {
    val m = StoredMetadata(Sha256.contentHash("x"), 1L, objectProvenance())
    val shouty = ObjectMetadata.encode(m).map { case (k, v) => k.toUpperCase -> v }
    assert(ObjectMetadata.decode(shouty) == Right(m))
  }

  test("R-SER-S3: the staging manifest written by the loader decodes and lists real objects") {
    val run = SyntheticRun.build()
    val store = new FakeObjectStore
    val ledger = new FakeLedger
    val loader = new scholarchain.storage.loaders.S3StagingLoader(
      store,
      Buckets,
      Settings,
      ledger,
      retrier()
    )
    val report = loader.stage(run.directory())
    assert(report.status.wire == "COMPLETE", report)
    val (loc, stored) = store.objects
      .find(_._1.key.endsWith("/" + S3StagingManifest.FileName))
      .getOrElse(fail("no staging manifest stored"))
    assert(loc.key.contains("/reports/" + S3StagingManifest.Product + "/"))
    val manifest = upickle.default.read[S3StagingManifest](text(stored.body))
    assert(upickle.default.read[S3StagingManifest](upickle.default.write(manifest)) == manifest)
    assert(manifest.schemaVersion == S3StagingManifest.SchemaVersion)
    assert(manifest.runId == RunIdValue && manifest.snapshot == Snapshot)
    assert(manifest.objects.map(_.key) == manifest.objects.map(_.key).sorted)
    assert(manifest.provenance == run.runManifest.provenance)
    // Every listed object exists with exactly the listed length and hash.
    manifest.objects.foreach { o =>
      val body = store.objects
        .collectFirst { case (l, s) if l.key == o.key => s.body }
        .getOrElse(fail(s"listed object ${o.key} not stored"))
      assert(body.length.toLong == o.bytes && sha(body) == o.sha256, o)
    }
    // Every table file of the S3 load manifest is listed once.
    val files = run.s3.objects.flatMap(_.table.files.map(_.path))
    assert(files.forall(f => manifest.objects.count(_.sourceRef == f) == 1))
    assert(manifest.objects.forall(o => o.zone == "graph" && o.key.contains("/graph/")))
  }

  // ------------------------------------------------------------------ DynamoDB items

  test("R-SER-DDB: EntityLinkCache item round-trips to the same MatchDecision") {
    val d = decision()
    val item = EntityLinkCacheTable.itemOf(d).fold(e => fail(e.toString), identity)
    assert(EntityLinkCacheTable.decisionOf(item) == Right(d))
    val dy = dynamo()
    val out = dy.links.put(d, _ => ())
    assert(out.isInstanceOf[ItemWriteOutcome.Created], out)
    assert(dy.links.get(d.sourceId, d.policyVersion, d.runId, d.targetId) == Right(Some(d)))
    // The stored item is keyed by source and <policy>#<run>#<target>.
    val stored = dy.store.items(dy.names.entityLinkCache).head
    assert(stored.string("sourceId").contains(d.sourceId))
    assert(stored.string("linkKey").contains(s"er-v1#$RunIdValue#${d.targetId}"))
  }

  test("R-SER-DDB: an EntityLinkCache item whose record disagrees with its key does not decode") {
    val d = decision()
    val item = EntityLinkCacheTable.itemOf(d).fold(e => fail(e.toString), identity)
    val moved = item ++ Map("sourceId" -> AttributeValue.S(mention("conf/adv/OTHER", 1)))
    assert(EntityLinkCacheTable.decisionOf(moved).isLeft)
  }

  test("R-SER-DDB: QuerySession item round-trips (plan, provenance, times, version)") {
    val dy = dynamo()
    val p = plan()
    val out = dy.sessions.create("session-1", p, provenance(), _ => ())
    assert(out.isInstanceOf[ItemWriteOutcome.Created], out)
    val rec = dy.sessions.get("session-1", p.queryId).fold(e => fail(e.describe), identity).get
    assert(rec.plan == p && rec.sessionId == "session-1" && rec.version == 1L)
    assert(rec.provenance == ItemProvenance.fromCore(provenance()))
    assert(rec.expiresAt == FixedInstant.getEpochSecond + Settings.dynamodb.querySessionTtlSeconds)
    assert(rec.evidenceBundleId.isEmpty && rec.answerSha256.isEmpty)
  }

  test("R-SER-DDB: EvidenceBundle item round-trips, with and then without the answer") {
    val dy = dynamo()
    val b = bundle()
    assert(dy.bundles.put(b, _ => ()).isInstanceOf[ItemWriteOutcome.Created])
    assert(dy.bundles.get(b.queryId, b.bundleId) == Right(Some(StoredEvidence(b, None))))
    val a = answer(b)
    assert(dy.bundles.attachAnswer(a, _ => ()).isInstanceOf[ItemWriteOutcome.Updated])
    assert(dy.bundles.get(b.queryId, b.bundleId) == Right(Some(StoredEvidence(b, Some(a)))))
  }

  test("R-SER-DDB: a stored answer that does not hash to answerSha256 is refused on read") {
    val dy = dynamo()
    val b = bundle()
    dy.bundles.put(b, _ => ())
    dy.bundles.attachAnswer(answer(b), _ => ())
    // The bundle is selected by key: the table also holds evidence pointer items (Phase 10).
    val item = storedBundleItem(dy, b)
    assert(item.string(EvidenceBundleTable.AnswerSha256).isDefined, "answer was not attached")
    dy.store.plant(
      dy.names.evidenceBundle,
      item ++ Map("answer" -> AttributeValue.S(Wire.encode(answer(b, "A tampered answer."))))
    )
    // The tamper landed on the real bundle item, and the read refuses it.
    assert(storedBundleItem(dy, b).string("answer") != item.string("answer"))
    assert(dy.bundles.get(b.queryId, b.bundleId).isLeft)
  }

  test("R-SER-DDB: evidence pointer items are never returned by EvidenceBundle get or list") {
    val dy = dynamo()
    val b = bundle(items = Vector(evidenceItem(r(0)), evidenceItem(r(1))))
    assert(dy.bundles.put(b, _ => ()).isInstanceOf[ItemWriteOutcome.Created])
    val pointers = dy.store
      .items(dy.names.evidenceBundle)
      .filter(_.string("queryId").exists(EvidenceBundleTable.isPointerPartition))
    assert(pointers.size == b.items.size, pointers)
    assert(dy.bundles.list(b.queryId) == Right((Vector(StoredEvidence(b, None)), false)))
    b.items.foreach { e =>
      val pk = EvidenceBundleTable.pointerPartition(e.evidenceId)
      assert(dy.bundles.get(pk, b.bundleId) == Right(None), pk)
      assert(dy.bundles.list(pk) == Right((Vector.empty, false)), pk)
    }
  }

  test("R-SER-DDB: ArtifactRegistry item round-trips to the same ArtifactEntry") {
    val t = exportTable(
      "metrics",
      Vector("metrics/window=2001-2002/p0.parquet" -> utf8("abc")),
      Map(Window -> 3L)
    )
    val e = artifact(t)
    val item = ArtifactRegistryTable.itemOf(e).fold(x => fail(x.toString), identity)
    assert(ArtifactRegistryTable.entryOf(item) == Right(e))
    val dy = dynamo()
    assert(dy.artifacts.register(e, _ => ()).isInstanceOf[ItemWriteOutcome.Created])
    assert(dy.artifacts.get(RunIdValue, LoadTarget.DynamoDb, "metrics") == Right(Some(e)))
    assert(dy.artifacts.list(RunIdValue, Some(LoadTarget.Neptune)) == Right((Vector.empty, false)))
  }

  test("R-SER-DDB: all six RunLedger event types round-trip through the RunLedger table") {
    val dy = dynamo()
    val ledger = dy.ledger()
    val events = Vector[LoadEvent](
      LoadEvent
        .ManifestRefused("", "s3", "map-run/_reports/x.json", Vector("a: bad", "b: \"quoted\"")),
      LoadEvent.Stored(RunIdValue, "s3", "adv/test/graph/x", Sha256.contentHash("a"), 12L),
      LoadEvent.Unchanged(RunIdValue, "s3", "adv/test/graph/y", Sha256.contentHash("b"), 0L),
      LoadEvent
        .Rejected(RunIdValue, "neptune", "edges#1", RejectReason.EvidenceUnresolved, "no support"),
      LoadEvent
        .Retried(RunIdValue, "dynamodb", "t/k", "PutItem", 2, 20L, "Transient(PutItem): slow"),
      LoadEvent.Finished(RunIdValue, "s3", "map-run", 1, 1, 1, complete = false)
    )
    events.foreach(e => assert(ledger.record(e) == Right(())))
    assert(ledger.flush() == Right(()) && ledger.pending == 0)
    val items = dy.store.items(dy.names.runLedger)
    assert(items.size == events.size)
    val decoded = items
      .sortBy(i => i.long("sequence").getOrElse(-1L))
      .map(i => RunLedgerTable.eventOf(i).fold(e => fail(e), identity))
    assert(decoded == events)
    // A refused manifest without a run ID is filed under the unknown-run partition.
    assert(items.exists(_.string("runId").contains(RunLedgerTable.UnknownRun)))
    assert(items.forall(i => !i.attributes.contains(Attr.ExpiresAt)), "RunLedger has no TTL")
  }

  test("R-SER-DDB: a long ledger detail is cut with a marker naming its full length and hash") {
    val long = "x" * 10000
    val cut = RunLedgerTable.capped(long, 500)
    assert(cut.length <= 500)
    assert(cut.contains("10000") && cut.contains(Sha256.contentHash(long)))
    assert(RunLedgerTable.capped("short", 500) == "short")
  }

  // ------------------------------------------------------------------ Neptune CSV

  private val trickyNode = NodeRecord(
    SyntheticRun.W1,
    NodeType.Work,
    Map(
      "name" -> PropertyValue.Text("Say \"hi\", then, \"\"bye\"\"  "),
      "alias" -> PropertyValue.Text("42"),
      "flagText" -> PropertyValue.Text("true"),
      "utf" -> PropertyValue.Text("Ünïcødé 研究 ☃"),
      "empty" -> PropertyValue.Text(""),
      "year" -> PropertyValue.Int32(2001),
      "big" -> PropertyValue.Int64(Long.MaxValue),
      "score" -> PropertyValue.Float64(-0.125),
      "open" -> PropertyValue.Bool(false)
    )
  )

  test("R-SER-CSV: node rows round-trip with quoting, non-ASCII, and every property type") {
    val files = NeptuneCsv.nodeFiles(Vector(trickyNode), 10)
    assert(files.size == 1)
    val (name, file) = files.head
    assert(name.startsWith("WORK.h") && name.endsWith(".part-00000.csv"), name)
    assert(NeptuneCsv.parseNodes(file.body) == Right(Vector(trickyNode)))
    val lines = text(file.body).split("\n").toVector
    assert(
      lines.head == ":ID,:LABEL,alias:String,big:Long,empty:String,flagText:String,name:String," +
        "open:Bool,score:Double,utf:String,year:Int"
    )
    // Strings are quoted (even number- and boolean-looking ones); numbers and booleans are bare.
    assert(lines(1).contains(",\"42\","), lines(1))
    assert(lines(1).contains(",\"true\","), lines(1))
    assert(lines(1).contains(s",${Long.MaxValue},"), lines(1))
    assert(lines(1).contains(",false,"), lines(1))
    assert(lines(1).contains("\"Say \"\"hi\"\", then, \"\"\"\"bye\"\"\"\"  \""), lines(1))
    assert(text(file.body).endsWith("\n"))
  }

  test("R-SER-CSV: edge rows round-trip and keep the recomputable edge ID") {
    val a = r(0)
    val b = r(1)
    val props = Map[String, PropertyValue](
      GraphRecords.PolicyVersion -> PropertyValue.Text(CoauthorPolicy),
      GraphRecords.SourceEvidence -> PropertyValue.Text(coauthorEdgeId(a, b)),
      "jointPublicationCount" -> PropertyValue.Int64(2L),
      "window" -> PropertyValue.Text(Window)
    )
    val id = GraphEdgeId
      .of(EdgeType.CoauthoredWith, a, b, CoauthorPolicy, coauthorEdgeId(a, b))
      .fold(fail(_), identity)
    val e = EdgeRecord(id, EdgeType.CoauthoredWith, a, b, props)
    val (_, file) = NeptuneCsv.edgeFiles(Vector(e), 10).head
    val parsed = NeptuneCsv.parseEdges(file.body).fold(fail(_), identity)
    assert(parsed == Vector(e))
    assert(parsed.forall(GraphRecords.edgeIdProblem(_).isEmpty))
    assert(text(file.body).startsWith(":ID,:START_ID,:END_ID,:TYPE,"))
  }

  test("R-SER-CSV: the same records in any order give identical bytes, split at the row bound") {
    val nodes = (0 until 5)
      .map(i => NodeRecord(r(i), NodeType.Researcher, Map("name" -> PropertyValue.Text(s"R$i"))))
      .toVector
    val a = NeptuneCsv.nodeFiles(nodes, 2)
    val b = NeptuneCsv.nodeFiles(nodes.reverse, 2)
    assert(a.map(_._1) == b.map(_._1))
    assert(a.map(_._2.body.toVector) == b.map(_._2.body.toVector))
    assert(a.size == 3, a.map(_._1))
    assert(
      a.flatMap(f => NeptuneCsv.parseNodes(f._2.body).toOption.get).map(_.id) == nodes
        .map(_.id)
        .sorted
    )
  }

  test("R-SER-CSV: records with different property sets never share a file") {
    val n1 = NodeRecord(r(0), NodeType.Researcher, Map("name" -> PropertyValue.Text("A")))
    val n2 = NodeRecord(
      r(1),
      NodeType.Researcher,
      Map("name" -> PropertyValue.Text("B"), "degree" -> PropertyValue.Int64(3L))
    )
    val files = NeptuneCsv.nodeFiles(Vector(n1, n2), 10)
    assert(files.size == 2)
    files.foreach { case (_, f) =>
      val rows = text(f.body).split("\n").toVector.tail
      assert(rows.forall(_.split(",", -1).length == f.header.size))
    }
  }

  test("R-SER-CSV: the parser refuses malformed files instead of guessing") {
    val good = text(NeptuneCsv.nodeFiles(Vector(trickyNode), 10).head._2.body)
    val bad = Vector(
      "header without newline" -> ":ID,:LABEL",
      "quoted header" -> "\":ID\",:LABEL\n",
      "unquoted String cell" -> ":ID,:LABEL,name:String\n\"a\",\"WORK\",bare\n",
      "quoted Int cell" -> ":ID,:LABEL,year:Int\n\"a\",\"WORK\",\"2001\"\n",
      "non-integer Int" -> ":ID,:LABEL,year:Int\n\"a\",\"WORK\",20.5\n",
      "non-finite Double" -> ":ID,:LABEL,s:Double\n\"a\",\"WORK\",NaN\n",
      "bad Bool" -> ":ID,:LABEL,b:Bool\n\"a\",\"WORK\",TRUE\n",
      "unknown label" -> ":ID,:LABEL\n\"a\",\"PERSON\"\n",
      "unknown type token" -> ":ID,:LABEL,x:Date\n\"a\",\"WORK\",1\n",
      "short row" -> ":ID,:LABEL,year:Int\n\"a\",\"WORK\"\n",
      "unterminated quote" -> ":ID,:LABEL\n\"a,\"WORK\n",
      "missing trailing newline" -> good.dropRight(1),
      "wrong system columns" -> ":LABEL,:ID\n\"WORK\",\"a\"\n"
    )
    bad.foreach { case (label, body) =>
      assert(NeptuneCsv.parseNodes(utf8(body)).isLeft, label)
    }
  }

  test("R-SER-CSV: control characters, bad names, and non-finite numbers are refused before CSV") {
    val max = Settings.neptune.maxPropertyValueBytes
    assert(NeptuneCsv.valueProblem("name", PropertyValue.Text("line1\nline2"), max).isDefined)
    assert(NeptuneCsv.valueProblem("name", PropertyValue.Text("cr\rhere"), max).isDefined)
    assert(NeptuneCsv.valueProblem("name", PropertyValue.Text("tab\there"), max).isDefined)
    assert(NeptuneCsv.valueProblem("bad:name", PropertyValue.Text("x"), max).isDefined)
    assert(NeptuneCsv.valueProblem("1name", PropertyValue.Text("x"), max).isDefined)
    assert(NeptuneCsv.valueProblem("s", PropertyValue.Float64(Double.NaN), max).isDefined)
    assert(
      NeptuneCsv.valueProblem("s", PropertyValue.Float64(Double.PositiveInfinity), max).isDefined
    )
    assert(NeptuneCsv.valueProblem("name", PropertyValue.Text("é" * (max / 2 + 1)), max).isDefined)
    assert(NeptuneCsv.valueProblem("name", PropertyValue.Text("ok, \"fine\""), max).isEmpty)
  }

  test("R-SER-CSV: Spark column types map to Neptune types; nested types have no mapping") {
    assert(PropertyType.ofSparkType("string").contains(PropertyType.Text))
    assert(PropertyType.ofSparkType("int").contains(PropertyType.Int32))
    assert(PropertyType.ofSparkType("bigint").contains(PropertyType.Int64))
    assert(PropertyType.ofSparkType("double").contains(PropertyType.Float64))
    assert(PropertyType.ofSparkType("boolean").contains(PropertyType.Bool))
    Vector("struct<a:int>", "array<string>", "map<string,int>", "date", "decimal(10,2)").foreach {
      t => assert(PropertyType.ofSparkType(t).isEmpty, t)
    }
  }

  // ------------------------------------------------------------------ Vector metadata

  private def vectorMetadata(chunk: Option[String], lists: Boolean): VectorMetadata =
    VectorMetadata(
      "RESEARCHER_PROFILE",
      r(0),
      TW,
      if (lists) Vector(r(0), r(1)) else Vector.empty,
      if (lists) Vector("community-7") else Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector("DBLP", "ORCID"),
      "adv/test/semantic-context/researcher-profile-v1/x.txt",
      Sha256.contentHash("profile text"),
      "embed-v1",
      RunIdValue,
      Snapshot,
      "summary-r0",
      "semantic-summary-v1",
      chunk
    )

  test("R-SER-VEC: vector metadata round-trips with and without optional keys") {
    val chunk = ChunkId
      .of(r(0), "semantic-summary-v1", "RESEARCHER_PROFILE", 1, Sha256.contentHash("profile text"))
      .toOption
    assert(chunk.isDefined, "core ChunkId.of signature changed")
    Vector(
      vectorMetadata(None, lists = false),
      vectorMetadata(chunk, lists = true)
    ).foreach { m =>
      val encoded = VectorMetadataSchema.encode(m)
      assert(VectorMetadataSchema.decode(encoded, Settings.s3vectors) == Right(m))
      assert(encoded.keySet.subsetOf(VectorMetadataSchema.AllKeys))
      assert(encoded.contains(VectorMetadataSchema.ChunkId) == m.chunkId.isDefined)
      assert(encoded.contains(VectorMetadataSchema.ResearcherIds) == m.researcherIds.nonEmpty)
      assert(encoded(VectorMetadataSchema.WindowStart) == MetadataValue.Num(2001L))
    }
  }

  // ------------------------------------------------------------------ Core load manifests

  private lazy val fixtureDir: Path = {
    var p = Paths.get(System.getProperty("user.dir")).toAbsolutePath
    while (p != null && !Files.isRegularFile(p.resolve("build.sbt"))) p = p.getParent
    assert(p != null, "build.sbt not found above the working directory")
    p.resolve("modules/core/src/test/resources/spark-manifests")
  }

  private def fixture(name: String): String =
    new String(Files.readAllBytes(fixtureDir.resolve(name)), "UTF-8")

  test("R-SER-LM: every core load-manifest fixture decodes to its target and round-trips") {
    Vector(
      "s3.json" -> LoadTarget.S3,
      "dynamodb.json" -> LoadTarget.DynamoDb,
      "neptune.json" -> LoadTarget.Neptune,
      "s3-vectors.json" -> LoadTarget.S3Vectors
    ).foreach { case (file, target) =>
      val m = Wire.decode[LoadManifest](fixture(file)).fold(e => fail(s"$file: $e"), identity)
      assert(m.target == target, file)
      val again =
        Wire.decode[LoadManifest](upickle.default.write(m)).fold(e => fail(e.toString), identity)
      assert(again == m, file)
      val js = ujson.read(upickle.default.write(m)).obj.keys.toVector
      assert(js.take(2) == Vector("schemaVersion", "target"), js)
    }
  }

  test("R-SER-LM: the Spark S3 manifest carries the coauthor support table storage resolves") {
    val s3 = Wire.decode[LoadManifest](fixture("s3.json")).toOption.get.asInstanceOf[S3LoadManifest]
    val support = s3.objects
      .map(_.table)
      .find(_.table == Settings.neptune.coauthorSupportTable)
      .getOrElse(fail("support table missing from the Spark S3 manifest"))
    val names = support.columnNames
    assert(
      names.contains(GraphValidator.SupportEdgeColumn) && names.contains(
        GraphValidator.SupportWorkColumn
      )
    )
  }

  test("R-SER-LM: Spark's COAUTHORED_WITH mapping names every column the graph validator needs") {
    val n = Wire
      .decode[LoadManifest](fixture("neptune.json"))
      .toOption
      .get
      .asInstanceOf[NeptuneLoadManifest]
    val co =
      n.edges.find(_.edgeType == EdgeType.CoauthoredWith).getOrElse(fail("no coauthor mapping"))
    assert(co.policyVersionColumn.isDefined)
    val props = co.propertyColumns.getOrElse(Vector.empty)
    EdgeType.CoauthoredWithRequiredProperties.foreach(p => assert(props.contains(p), p))
    val types = co.table.columns.map(c => c.name -> c.columnType).toMap
    // The evidence check reads the years as Int32 and the count as Int32 or Int64.
    assert(types.get("firstCollaborationYear").contains("int"), types)
    assert(types.get("lastCollaborationYear").contains("int"), types)
    assert(Set("int", "bigint").contains(types.getOrElse("jointPublicationCount", "?")), types)
  }

  test("R-SER-LM: Spark's vector mapping exposes the configured identity columns") {
    val v = Wire
      .decode[LoadManifest](fixture("s3-vectors.json"))
      .toOption
      .get
      .asInstanceOf[S3VectorsLoadManifest]
    val cols = Settings.s3vectors.columns
    v.vectors.foreach { m =>
      Vector(cols.documentType, cols.subjectId, cols.sourceVersion).foreach(c =>
        assert(m.metadataColumns.contains(c) || m.vectorKeyColumn == c, s"${m.table.table}: $c")
      )
    }
  }

  test("R-SER-LM: a manifest whose mapping carries another kind's field fails decoding") {
    val js = ujson.read(fixture("dynamodb.json"))
    js("items")(0)("vectorKeyColumn") = "summaryId"
    assert(Wire.decode[LoadManifest](ujson.write(js)).isLeft)
    val js2 = ujson.read(fixture("dynamodb.json"))
    js2("target") = "s3"
    assert(Wire.decode[LoadManifest](ujson.write(js2)).isLeft)
  }
}
