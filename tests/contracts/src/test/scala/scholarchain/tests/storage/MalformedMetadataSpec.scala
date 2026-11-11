package scholarchain.tests.storage

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.storage.loaders.StagingStatus
import scholarchain.storage.objects.{ObjectMetadata, StoredMetadata, WriteOutcome}
import scholarchain.storage.ports.*
import scholarchain.storage.vectors.*
import scholarchain.tests.storage.StorageKit.*

/**
 * Category 3, missing and malformed metadata (Phase 7 "Required tests": missing and malformed
 * metadata; Gate: "Long text is not stuffed into vector metadata").
 *
 * Requirements covered:
 *   - R-META-VEC: vector metadata with an unknown key, a wrong type, a missing required key, an
 *     oversized list or value, a control character, a malformed ID, or an unsupported schema is
 *     refused; over-budget metadata is refused, never truncated.
 *   - R-META-TEXT: long text never enters vector metadata. Text above `max-text-bytes` is refused;
 *     accepted text goes to the semantic-context zone and the vector carries only its key and hash;
 *     a query result carrying text in metadata is refused.
 *   - R-META-S3: an object whose provenance is missing, non-ASCII, or oversized is refused before
 *     any store call; an existing object without ScholarChain metadata is a KEY_CONFLICT and is not
 *     overwritten.
 *   - R-META-LM: a missing, malformed, mismatched, or wrong-target load manifest is refused before
 *     any store call by each of the four loaders, and the refusal is in the ledger.
 */
class MalformedMetadataSpec extends AnyFunSuite {

  private def good: Map[String, MetadataValue] = VectorMetadataSchema.encode(
    VectorMetadata(
      "RESEARCHER_PROFILE",
      r(0),
      TW,
      Vector(r(0)),
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector("DBLP"),
      "adv/test/semantic-context/researcher-profile-v1/x.txt",
      Sha256.contentHash("t"),
      "embed-v1",
      RunIdValue,
      Snapshot,
      "summary-r0",
      "semantic-summary-v1",
      None
    )
  )

  private def decodeErrors(m: Map[String, MetadataValue]): Vector[String] =
    VectorMetadataSchema.decode(m, Settings.s3vectors).left.getOrElse(Vector.empty)

  // ------------------------------------------------------------------ vector metadata

  test("R-META-VEC: the baseline metadata decodes (so each mutation below is the cause)") {
    assert(decodeErrors(good).isEmpty)
  }

  test("R-META-VEC: an unknown key is refused, including a key that would carry text") {
    Vector("text", "abstract", "profile", "DocType").foreach { k =>
      val errs = decodeErrors(good + (k -> MetadataValue.Str("x")))
      assert(errs.exists(_.startsWith(s"$k: unknown key")), (k, errs))
    }
  }

  test("R-META-VEC: a wrong value type is refused for every typed key") {
    val cases = Vector(
      VectorMetadataSchema.WindowStart -> MetadataValue.Str("2001"),
      VectorMetadataSchema.WindowEnd -> MetadataValue.Bool(true),
      VectorMetadataSchema.DocType -> MetadataValue.StrList(Vector("RESEARCHER_PROFILE")),
      VectorMetadataSchema.Sources -> MetadataValue.Str("DBLP"),
      VectorMetadataSchema.TextSha256 -> MetadataValue.Num(1L),
      VectorMetadataSchema.ResearcherIds -> MetadataValue.Str(r(0))
    )
    cases.foreach { case (k, v) =>
      val errs = decodeErrors(good + (k -> v))
      assert(errs.exists(e => e.startsWith(s"$k: expected")), (k, errs))
    }
  }

  test("R-META-VEC: every required key, when missing, is named in the refusal") {
    val required = Vector(
      "docType",
      "subjectId",
      "windowStart",
      "windowEnd",
      "sources",
      "schema",
      "textKey",
      "textSha256",
      "modelVersion",
      "runId",
      "snapshot",
      "sourceKey",
      "sourceVersion"
    )
    required.foreach { k =>
      val errs = decodeErrors(good - k)
      assert(errs.contains(s"$k: missing"), (k, errs))
    }
    // Optional keys may be absent.
    assert(decodeErrors(good - VectorMetadataSchema.ResearcherIds).isEmpty)
  }

  test("R-META-VEC: malformed values are refused (IDs, hash, run ID, window, schema, lists)") {
    val max = Settings.s3vectors.maxListValues
    val bad = Vector(
      "researcherIds" -> MetadataValue.StrList(Vector("R1")),
      "researcherIds" -> MetadataValue.StrList(Vector(r(0), r(0))),
      "researcherIds" -> MetadataValue.StrList(Vector.empty),
      "sources" -> MetadataValue.StrList(Vector("WIKIPEDIA")),
      "sources" -> MetadataValue.StrList(
        (0 to max).map(_ => "DBLP").toVector.zipWithIndex.map(_._2.toString)
      ),
      "topicIds" -> MetadataValue.StrList(Vector(r(0))),
      "textSha256" -> MetadataValue.Str("md5:abc"),
      "runId" -> MetadataValue.Str("run:v2:abc"),
      "schema" -> MetadataValue.Str("vector-metadata-v0"),
      "docType" -> MetadataValue.Str("researcher_profile"),
      "subjectId" -> MetadataValue.Str("   "),
      "subjectId" -> MetadataValue.Str("line\nbreak"),
      "chunkId" -> MetadataValue.Str("chunk:v1:nothex"),
      "windowStart" -> MetadataValue.Num(2003L)
    )
    bad.foreach { case (k, v) =>
      assert(decodeErrors(good + (k -> v)).nonEmpty, s"$k = $v accepted")
    }
  }

  test("R-META-VEC: a value above max-value-bytes is refused, not truncated") {
    val max = Settings.s3vectors.maxValueBytes
    val errs = decodeErrors(good + ("sourceKey" -> MetadataValue.Str("k" * (max + 1))))
    assert(errs.exists(_.contains("max-value-bytes")), errs)
    // Multi-byte text counts in UTF-8 bytes, not characters.
    val wide = "研" * (max / 3 + 1)
    assert(wide.length < max)
    assert(decodeErrors(good + ("sourceKey" -> MetadataValue.Str(wide))).nonEmpty)
  }

  test("R-META-VEC: metadata over the total or filterable budget is reported as a problem") {
    val nf = VectorMetadataSchema.NonFilterableKeys
    assert(VectorMetadataSchema.budgetProblems(good, nf, Settings.s3vectors).isEmpty)
    val filterHeavy = good + ("researcherIds" -> MetadataValue.StrList(
      (0 until 4).toVector.map(i => r(i))
    )) + ("communityIds" -> MetadataValue.StrList((0 until 4).toVector.map(i => "c" * 200 + i)))
    val problems = VectorMetadataSchema.budgetProblems(filterHeavy, nf, Settings.s3vectors)
    assert(problems.exists(_.contains("max-filterable-metadata-bytes")), problems)
    val tooMany = (0 until 60).map(i => s"k$i" -> (MetadataValue.Num(1L): MetadataValue)).toMap
    assert(
      VectorMetadataSchema
        .budgetProblems(tooMany, nf, Settings.s3vectors)
        .exists(_.contains("max-metadata-keys"))
    )
  }

  // ------------------------------------------------------------------ long text

  private def doc(text: String, sourceKey: String = "summary-r0", subject: String = r(0)) =
    VectorDocument(
      "researcher-profile-v1",
      "RESEARCHER_PROFILE",
      subject,
      TW,
      sourceKey,
      "semantic-summary-v1",
      "semantic-summaries/window=2001-2002",
      None,
      text,
      "render-v1",
      new FakeContentProvider().embed(text),
      "embed-v1",
      FilterAttributes(Vector(subject), Vector.empty, Vector.empty, Vector.empty, Vector("DBLP"))
    )

  private val ctx = VectorLoadContext(RunIdValue, Snapshot, "adv", SourceType.ScholarChain, None)

  test("R-META-TEXT: text above max-text-bytes is refused TOO_LARGE and nothing is written") {
    val h = new LoaderHarness(SyntheticRun.build())
    val big = "word " * (Settings.s3vectors.maxTextBytes / 5 + 1)
    val out = h.vectorWriter.write(ctx, Vector(doc(big)))
    assert(out.rejected.map(_.reason) == Vector(RejectReason.TooLarge), out.outcomes)
    assert(h.vectors.count("put") == 0 && h.objects.objects.isEmpty)
    assert(h.ledger.rejected.map(_.reason) == Vector(RejectReason.TooLarge))
  }

  test("R-META-TEXT: accepted long text lives in S3; the vector holds only its key and hash") {
    val h = new LoaderHarness(SyntheticRun.build())
    val long = ("Researcher profile paragraph. " * 60).take(Settings.s3vectors.maxTextBytes - 10)
    assert(long.length > Settings.s3vectors.maxValueBytes * 4)
    val out = h.vectorWriter.write(ctx, Vector(doc(long)))
    assert(out.stored == 1, out.outcomes)
    val v = h.vectors.allStored.head
    val strings = v.metadata.values.toVector.flatMap {
      case MetadataValue.Str(s)      => Vector(s)
      case MetadataValue.StrList(vs) => vs
      case _                         => Vector.empty
    }
    assert(strings.forall(_.length <= Settings.s3vectors.maxValueBytes))
    assert(!strings.exists(s => s.contains("Researcher profile paragraph")))
    val textKey = v.metadata(VectorMetadataSchema.TextKey).asInstanceOf[MetadataValue.Str].value
    val textSha = v.metadata(VectorMetadataSchema.TextSha256).asInstanceOf[MetadataValue.Str].value
    val obj = h.objects.objects.collectFirst { case (l, s) if l.key == textKey => (l, s.body) }
    val (loc, body) = obj.getOrElse(fail(s"text object $textKey not stored"))
    assert(loc.bucket == Buckets.curated && loc.key.contains("/semantic-context/"))
    assert(text(body) == long && sha(body) == textSha)
  }

  test("R-META-TEXT: a subject ID too long for metadata is refused before any write") {
    val h = new LoaderHarness(SyntheticRun.build())
    val out = h.vectorWriter.write(ctx, Vector(doc("short", subject = "s" * 300)))
    assert(out.rejected.map(_.reason) == Vector(RejectReason.InvalidMetadata), out.outcomes)
    assert(h.vectors.count("put") == 0 && h.objects.objects.isEmpty)
  }

  test("R-META-TEXT: a query result that carries text in its metadata is refused as a whole") {
    val store = new FakeVectorStore(Settings.s3vectors.indexes.map(_.spec))
    val q = new BoundedVectorQuery(store, Settings.s3vectors, Buckets.curated)
    store.searchResult = Vector(
      RawVectorHit("k1", Some(0.1), good),
      RawVectorHit("k2", Some(0.2), good + ("text" -> MetadataValue.Str("the whole profile ...")))
    )
    val res = q.query("researcher-profile-v1", Vector(0.1f, 0.2f, 0.3f), 2, None)
    assert(res.left.exists(_.isInstanceOf[VectorQueryError.MalformedResult]), res)
    store.searchResult = Vector(RawVectorHit("k1", Some(0.1), good))
    val ok = q.query("researcher-profile-v1", Vector(0.1f, 0.2f, 0.3f), 2, None)
    assert(
      ok.map(_.map(_.text.key)) == Right(
        Vector(good("textKey").asInstanceOf[MetadataValue.Str].value)
      )
    )
  }

  // ------------------------------------------------------------------ S3 object provenance

  private type ObjectProvenanceMut =
    scholarchain.storage.objects.ObjectProvenance => scholarchain.storage.objects.ObjectProvenance

  private val loc = ObjectLocation(Buckets.curated, "adv/test/graph/x/part-0.parquet")

  test("R-META-S3: missing or empty provenance fields are refused before any store call") {
    val mutations = Vector[ObjectProvenanceMut](
      p => p.copy(sourceRecordId = ""),
      p => p.copy(sourceRef = ""),
      p => p.copy(snapshot = ""),
      p => p.copy(runId = ""),
      p => p.copy(runId = "run-1"),
      p => p.copy(producer = ""),
      p => p.copy(schemaVersion = ""),
      p => p.copy(policyVersion = Some(""))
    )
    mutations.zipWithIndex.foreach { case (m, i) =>
      val store = new FakeObjectStore
      val out = objectWriter(store).write(
        loc,
        ObjectSource.bytes(utf8("body")),
        None,
        None,
        m(objectProvenance()),
        _ => ()
      )
      assert(
        out match {
          case WriteOutcome.Rejected(_, RejectReason.InvalidMetadata, _) => true; case _ => false
        },
        (i, out)
      )
      assert(store.calls.isEmpty, s"case $i called the store: ${store.calls}")
    }
  }

  test("R-META-S3: non-ASCII or oversized provenance is refused, not rewritten") {
    Vector(
      objectProvenance().copy(snapshot = "snäpshot"),
      objectProvenance().copy(sourceRecordId = "id\twith-tab"),
      objectProvenance().copy(sourceRecordId = "x" * (Settings.s3.maxMetadataBytes + 1))
    ).foreach { p =>
      val store = new FakeObjectStore
      val out =
        objectWriter(store).write(loc, ObjectSource.bytes(utf8("b")), None, None, p, _ => ())
      assert(out.isInstanceOf[WriteOutcome.Rejected], out)
      assert(store.objects.isEmpty && store.count("putIfAbsent") == 0)
    }
  }

  test("R-META-S3: decode names every missing metadata key") {
    val full =
      ObjectMetadata.encode(StoredMetadata(Sha256.contentHash("b"), 1L, objectProvenance()))
    (full.keySet - ObjectMetadata.PolicyVersion).foreach { k =>
      val errs = ObjectMetadata.decode(full - k).left.getOrElse(Vector.empty)
      assert(errs.contains(s"$k: missing"), (k, errs))
    }
    assert(ObjectMetadata.decode(full + (ObjectMetadata.Layout -> "s3-layout-v9")).isLeft)
    assert(ObjectMetadata.decode(full + (ObjectMetadata.ContentLength -> "-1")).isLeft)
    assert(ObjectMetadata.decode(full + (ObjectMetadata.SourceDataset -> "WIKI")).isLeft)
  }

  test("R-META-S3: an existing object without ScholarChain metadata is a conflict, kept as is") {
    val store = new FakeObjectStore
    store.plant(loc, utf8("foreign"), Map("owner" -> "someone-else"))
    val out = objectWriter(store).write(
      loc,
      ObjectSource.bytes(utf8("ours")),
      None,
      None,
      objectProvenance(),
      _ => ()
    )
    assert(
      out match {
        case WriteOutcome.Rejected(_, RejectReason.KeyConflict, _) => true; case _ => false
      },
      out
    )
    assert(store.body(loc).map(text).contains("foreign"))
    assert(store.count("putIfAbsent") == 0)
  }

  test("R-META-S3: an existing object with different content is a conflict, never overwritten") {
    val store = new FakeObjectStore
    val w = objectWriter(store)
    assert(
      w.write(loc, ObjectSource.bytes(utf8("v1")), None, None, objectProvenance(), _ => ())
        .isInstanceOf[WriteOutcome.Stored]
    )
    val out = w.write(loc, ObjectSource.bytes(utf8("v2")), None, None, objectProvenance(), _ => ())
    assert(
      out match {
        case WriteOutcome.Rejected(_, RejectReason.KeyConflict, _) => true; case _ => false
      },
      out
    )
    assert(store.body(loc).map(text).contains("v1"))
  }

  test("R-META-S3: a declared hash or length that disagrees with the content is refused") {
    val store = new FakeObjectStore
    val w = objectWriter(store)
    val b = utf8("payload")
    val h = w.write(
      loc,
      ObjectSource.bytes(b),
      Some(Sha256.contentHash("other")),
      None,
      objectProvenance(),
      _ => ()
    )
    assert(
      h match {
        case WriteOutcome.Rejected(_, RejectReason.HashMismatch, _) => true; case _ => false
      },
      h
    )
    val l =
      w.write(loc, ObjectSource.bytes(b), None, Some(b.length + 1L), objectProvenance(), _ => ())
    assert(
      l match {
        case WriteOutcome.Rejected(_, RejectReason.LengthMismatch, _) => true; case _ => false
      },
      l
    )
    assert(store.objects.isEmpty)
  }

  // ------------------------------------------------------------------ load manifests

  private type Tamper = MapRunDirectory => Unit
  private val lmS3 = LoadManifest.relativePath(LoadTarget.S3)
  private val lmDdb = LoadManifest.relativePath(LoadTarget.DynamoDb)
  private val lmNep = LoadManifest.relativePath(LoadTarget.Neptune)
  private val lmVec = LoadManifest.relativePath(LoadTarget.S3Vectors)

  private def editJson(path: String)(f: ujson.Value => Unit): Tamper = d => {
    val js = ujson.read(text(d.files(path)))
    f(js)
    d.files(path) = utf8(ujson.write(js))
  }

  private def tampers(path: String): Vector[(String, Tamper)] = Vector(
    "missing manifest" -> (d => d.files -= path),
    "not JSON" -> (d => d.files(path) = utf8("{ not json")),
    "truncated JSON" -> (d => d.files(path) = d.files(path).take(d.files(path).length / 2)),
    "unsupported schema version" -> editJson(path)(_("schemaVersion") = "spark-load-manifest-v0"),
    "malformed run ID" -> editJson(path)(_("runId") = "run:v1:xyz"),
    "run ID of another run" -> editJson(path)(_("runId") = OtherRunId),
    "snapshot mismatch with run manifest" -> editJson(path)(_("snapshot") = "other-snapshot"),
    "stage mismatch with run manifest" -> editJson(path)(_("stage") = "spark.other"),
    "non-canonical window" -> editJson(path)(_("windows") = ujson.Arr("2001 - 2002")),
    "path traversal in runManifest" -> editJson(path)(_("runManifest") = "../run-manifest.json"),
    "missing run manifest" -> (d => d.files -= "_reports/run-manifest.json"),
    "malformed run manifest" -> (d => d.files("_reports/run-manifest.json") = utf8("{}")),
    "oversized manifest" -> (d =>
      d.files(path) = utf8(" " * (Settings.s3.maxManifestBytes.toInt + 1) + "{}")
    ),
    "tampered table checksum" -> editJson(path) { js =>
      val group = js.obj.keys.find(k => Set("objects", "items", "nodes", "vectors").contains(k)).get
      js(group)(0)("checksum") = Sha256.contentHash("forged")
    },
    "rows not the sum of rowsByWindow" -> editJson(path) { js =>
      val group = js.obj.keys.find(k => Set("objects", "items", "nodes", "vectors").contains(k)).get
      js(group)(0)("rows") = 999
    }
  )

  private def assertRefusedBeforeStores(target: String, path: String)(
      load: LoaderHarness => StagingStatus
  ): Unit =
    tampers(path).foreach { case (label, tamper) =>
      val h = new LoaderHarness(SyntheticRun.build())
      tamper(h.directory)
      val status = load(h)
      assert(status == StagingStatus.Refused, s"$target / $label: $status")
      assert(h.objects.calls.isEmpty, s"$target / $label: object store called ${h.objects.calls}")
      assert(h.dy.store.calls.isEmpty, s"$target / $label: item store called ${h.dy.store.calls}")
      assert(h.vectors.count("put") == 0 && h.vectors.count("get") == 0, s"$target / $label")
      assert(h.bulk.calls.isEmpty, s"$target / $label: bulk loader called")
      assert(
        h.ledger.refused.size == 1 && h.ledger.refused.head.errors.nonEmpty,
        s"$target / $label"
      )
      assert(h.ledger.stored.isEmpty && h.ledger.finished.isEmpty, s"$target / $label")
    }

  test("R-META-LM: the S3 staging loader refuses every malformed manifest before any write") {
    assertRefusedBeforeStores("s3", lmS3)(h => h.s3Loader.stage(h.directory).status)
  }

  test("R-META-LM: the DynamoDB loader refuses every malformed manifest before any write") {
    assertRefusedBeforeStores("dynamodb", lmDdb)(h => h.dynamoLoader.load(h.directory).status)
  }

  test("R-META-LM: the Neptune loader refuses every malformed manifest before any store call") {
    assertRefusedBeforeStores("neptune", lmNep)(h => h.neptuneLoader.load(h.directory).status)
  }

  test("R-META-LM: the vector loader refuses every malformed manifest before any store call") {
    assertRefusedBeforeStores("s3-vectors", lmVec)(h => h.vectorLoader.load(h.directory).status)
  }

  test("R-META-LM: a manifest of another target at a loader's path is refused") {
    Vector[(String, String, LoaderHarness => StagingStatus)](
      ("s3", lmS3, h => h.s3Loader.stage(h.directory).status),
      ("dynamodb", lmDdb, h => h.dynamoLoader.load(h.directory).status),
      ("neptune", lmNep, h => h.neptuneLoader.load(h.directory).status),
      ("s3-vectors", lmVec, h => h.vectorLoader.load(h.directory).status)
    ).foreach { case (target, path, load) =>
      val h = new LoaderHarness(SyntheticRun.build())
      val other = if (path == lmDdb) lmVec else lmDdb
      h.directory.files(path) = h.directory.files(other)
      assert(load(h) == StagingStatus.Refused, target)
      assert(h.objects.calls.isEmpty && h.dy.store.calls.isEmpty && h.vectors.calls.isEmpty, target)
    }
  }

  test("R-META-LM: Neptune refuses configured windows the manifest lacks, before staging") {
    val h = new LoaderHarness(SyntheticRun.build())
    editJson(lmNep)(_("windows") = ujson.Arr("2003-2004"))(h.directory)
    // rowsByWindow keys (2001-2002) are no longer manifest windows, so core validation refuses too;
    // either way nothing may be staged.
    assert(h.neptuneLoader.load(h.directory).status == StagingStatus.Refused)
    assert(h.objects.calls.isEmpty && h.bulk.calls.isEmpty)
  }

  test("R-META-LM: the vector loader refuses a missing or redefined index; it never creates one") {
    val h = new LoaderHarness(SyntheticRun.build())
    val name = IndexNames("collaboration-path-v1")
    h.vectors.catalog = h.vectors.catalog - name
    assert(h.vectorLoader.load(h.directory).status == StagingStatus.Refused)
    val h2 = new LoaderHarness(SyntheticRun.build())
    h2.vectors.catalog = h2.vectors.catalog.updatedWith(name)(_.map(_.copy(dimension = 4)))
    assert(h2.vectorLoader.load(h2.directory).status == StagingStatus.Refused)
    Vector(h, h2).foreach { x =>
      assert(x.vectors.count("put") == 0 && x.objects.calls.isEmpty && x.dy.store.calls.isEmpty)
    }
  }

  test("R-META-LM: a table file whose bytes differ from the manifest hash is refused, not loaded") {
    val h = new LoaderHarness(SyntheticRun.build())
    val f = h.run.tables("researcher-collaboration-stats").files.head
    val b = h.directory.files(f.path).clone()
    b(0) = (b(0) ^ 1).toByte
    h.directory.files(f.path) = b
    val rep = h.dynamoLoader.load(h.directory)
    assert(rep.status == StagingStatus.Incomplete)
    assert(rep.rejected.map(_.reason) == Vector(RejectReason.HashMismatch), rep)
    assert(h.dy.store.items(h.dy.names.artifactRegistry).isEmpty)
    val s3 = h.s3Loader.stage(h.directory)
    assert(s3.rejected.exists(_.reason == RejectReason.HashMismatch))
    assert(
      !h.objects.objects.keys.exists(_.key.endsWith(f.path)),
      "corrupt file must not be staged"
    )
    assert(s3.stagingManifest.isEmpty, "no staging manifest for an incomplete load")
  }

  test("R-META-LM: a DynamoDB item key that does not cover the unique key is NON_UNIQUE_ITEM_KEY") {
    val run = SyntheticRun.build()
    val h = new LoaderHarness(run)
    editJson(lmDdb)(js => js("items")(0)("sortKeyColumn") = "degree")(h.directory)
    val rep = h.dynamoLoader.load(h.directory)
    assert(rep.rejected.map(_.reason) == Vector(RejectReason.NonUniqueItemKey), rep)
    assert(h.dy.store.items(h.dy.names.artifactRegistry).isEmpty)
  }
}
