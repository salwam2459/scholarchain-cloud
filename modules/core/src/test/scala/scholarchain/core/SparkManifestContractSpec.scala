package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import SparkManifestFixtures._

/**
 * Feature tests of the Phase 7 run-descriptor contracts: the Spark load manifest
 * (`spark-load-manifest-v1` and `-v2`, four targets) and the reproduction manifest
 * (`spark-reproduction-manifest-v1`). The JSON fixtures are in the exact format Spark writes; the
 * core types must read them unchanged and write them back with the same fields in the same order.
 */
class SparkManifestContractSpec extends AnyFunSuite {

  private type Result[A] = Either[Vector[ValidationError], A]

  private def errs(r: Result[_]): Vector[ValidationError] = r.left.toOption.getOrElse(Vector.empty)
  private def codes(r: Result[_]): Vector[ValidationCode] = errs(r).map(_.code)

  /** The error at exactly `path`, with `code`. */
  private def assertError(r: Result[_], path: String, code: ValidationCode): Unit =
    assert(errs(r).exists(e => e.path == path && e.code == code), r)

  private def assertDecodeFailure(r: Result[_]): Unit =
    assert(codes(r) == Vector(ValidationCode.DecodeFailure), r)

  /** Parses a fixture, applies `edit`, and decodes the result as a [[LoadManifest]]. */
  private def editLoad(file: String)(edit: ujson.Value => Unit): Result[LoadManifest] = {
    val js = ujson.read(text(file))
    edit(js)
    Wire.decode[LoadManifest](ujson.write(js))
  }

  private def editRepro(edit: ujson.Value => Unit): Result[ReproductionManifest] = {
    val js = ujson.read(text(ReproductionFile))
    edit(js)
    Wire.decode[ReproductionManifest](ujson.write(js))
  }

  private def num(n: Long): ujson.Value = ujson.Num(n.toDouble)

  // ---- parsing the Spark format (v2, current), round trip

  LoadTargets.foreach { case (target, file) =>
    test(s"${target.wire}: the Spark-format v2 manifest parses unchanged and validates") {
      val r = Wire.decode[LoadManifest](text(file))
      assert(r.isRight, r)
      assert(r.toOption.get.target == target)
      assert(r.toOption.get.schemaVersion == "spark-load-manifest-v2")
      assert(r.toOption.get.schemaVersion == SchemaVersions.LoadManifest.current)
    }

    test(s"${target.wire}: re-encoding v2 writes Spark's fields in Spark's order (byte for byte)") {
      val m = Wire.decode[LoadManifest](text(file)).fold(e => fail(e.toString), x => x)
      assert(Wire.encode(m) == compact(file))
      assert(!text(file).endsWith("\n"))
    }

    test(s"${target.wire}: an unsupported schema version is rejected") {
      val r = editLoad(file)(o => o("schemaVersion") = ujson.Str("spark-load-manifest-v3"))
      assertError(r, "$.schemaVersion", ValidationCode.UnsupportedSchemaVersion)
    }
  }

  // ---- v1 (Phase 6) stays accepted

  LoadTargetsV1.foreach { case (target, file) =>
    test(
      s"${target.wire}: the Phase 6 v1 manifest is still accepted and re-encodes byte for byte"
    ) {
      val m = Wire.decode[LoadManifest](text(file)).fold(e => fail(e.toString), x => x)
      assert(m.target == target && m.schemaVersion == "spark-load-manifest-v1")
      assert(SchemaVersions.LoadManifest.accepted.contains(m.schemaVersion))
      assert(m.tables.forall(_.jsonLines.isEmpty), file)
      assert(Wire.encode(m) == compact(file))
      assert(Wire.decode[LoadManifest](Wire.encode(m)) == Right(m))
    }
  }

  test("v1: PUBLISHED_IN without a policy version column and the Phase 6 item keys are accepted") {
    val n = Wire.decode[NeptuneLoadManifest](text(NeptuneV1)).fold(e => fail(e.toString), x => x)
    assert(n.edges.find(_.edgeType == EdgeType.PublishedIn).get.policyVersionColumn.isEmpty)
    val d =
      Wire.decode[DynamoDbLoadManifest](text(DynamoDbV1)).fold(e => fail(e.toString), x => x)
    val keys = d.items.map(i => i.table.table -> (i.partitionKeyColumn, i.sortKeyColumn)).toMap
    assert(keys("path-evidence") == ("queryId", "hopIndex"))
    assert(keys("researcher-temporal-changes") == ("researcherId", "comparisonId"))
    assert(d.items.forall(_.duplicateItemKeys.isEmpty))
  }

  test("v1 s3-vectors: the Phase 6 manifest decodes to the expected record") {
    assert(Wire.decode[LoadManifest](text(VectorsV1)) == Right(loadManifest))
    assert(Wire.decode[S3VectorsLoadManifest](text(VectorsV1)) == Right(vectorsManifest))
  }

  test("each target decodes to its own case class, and the typed codec reads it directly") {
    val n = Wire.decode[NeptuneLoadManifest](text(NeptuneV2))
    val d = Wire.decode[DynamoDbLoadManifest](text(DynamoDbV2))
    val v = Wire.decode[S3VectorsLoadManifest](text(VectorsV2))
    val s = Wire.decode[S3LoadManifest](text(S3V2))
    Vector(n, d, v, s).foreach(r => assert(r.isRight, r))
    assert(Wire.decode[LoadManifest](text(NeptuneV2)) == n)
    assert(Wire.decode[LoadManifest](text(DynamoDbV2)) == d)
    assert(Wire.decode[LoadManifest](text(VectorsV2)) == v)
    assert(Wire.decode[LoadManifest](text(S3V2)) == s)
  }

  test("v2 s3-vectors: the Spark-format manifest decodes to the expected record") {
    assert(Wire.decode[LoadManifest](text(VectorsV2)) == Right(loadManifestV2))
    assert(Wire.decode[S3VectorsLoadManifest](text(VectorsV2)) == Right(vectorsManifestV2))
    assert(Wire.encode(loadManifestV2) == compact(VectorsV2))
  }

  test("v2: a round trip through the core codec returns an equal record for every target") {
    assert(Wire.decode[LoadManifest](Wire.encode(loadManifestV2)) == Right(loadManifestV2))
    assert(Wire.decode[LoadManifest](Wire.encode(loadManifest)) == Right(loadManifest))
    LoadTargets.foreach { case (_, file) =>
      val m = Wire.decode[LoadManifest](text(file)).fold(e => fail(e.toString), x => x)
      assert(Wire.decode[LoadManifest](Wire.encode(m)) == Right(m), file)
    }
  }

  test("v2 neptune: node, edge, and node-property mappings carry their target fields") {
    val m =
      Wire.decode[NeptuneLoadManifest](text(NeptuneV2)).fold(e => fail(e.toString), x => x)
    assert(
      m.nodes.map(n => (n.table.table, n.nodeType, n.idColumn, n.labelColumn)) == Vector(
        ("researchers", NodeType.Researcher, "researcherId", "displayName"),
        ("works", NodeType.Work, "workId", "title"),
        ("venues", NodeType.Venue, "venueId", "name"),
        ("topics", NodeType.Topic, "topicId", "label"),
        ("institutions", NodeType.Institution, "institutionId", "name")
      )
    )
    val byType = m.edges.map(e => e.edgeType -> e).toMap
    assert(
      m.edges
        .map(_.edgeType) == Vector(EdgeType.Authored, EdgeType.CoauthoredWith, EdgeType.PublishedIn)
    )
    val authored = byType(EdgeType.Authored)
    assert(authored.policyVersionColumn == Some("provenance.policyVersion"))
    assert(authored.rowFilter.isEmpty && authored.propertyColumns.isEmpty)
    val coauthor = byType(EdgeType.CoauthoredWith)
    assert(coauthor.fromColumn == "researcherA" && coauthor.toColumn == "researcherB")
    assert(coauthor.sourceEvidenceColumn == "edgeId")
    assert(coauthor.policyVersionColumn == Some("policyVersion"))
    assert(
      coauthor.propertyColumns == Some(
        Vector("jointPublicationCount", "firstCollaborationYear", "lastCollaborationYear", "window")
      )
    )
    val published = byType(EdgeType.PublishedIn)
    assert(published.rowFilter == Some("venueId is not null"))
    assert(published.policyVersionColumn == Some("provenance.policyVersion"))
    assert(published.table.table == "works")
    assert(m.nodeProperties.size == 5)
    assert(
      m.nodeProperties.forall(p =>
        p.nodeType == NodeType.Researcher && p.idColumn == "researcherId"
      )
    )
    assert(m.nodes.size == 5 && m.edges.size == 3)
    assert(m.tables.size == 13)
  }

  test("v2 neptune: every edge mapping carries a policy version column; removing one fails") {
    val m =
      Wire.decode[NeptuneLoadManifest](text(NeptuneV2)).fold(e => fail(e.toString), x => x)
    assert(m.edges.nonEmpty && m.edges.forall(_.policyVersionColumn.isDefined))
    m.edges.indices.foreach { i =>
      assertError(
        editLoad(NeptuneV2)(o => o("edges")(i).obj.remove("policyVersionColumn")),
        s"$$.edges[$i].policyVersionColumn",
        ValidationCode.MissingField
      )
      assertError(
        editLoad(NeptuneV2)(o => o("edges")(i)("policyVersionColumn") = ujson.Null),
        s"$$.edges[$i].policyVersionColumn",
        ValidationCode.MissingField
      )
    }
  }

  test("v2 dynamodb: item keys are the unique keys the writer emits, with 0 duplicates") {
    val m =
      Wire.decode[DynamoDbLoadManifest](text(DynamoDbV2)).fold(e => fail(e.toString), x => x)
    assert(m.items.size == 11)
    val keys = m.items.map(i => i.table.table -> (i.partitionKeyColumn, i.sortKeyColumn)).toMap
    assert(
      keys == Map(
        "researcher-collaboration-stats" -> ("researcherId", "window"),
        "researcher-components" -> ("researcherId", "window"),
        "researcher-communities" -> ("researcherId", "window"),
        "researcher-bridge-metrics" -> ("researcherId", "window"),
        "researcher-coreness" -> ("researcherId", "window"),
        "components" -> ("componentId", "window"),
        "communities" -> ("communityId", "window"),
        "path-queries" -> ("queryId", "window"),
        "path-evidence" -> ("hopId", "window"),
        "path-length-estimates" -> ("componentId", "window"),
        "researcher-temporal-changes" -> ("researcherId", "comparisonWindowKey")
      )
    )
    assert(m.items.forall(_.duplicateItemKeys == Some(0L)))
    val temporal = m.items.find(_.table.table == "researcher-temporal-changes").get.table
    assert(temporal.columnNames.contains("comparisonWindowKey"))
  }

  test("v2 dynamodb: duplicateItemKeys above 0 is rejected for every item mapping") {
    val items = ujson.read(text(DynamoDbV2))("items").arr
    items.indices.foreach { i =>
      val r = editLoad(DynamoDbV2)(o => o("items")(i)("duplicateItemKeys") = num(1))
      assertError(r, s"$$.items[$i].duplicateItemKeys", ValidationCode.InvalidValue)
      val pk = items(i)("partitionKeyColumn").str
      val sk = items(i)("sortKeyColumn").str
      assert(errs(r).exists(_.message.contains(s"($pk, $sk)")), r)
    }
  }

  test("v2 s3: every table is listed; an empty table has no files and the hash of the empty text") {
    val m = Wire.decode[S3LoadManifest](text(S3V2)).fold(e => fail(e.toString), x => x)
    assert(m.objects.size == 24)
    assert(m.objects.map(_.table.table) == m.objects.map(_.table.table).sorted)
    val empty = m.objects.map(_.table).find(_.table == "integrity-violations").get
    assert(
      !empty.uniqueKey && empty.rows == 0L && empty.files.isEmpty && empty.rowsByWindow.isEmpty
    )
    // printf '' | sha256sum
    assert(
      empty.checksum == "sha256:e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    )
    val copy = empty.jsonLines.get
    assert(copy.rows == 0L && copy.files.isEmpty && copy.checksum == empty.checksum)
  }

  test("v2: the four manifests have the table counts of the real run") {
    val counts = LoadTargets.map { case (t, f) =>
      t -> Wire.decode[LoadManifest](text(f)).fold(e => fail(e.toString), _.tables.size)
    }.toMap
    assert(
      counts == Map(
        LoadTarget.Neptune -> 13,
        LoadTarget.DynamoDb -> 11,
        LoadTarget.S3Vectors -> 1,
        LoadTarget.S3 -> 24
      )
    )
  }

  test("the table checksum is the SHA-256 of the sorted 'path bytes sha256' lines") {
    val f = Vector(
      ExportFile("t/a", 1L, "sha256:" + "0" * 64),
      ExportFile("t/b", 2L, "sha256:" + "1" * 64)
    )
    assert(
      ExportTable.checksumOf(f) ==
        Sha256.contentHash(s"t/a 1 sha256:${"0" * 64}\nt/b 2 sha256:${"1" * 64}")
    )
    assert(
      LoadManifest.relativePath(LoadTarget.S3Vectors) == "_reports/load-manifests/s3-vectors.json"
    )
  }

  // ---- target and fields must agree

  test("a target that disagrees with the manifest's mapping groups is rejected") {
    assertDecodeFailure(editLoad(NeptuneV2)(o => o("target") = ujson.Str("dynamodb")))
    assertDecodeFailure(editLoad(DynamoDbV2)(o => o("target") = ujson.Str("s3-vectors")))
    assertDecodeFailure(editLoad(VectorsV2)(o => o("target") = ujson.Str("s3")))
    assertDecodeFailure(editLoad(S3V2)(o => o("target") = ujson.Str("neptune")))
  }

  test("a manifest carrying another target's mapping group is rejected") {
    val items = ujson.read(text(DynamoDbV2))("items")
    assertDecodeFailure(editLoad(NeptuneV2)(o => o("items") = items))
    assertDecodeFailure(editLoad(S3V2)(o => o("nodes") = ujson.Arr()))
  }

  test("an unknown, missing, or non-string target is rejected") {
    assertDecodeFailure(editLoad(S3V2)(o => o("target") = ujson.Str("opensearch")))
    assertDecodeFailure(editLoad(S3V2)(o => o.obj.remove("target")))
    assertDecodeFailure(editLoad(S3V2)(o => o("target") = ujson.Null))
  }

  test("the typed codec of one target rejects another target's manifest") {
    assertDecodeFailure(Wire.decode[NeptuneLoadManifest](text(DynamoDbV2)))
    assertDecodeFailure(Wire.decode[S3LoadManifest](text(VectorsV2)))
  }

  test("a mapping entry carrying a field of another mapping kind is rejected") {
    assertDecodeFailure(editLoad(S3V2)(o => o("objects")(0)("nodeType") = ujson.Str("WORK")))
    assertDecodeFailure(
      editLoad(DynamoDbV2)(o => o("items")(0)("vectorKeyColumn") = ujson.Str("researcherId"))
    )
    assertDecodeFailure(
      editLoad(NeptuneV2)(o => o("nodes")(0)("edgeType") = ujson.Str("AUTHORED"))
    )
  }

  test("a mapping entry missing a required target field is rejected") {
    assertDecodeFailure(editLoad(NeptuneV2)(o => o("edges")(0).obj.remove("edgeType")))
    assertDecodeFailure(editLoad(DynamoDbV2)(o => o("items")(0).obj.remove("sortKeyColumn")))
    assertDecodeFailure(
      editLoad(VectorsV2)(o => o("vectors")(0).obj.remove("contentColumn"))
    )
  }

  test("an unknown node or edge type token is rejected") {
    assertDecodeFailure(
      editLoad(NeptuneV2)(o => o("nodes")(0)("nodeType") = ujson.Str("PERSON"))
    )
    assertDecodeFailure(
      editLoad(NeptuneV2)(o => o("edges")(0)("edgeType") = ujson.Str("KNOWS"))
    )
  }

  // ---- malformed manifests

  test("an empty mapping group is rejected") {
    assertError(
      editLoad(VectorsV2)(o => o("vectors") = ujson.Arr()),
      "$.vectors",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(NeptuneV2)(o => o("edges") = ujson.Arr()),
      "$.edges",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(DynamoDbV2)(o => o("items") = ujson.Arr()),
      "$.items",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(S3V2)(o => o("objects") = ujson.Arr()),
      "$.objects",
      ValidationCode.InvalidValue
    )
  }

  test("negative counts are rejected") {
    val v = VectorsV2
    val t = "$.vectors[0]"
    assertError(
      editLoad(v)(o => o("vectors")(0)("rows") = num(-1)),
      s"$t.rows",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(v)(o => o("vectors")(0)("rowsByWindow")("1964-1999") = num(-2)),
      s"$t.rowsByWindow.1964-1999",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(v)(o => o("vectors")(0)("duplicateKeys") = num(-1)),
      s"$t.duplicateKeys",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(v)(o => o("vectors")(0)("fileCount") = num(-1)),
      s"$t.fileCount",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(v)(o => o("vectors")(0)("bytes") = num(-1)),
      s"$t.bytes",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(v)(o => o("vectors")(0)("files")(0)("bytes") = num(-1)),
      s"$t.files[0].bytes",
      ValidationCode.InvalidValue
    )
  }

  test("a missing, null, or malformed file sha256 is rejected") {
    assertDecodeFailure(
      editLoad(VectorsV2)(o => o("vectors")(0)("files")(1).obj.remove("sha256"))
    )
    assertError(
      editLoad(VectorsV2)(o => o("vectors")(0)("files")(1)("sha256") = ujson.Null),
      "$.vectors[0].files[1].sha256",
      ValidationCode.MissingField
    )
    assertError(
      editLoad(VectorsV2)(o => o("vectors")(0)("files")(1)("sha256") = ujson.Str("abc")),
      "$.vectors[0].files[1].sha256",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(VectorsV2)(o => o("vectors")(0)("files")(1)("sha256") = ujson.Str("")),
      "$.vectors[0].files[1].sha256",
      ValidationCode.InvalidValue
    )
  }

  test("duplicate keys on a table that declares a unique key are rejected") {
    assertError(
      editLoad(VectorsV2)(o => o("vectors")(0)("duplicateKeys") = num(1)),
      "$.vectors[0].duplicateKeys",
      ValidationCode.InvalidValue
    )
    val i =
      ujson.read(text(S3V2))("objects").arr.indexWhere(_("table").str == "coauthor-edges")
    assertError(
      editLoad(S3V2)(o => o("objects")(i)("duplicateKeys") = num(3)),
      s"$$.objects[$i].duplicateKeys",
      ValidationCode.InvalidValue
    )
  }

  test("a table without a unique key may report duplicate keys") {
    val i =
      ujson
        .read(text(S3V2))("objects")
        .arr
        .indexWhere(_("table").str == "integrity-violations")
    val r = editLoad(S3V2)(o => o("objects")(i)("duplicateKeys") = num(2))
    assert(r.isRight, r)
  }

  test("a checksum that does not match the file list is rejected") {
    assertError(
      editLoad(VectorsV2)(o => o("vectors")(0)("checksum") = ujson.Str("sha256:" + "a" * 64)),
      "$.vectors[0].checksum",
      ValidationCode.InvalidValue
    )
    // A changed file hash changes the table checksum.
    assertError(
      editLoad(VectorsV2)(o =>
        o("vectors")(0)("files")(0)("sha256") = ujson.Str("sha256:" + "b" * 64)
      ),
      "$.vectors[0].checksum",
      ValidationCode.InvalidValue
    )
  }

  test("counts that disagree with the rows per window or the file list are rejected") {
    assertError(
      editLoad(VectorsV2)(o => o("vectors")(0)("rows") = num(112008)),
      "$.vectors[0].rows",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(VectorsV2)(o => o("vectors")(0)("fileCount") = num(2)),
      "$.vectors[0].fileCount",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(VectorsV2)(o => o("vectors")(0)("bytes") = num(1)),
      "$.vectors[0].bytes",
      ValidationCode.InvalidValue
    )
  }

  test("a table with rows but no data files is rejected") {
    val r = editLoad(VectorsV2) { o =>
      val t = o("vectors")(0)
      t("files") = ujson.Arr()
      t("fileCount") = num(0)
      t("bytes") = num(0)
      t("checksum") = ujson.Str(Sha256.contentHash(""))
    }
    assertError(r, "$.vectors[0].files", ValidationCode.InvalidValue)
  }

  test("files out of order, outside the table path, or with an escaping path are rejected") {
    assertError(
      editLoad(VectorsV2) { o =>
        val fs = o("vectors")(0)("files").arr
        val first = fs(0); fs(0) = fs(1); fs(1) = first
      },
      "$.vectors[0].files[1]",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(VectorsV2)(o => o("vectors")(0)("files")(2)("path") = ujson.Str("zzz/part-0")),
      "$.vectors[0].files[2].path",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(VectorsV2)(o => o("vectors")(0)("path") = ujson.Str("../semantic-summaries")),
      "$.vectors[0].path",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(VectorsV2)(o => o("vectors")(0)("path") = ujson.Str("/semantic-summaries")),
      "$.vectors[0].path",
      ValidationCode.InvalidValue
    )
  }

  test("windows: reversed, non-canonical, duplicate, empty, or undeclared windows are rejected") {
    assertError(
      editLoad(S3V2)(o => o("windows")(0) = ujson.Str("1999-1964")),
      "$.windows[0]",
      ValidationCode.InvalidWindow
    )
    assertError(
      editLoad(S3V2)(o => o("windows")(0) = ujson.Str(" 1964 - 1999")),
      "$.windows[0]",
      ValidationCode.InvalidWindow
    )
    assertError(
      editLoad(S3V2)(o => o("windows")(1) = ujson.Str("1964-1999")),
      "$.windows",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(S3V2)(o => o("windows") = ujson.Arr()),
      "$.windows",
      ValidationCode.InvalidValue
    )
    // rowsByWindow keys must be windows of the manifest.
    assertError(
      editLoad(VectorsV2)(o =>
        o("windows") = ujson.Arr("1964-1999", "2000-2009", "2010-2019", "2020-2026")
      ),
      "$.vectors[0].rowsByWindow.1964-2026",
      ValidationCode.InvalidWindow
    )
  }

  test("a malformed run ID or an empty header field is rejected") {
    assertError(
      editLoad(DynamoDbV2)(o => o("runId") = ujson.Str("run-2026-11-01")),
      "$.runId",
      ValidationCode.MalformedId
    )
    assertError(
      editLoad(DynamoDbV2)(o => o("snapshot") = ujson.Str(" ")),
      "$.snapshot",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(DynamoDbV2)(o => o("codeVersion") = ujson.Null),
      "$.codeVersion",
      ValidationCode.MissingField
    )
  }

  test("a mapping that names a column missing from its table is rejected") {
    assertError(
      editLoad(NeptuneV2)(o => o("nodes")(0)("idColumn") = ujson.Str("nope")),
      "$.nodes[0].idColumn",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(DynamoDbV2)(o => o("items")(0)("sortKeyColumn") = ujson.Str("nope")),
      "$.items[0].sortKeyColumn",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(VectorsV2)(o => o("vectors")(0)("metadataColumns")(0) = ujson.Str("nope")),
      "$.vectors[0].metadataColumns[0]",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(NeptuneV2)(o =>
        o("edges")(0)("policyVersionColumn") = ujson.Str("nope.policyVersion")
      ),
      "$.edges[0].policyVersionColumn",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(VectorsV2)(o => o("vectors")(0)("keyColumns") = ujson.Arr("nope")),
      "$.vectors[0].keyColumns",
      ValidationCode.InvalidValue
    )
  }

  test("a table listed twice in one group, or an unsupported format, is rejected") {
    assertError(
      editLoad(DynamoDbV2)(o => o("items")(1) = o("items")(0)),
      "$.items[].table",
      ValidationCode.InvalidValue
    )
    assertError(
      editLoad(VectorsV2)(o => o("vectors")(0)("format") = ujson.Str("csv")),
      "$.vectors[0].format",
      ValidationCode.InvalidValue
    )
  }

  // ---- reproduction manifest

  test("reproduction: the Spark-format manifest parses unchanged to the expected record") {
    assert(Wire.decode[ReproductionManifest](text(ReproductionFile)) == Right(reproductionManifest))
  }

  test("reproduction: re-encoding writes Spark's fields in Spark's order (byte for byte)") {
    assert(Wire.encode(reproductionManifest) == compact(ReproductionFile))
    assert(text(ReproductionFile).endsWith("}\n"))
  }

  test("reproduction: the fixture's run identity matches the literal oracles") {
    assert(RunFingerprint.of(Stage, CodeVersion, InputDigest, ConfigDigest) == Right(Fingerprint))
    assert(RunId.fromFingerprint(Fingerprint, Nonce) == Right(RunIdValue))
    assert(ReproductionInputs.inputManifestDigestOf(reproductionManifest.inputs) == InputDigest)
  }

  test("reproduction: a null --master reads as None, and a passed one round trips") {
    assert(ujson.read(Wire.encode(reproductionManifest))("arguments")("master") == ujson.Null)
    val withMaster = reproductionManifest.copy(
      arguments = reproductionManifest.arguments.copy(master = Some("local[2]"))
    )
    assert(Wire.decode[ReproductionManifest](Wire.encode(withMaster)) == Right(withMaster))
    assertError(
      editRepro(o => o("arguments")("master") = ujson.Str(" ")),
      "$.arguments.master",
      ValidationCode.InvalidValue
    )
  }

  test("reproduction: an unsupported schema version is rejected") {
    assertError(
      editRepro(o => o("schemaVersion") = ujson.Str("spark-reproduction-manifest-v2")),
      "$.schemaVersion",
      ValidationCode.UnsupportedSchemaVersion
    )
  }

  test("reproduction: a missing, null, or malformed sha256 is rejected") {
    assertDecodeFailure(editRepro(o => o("config").obj.remove("fileSha256")))
    assertError(
      editRepro(o => o("config")("fileSha256") = ujson.Null),
      "$.config.fileSha256",
      ValidationCode.MissingField
    )
    assertError(
      editRepro(o => o("inputs")("pathBenchmarks")("sha256") = ujson.Str("03315bf2")),
      "$.inputs.pathBenchmarks.sha256",
      ValidationCode.InvalidValue
    )
    assertError(
      editRepro(o => o("inputs")("exportManifestSha256") = ujson.Null),
      "$.inputs.exportManifestSha256",
      ValidationCode.MissingField
    )
    assertError(
      editRepro(o => o("inputs")("files")(0) = ujson.Str("export/works/part-r-00000.gz 1200")),
      "$.inputs.files[0]",
      ValidationCode.InvalidValue
    )
    assertError(
      editRepro(o =>
        o("inputs")("files")(0) = ujson.Str("export/works/part-r-00000.gz 1200 nohash")
      ),
      "$.inputs.files[0]",
      ValidationCode.InvalidValue
    )
  }

  test("reproduction: negative or inconsistent counts are rejected") {
    assertError(
      editRepro(o => o("inputs")("pathBenchmarks")("pairs") = num(-1)),
      "$.inputs.pathBenchmarks.pairs",
      ValidationCode.InvalidValue
    )
    assertError(
      editRepro(o => o("inputs")("fileCount") = num(-1)),
      "$.inputs.fileCount",
      ValidationCode.InvalidValue
    )
    assertError(
      editRepro(o => o("inputs")("fileCount") = num(2)),
      "$.inputs.fileCount",
      ValidationCode.InvalidValue
    )
    assertError(
      editRepro(o => o("inputs")("files")(0) = ujson.Str(s"export/x -5 ${"sha256:" + "0" * 64}")),
      "$.inputs.files[0]",
      ValidationCode.InvalidValue
    )
    assertError(
      editRepro(o => o("spark")("shufflePartitions") = num(0)),
      "$.spark.shufflePartitions",
      ValidationCode.InvalidValue
    )
  }

  test("reproduction: digests that do not recompute are rejected") {
    assertError(
      editRepro(o => o("config")("settings")(2) = ujson.Str("shufflePartitions=8")),
      "$.config.configDigest",
      ValidationCode.InvalidValue
    )
    assertError(
      editRepro(o => o("inputs")("erSummarySha256") = ujson.Str("sha256:" + "c" * 64)),
      "$.inputs.inputManifestDigest",
      ValidationCode.InvalidValue
    )
    assertError(
      editRepro(o => o("inputFingerprint") = ujson.Str("sha256:" + "d" * 64)),
      "$.inputFingerprint",
      ValidationCode.IdMismatch
    )
    assertError(
      editRepro(o => o("codeVersion") = ujson.Str("other")),
      "$.inputFingerprint",
      ValidationCode.IdMismatch
    )
    assertError(
      editRepro { o =>
        o("attemptNonce") = ujson.Str("f" * 32); o("arguments")("nonce") = ujson.Str("f" * 32)
      },
      "$.runId",
      ValidationCode.IdMismatch
    )
  }

  test("reproduction: malformed run IDs and nonces are rejected") {
    assertError(
      editRepro(o => o("runId") = ujson.Str("run:v1:xyz")),
      "$.runId",
      ValidationCode.MalformedId
    )
    assertError(
      editRepro(o => o("attemptNonce") = ujson.Str("not-a-nonce")),
      "$.attemptNonce",
      ValidationCode.MalformedId
    )
    assertError(
      editRepro(o => o("inputs")("upstreamRuns")("erRunId") = ujson.Str("er-run")),
      "$.inputs.upstreamRuns.erRunId",
      ValidationCode.MalformedId
    )
  }

  test("reproduction: arguments that disagree with the record are rejected") {
    assertError(
      editRepro(o => o("arguments")("snapshot") = ujson.Str("other-snapshot")),
      "$.arguments.snapshot",
      ValidationCode.InvalidValue
    )
    assertError(
      editRepro(o => o("arguments")("path-benchmarks") = ujson.Str("/elsewhere.jsonl")),
      "$.arguments.path-benchmarks",
      ValidationCode.InvalidValue
    )
    assertError(
      editRepro(o => o("arguments")("checkpoint-dir") = ujson.Str("/elsewhere")),
      "$.arguments.checkpoint-dir",
      ValidationCode.InvalidValue
    )
    assertDecodeFailure(editRepro(o => o("arguments").obj.remove("hadoop-export")))
  }

  test("reproduction: bad windows and comparisons are rejected") {
    assertError(
      editRepro(o => o("windows")(0) = ujson.Str("2002-2001")),
      "$.windows[0]",
      ValidationCode.InvalidWindow
    )
    assertError(
      editRepro(o => o("temporalComparisons")(0) = ujson.Str("2001-2002>1990-1999")),
      "$.temporalComparisons[0]",
      ValidationCode.InvalidWindow
    )
    assertError(
      editRepro(o => o("temporalComparisons")(0) = ujson.Str("2001-2002")),
      "$.temporalComparisons[0]",
      ValidationCode.InvalidValue
    )
  }

  test("reproduction: empty output lists and a bad start instant are rejected") {
    assertError(
      editRepro(o => o("outputs")("tables") = ujson.Arr()),
      "$.outputs.tables",
      ValidationCode.InvalidValue
    )
    assertError(
      editRepro(o => o("startedAt") = ujson.Str("yesterday")),
      "$.startedAt",
      ValidationCode.InvalidValue
    )
  }

  // ---- registry

  test("both descriptors are registered with the version strings Spark writes") {
    assert(SchemaVersions.LoadManifest.current == "spark-load-manifest-v2")
    assert(SchemaVersions.LoadManifest.accepted.contains("spark-load-manifest-v1"))
    assert(SchemaVersions.ReproductionManifest.current == "spark-reproduction-manifest-v1")
    assert(SchemaVersions.all.contains(SchemaVersions.LoadManifest))
    assert(SchemaVersions.all.contains(SchemaVersions.ReproductionManifest))
    assert(LoadTarget.wireTokens == Vector("neptune", "dynamodb", "s3-vectors", "s3"))
  }
}
