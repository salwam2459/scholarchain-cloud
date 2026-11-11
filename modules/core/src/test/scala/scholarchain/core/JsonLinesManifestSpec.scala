package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import SparkManifestFixtures._

/**
 * Feature tests of load manifest v2 (Phase 7, repair 02): the JSON Lines copy of every exported
 * table, the DynamoDB item-key duplicate count, and the required edge policy column; plus the
 * manifest-wide table rules. The v2 cases edit the manifests of a real v2 run (resources under
 * `spark-manifests/v2/`); the Phase 6 (v1) fixtures stay readable unchanged.
 */
class JsonLinesManifestSpec extends AnyFunSuite {

  private type Result[A] = Either[Vector[ValidationError], A]

  private def errs(r: Result[_]): Vector[ValidationError] = r.left.toOption.getOrElse(Vector.empty)

  private def assertError(r: Result[_], path: String, code: ValidationCode): Unit =
    assert(errs(r).exists(e => e.path == path && e.code == code), r)

  private def assertDecodeFailure(r: Result[_]): Unit =
    assert(errs(r).map(_.code) == Vector(ValidationCode.DecodeFailure), r)

  /** A fixture (v1 or v2, as named), edited, then decoded. */
  private def edit(file: String)(change: ujson.Value => Unit): Result[LoadManifest] = {
    val js = ujson.read(text(file))
    change(js)
    Wire.decode[LoadManifest](ujson.write(js))
  }

  private def decoded(file: String): LoadManifest =
    Wire.decode[LoadManifest](text(file)).fold(e => fail(s"$file: $e"), x => x)

  private def indexOf(file: String, group: String, table: String): Int = {
    val i = ujson.read(text(file))(group).arr.indexWhere(_("table").str == table)
    assert(i >= 0, s"$table not in $file $group")
    i
  }

  private def num(n: Long): ujson.Value = ujson.Num(n.toDouble)

  // ---- compatibility and the frozen v2 example

  test("the Phase 6 v1 manifests still decode, with no JSON Lines copy and no v2 fields") {
    LoadTargetsV1.foreach { case (_, file) =>
      val m = decoded(file)
      assert(m.schemaVersion == SchemaVersions.LoadManifestV1)
      assert(m.tables.nonEmpty && m.tables.forall(_.jsonLines.isEmpty), file)
    }
    val d =
      Wire.decode[DynamoDbLoadManifest](text(DynamoDbV1)).fold(e => fail(e.toString), x => x)
    assert(d.items.forall(_.duplicateItemKeys.isEmpty))
  }

  test("v2 s3-vectors: the frozen example decodes, validates, and re-encodes byte for byte") {
    val r = Wire.decode[LoadManifest](text(VectorsV2))
    assert(r == Right(loadManifestV2))
    assert(Wire.encode(loadManifestV2) == compact(VectorsV2))
    val table = loadManifestV2.tables.head
    val copy = table.jsonLines.get
    assert(copy.format == "jsonl" && copy.path == "jsonl/semantic-summaries")
    assert(copy.rows == table.rows && copy.rowsByWindow == table.rowsByWindow)
    assert(copy.checksum == ExportTable.checksumOf(copy.files))
    assert(copy.files != table.files && copy.checksum != table.checksum)
  }

  test("v2: jsonLines is written after files and before the mapping's own fields") {
    val keys = ujson.read(compact(VectorsV2))("vectors")(0).obj.keys.toVector
    assert(keys.indexOf("jsonLines") == keys.indexOf("files") + 1)
    assert(keys.indexOf("jsonLines") < keys.indexOf("vectorKeyColumn"))
    assert(
      ujson.read(compact(VectorsV2))("vectors")(0)("jsonLines").obj.keys.toVector ==
        Vector("format", "path", "rows", "rowsByWindow", "fileCount", "bytes", "checksum", "files")
    )
  }

  test("v2: every target validates with a copy of every table, including coauthor-edge-support") {
    LoadTargets.foreach { case (target, file) =>
      val m = decoded(file)
      assert(m.target == target && m.schemaVersion == SchemaVersions.LoadManifestV2)
      assert(m.tables.forall(_.jsonLines.isDefined), file)
    }
    val s3 = decoded(S3V2)
    val support = s3.tables.find(_.table == "coauthor-edge-support").get
    assert(support.jsonLines.get.path == "jsonl/coauthor-edge-support")
    assert(support.jsonLines.get.rowsByWindow == support.rowsByWindow)
    // An empty table has an empty copy: no files, the hash of the empty text.
    val empty = s3.tables.find(_.table == "integrity-violations").get.jsonLines.get
    assert(empty.rows == 0L && empty.files.isEmpty && empty.checksum == Sha256.contentHash(""))
  }

  test("v2: the jsonLines mirror lists the same tables and windows as the Parquet tables") {
    LoadTargets.foreach { case (_, file) =>
      decoded(file).tables.foreach { t =>
        val c = t.jsonLines.getOrElse(fail(s"$file: ${t.table} has no JSON Lines copy"))
        val withRows = t.rowsByWindow.collect { case (w, n) if n > 0 => w }.toSet
        assert(c.path == jsonlRoot(t.table), s"$file ${t.table}")
        assert(c.rows == t.rows && c.rowsByWindow == t.rowsByWindow, s"$file ${t.table}")
        assert(c.files.map(f => windowOf(f.path)).toSet == withRows, s"$file ${t.table}")
        assert(t.files.map(f => windowOf(f.path)).toSet == withRows, s"$file ${t.table}")
        assert(c.files.forall(_.path.startsWith(c.path + "/window=")), s"$file ${t.table}")
      }
    }
  }

  test("v2: a round trip through the core codec returns an equal record for every target") {
    LoadTargets.foreach { case (_, file) =>
      val m = decoded(file)
      assert(Wire.decode[LoadManifest](Wire.encode(m)) == Right(m), file)
      assert(Wire.encode(m) == compact(file), file)
    }
  }

  // ---- presence by version

  test("v2: a table without a JSON Lines copy is rejected") {
    assertError(
      edit(VectorsV2)(o => o("vectors")(0).obj.remove("jsonLines")),
      "$.vectors[0].jsonLines",
      ValidationCode.MissingField
    )
    val i = indexOf(S3V2, "objects", "coauthor-edge-support")
    assertError(
      edit(S3V2)(o => o("objects")(i).obj.remove("jsonLines")),
      s"$$.objects[$i].jsonLines",
      ValidationCode.MissingField
    )
    assertError(
      edit(VectorsV2)(o => o("vectors")(0)("jsonLines") = ujson.Null),
      "$.vectors[0].jsonLines",
      ValidationCode.MissingField
    )
  }

  test("v1: a JSON Lines copy or an item-key duplicate count is rejected (v1 wire is frozen)") {
    val js = ujson.read(text(VectorsV1))
    withJsonLinesCopies(js)
    val r = Wire.decode[LoadManifest](ujson.write(js))
    assertError(r, "$.vectors[0].jsonLines", ValidationCode.InvalidValue)
    assertError(
      edit(DynamoDbV1)(o => o("items")(0)("duplicateItemKeys") = num(0)),
      "$.items[0].duplicateItemKeys",
      ValidationCode.InvalidValue
    )
    // The same copies on the v2 header are accepted: only the version decides.
    val v2 = ujson.read(text(VectorsV1))
    withJsonLinesCopies(v2)
    v2("schemaVersion") = ujson.Str(SchemaVersions.LoadManifestV2)
    assert(Wire.decode[LoadManifest](ujson.write(v2)).isRight)
  }

  test("v2 written with the v1 version string is rejected") {
    assertError(
      edit(VectorsV2)(o => o("schemaVersion") = ujson.Str(SchemaVersions.LoadManifestV1)),
      "$.vectors[0].jsonLines",
      ValidationCode.InvalidValue
    )
    assertError(
      edit(DynamoDbV2)(o => o("schemaVersion") = ujson.Str(SchemaVersions.LoadManifestV1)),
      "$.items[0].duplicateItemKeys",
      ValidationCode.InvalidValue
    )
  }

  // ---- the copy against its Parquet sibling

  test("a copy whose rows or rowsByWindow differ from the Parquet table is rejected") {
    assertError(
      edit(VectorsV2)(o => o("vectors")(0)("jsonLines")("rows") = num(112006)),
      "$.vectors[0].jsonLines.rows",
      ValidationCode.InvalidValue
    )
    assertError(
      edit(VectorsV2) { o =>
        val c = o("vectors")(0)("jsonLines")
        c("rowsByWindow")("1964-1999") = num(9674)
        c("rowsByWindow")("1964-2026") = num(55445)
      },
      "$.vectors[0].jsonLines.rowsByWindow",
      ValidationCode.InvalidValue
    )
    assertError(
      edit(VectorsV2)(o => o("vectors")(0)("jsonLines")("rows") = num(-1)),
      "$.vectors[0].jsonLines.rows",
      ValidationCode.InvalidValue
    )
  }

  test("a copy's own fileCount, bytes, and checksum must match its own files") {
    val c = "$.vectors[0].jsonLines"
    assertError(
      edit(VectorsV2)(o => o("vectors")(0)("jsonLines")("fileCount") = num(2)),
      s"$c.fileCount",
      ValidationCode.InvalidValue
    )
    assertError(
      edit(VectorsV2)(o => o("vectors")(0)("jsonLines")("bytes") = num(1)),
      s"$c.bytes",
      ValidationCode.InvalidValue
    )
    assertError(
      edit(VectorsV2)(o =>
        o("vectors")(0)("jsonLines")("files")(0)("sha256") = ujson.Str("sha256:" + "b" * 64)
      ),
      s"$c.checksum",
      ValidationCode.InvalidValue
    )
    // The Parquet checksum is not the copy's checksum.
    assertError(
      edit(VectorsV2) { o =>
        o("vectors")(0)("jsonLines")("checksum") = o("vectors")(0)("checksum")
      },
      s"$c.checksum",
      ValidationCode.InvalidValue
    )
    assertError(
      edit(VectorsV2)(o => o("vectors")(0)("jsonLines")("files")(1)("sha256") = ujson.Str("abc")),
      s"$c.files[1].sha256",
      ValidationCode.InvalidValue
    )
    assertDecodeFailure(
      edit(VectorsV2)(o => o("vectors")(0)("jsonLines").obj.remove("checksum"))
    )
  }

  test("a copy that reuses the Parquet files or path, or nests inside it, is rejected") {
    assertError(
      edit(VectorsV2)(o => o("vectors")(0)("jsonLines")("path") = ujson.Str("semantic-summaries")),
      "$.vectors[0].jsonLines.path",
      ValidationCode.InvalidValue
    )
    assertError(
      edit(VectorsV2)(o =>
        o("vectors")(0)("jsonLines")("path") = ujson.Str("semantic-summaries/jsonl")
      ),
      "$.vectors[0].jsonLines.path",
      ValidationCode.InvalidValue
    )
    assertError(
      edit(VectorsV2)(o =>
        o("vectors")(0)("jsonLines")("path") = ujson.Str("../jsonl/semantic-summaries")
      ),
      "$.vectors[0].jsonLines.path",
      ValidationCode.InvalidValue
    )
    // The Parquet file list is not under the copy path.
    val r = edit(VectorsV2) { o =>
      val t = o("vectors")(0)
      t("jsonLines")("files") = t("files")
      t("jsonLines")("bytes") = t("bytes")
      t("jsonLines")("checksum") = t("checksum")
    }
    assertError(r, "$.vectors[0].jsonLines.files[0].path", ValidationCode.InvalidValue)
  }

  test("a copy path overlapping another table's Parquet or copy path is rejected") {
    val a = indexOf(S3V2, "objects", "authored")
    assertError(
      edit(S3V2)(o => o("objects")(a)("jsonLines")("path") = ujson.Str("works/jsonl")),
      s"$$.objects[$a].jsonLines.path",
      ValidationCode.InvalidValue
    )
    assertError(
      edit(S3V2)(o => o("objects")(a)("jsonLines")("path") = ujson.Str("jsonl/works")),
      s"$$.objects[$a].jsonLines.path",
      ValidationCode.InvalidValue
    )
  }

  test("copy files must be partitioned by window like the Parquet table") {
    val c = "$.vectors[0].jsonLines"
    def renamed(path: String): Result[LoadManifest] =
      edit(VectorsV2) { o =>
        val copy = o("vectors")(0)("jsonLines")
        copy("files")(0)("path") = ujson.Str(path)
        val files = upickle.default.read[Vector[ExportFile]](copy("files"))
        copy("checksum") = ujson.Str(ExportTable.checksumOf(files))
      }
    // Not in a window directory.
    assertError(
      renamed("jsonl/semantic-summaries/part-0.json"),
      s"$c.files[0].path",
      ValidationCode.InvalidValue
    )
    // Nested below the window directory.
    assertError(
      renamed("jsonl/semantic-summaries/window=1964-1999/x/part-0.json"),
      s"$c.files[0].path",
      ValidationCode.InvalidValue
    )
    // Another partition column.
    assertError(
      renamed("jsonl/semantic-summaries/year=1964-1999/part-0.json"),
      s"$c.files[0].path",
      ValidationCode.InvalidValue
    )
    // A window without a rowsByWindow entry (not a window of the Parquet table).
    assertError(
      renamed("jsonl/semantic-summaries/window=1950-1963/part-0.json"),
      s"$c.files[0].path",
      ValidationCode.InvalidWindow
    )
    // A window with rows and no file: drop the 2000-2009 file.
    val r = edit(VectorsV2) { o =>
      val copy = o("vectors")(0)("jsonLines")
      assert(copy("files")(2)("path").str.contains("/window=2000-2009/"))
      copy("files").arr.remove(2)
      val files = upickle.default.read[Vector[ExportFile]](copy("files"))
      copy("fileCount") = num(files.size.toLong)
      copy("bytes") = num(files.map(_.bytes).sum)
      copy("checksum") = ujson.Str(ExportTable.checksumOf(files))
    }
    assertError(r, s"$c.files", ValidationCode.InvalidValue)
    assert(errs(r).exists(_.message.contains("2000-2009")), r)
  }

  test("only the jsonl copy format is supported, and jsonl is not a Parquet table format") {
    assertError(
      edit(VectorsV2)(o => o("vectors")(0)("jsonLines")("format") = ujson.Str("csv")),
      "$.vectors[0].jsonLines.format",
      ValidationCode.InvalidValue
    )
    assertError(
      edit(VectorsV2)(o => o("vectors")(0)("format") = ujson.Str("jsonl")),
      "$.vectors[0].format",
      ValidationCode.InvalidValue
    )
    assert(ExportTable.SupportedFormats == Set("parquet"))
    assert(JsonLinesCopy.SupportedFormats == Set("jsonl"))
  }

  // ---- manifest-wide table consistency (both versions)

  test("a table named by two entries must be described identically by both") {
    // works is both a node table and the PUBLISHED_IN edge table, described identically.
    val node = indexOf(NeptuneV2, "nodes", "works")
    val edge = indexOf(NeptuneV2, "edges", "works")
    val n = Wire.decode[NeptuneLoadManifest](text(NeptuneV2)).fold(e => fail(e.toString), x => x)
    assert(n.nodes(node).table == n.edges(edge).table)
    assertError(
      edit(NeptuneV2)(o => o("edges")(edge)("columns")(2)("type") = ujson.Str("binary")),
      s"$$.edges[$edge]",
      ValidationCode.InvalidValue
    )
    assertError(
      edit(NeptuneV2)(o => o("edges")(edge)("jsonLines")("path") = ujson.Str("jsonl/w2")),
      s"$$.edges[$edge]",
      ValidationCode.InvalidValue
    )
    val v1Edge = indexOf(NeptuneV1, "edges", "works")
    assertError(
      edit(NeptuneV1)(o => o("edges")(v1Edge)("columns")(2)("type") = ujson.Str("bigint")),
      s"$$.edges[$v1Edge]",
      ValidationCode.InvalidValue
    )
  }

  // ---- DynamoDB item keys (v2)

  test("v2 dynamodb: every item mapping states duplicateItemKeys, and it must be 0") {
    assertError(
      edit(DynamoDbV2)(o => o("items")(3).obj.remove("duplicateItemKeys")),
      "$.items[3].duplicateItemKeys",
      ValidationCode.MissingField
    )
    val pq = indexOf(DynamoDbV2, "items", "path-queries")
    val r = edit(DynamoDbV2)(o => o("items")(pq)("duplicateItemKeys") = num(4))
    assertError(r, s"$$.items[$pq].duplicateItemKeys", ValidationCode.InvalidValue)
    assert(errs(r).exists(_.message.contains("(queryId, window)")), r)
    val tc = indexOf(DynamoDbV2, "items", "researcher-temporal-changes")
    val t = edit(DynamoDbV2)(o => o("items")(tc)("duplicateItemKeys") = num(2))
    assertError(t, s"$$.items[$tc].duplicateItemKeys", ValidationCode.InvalidValue)
    assert(errs(t).exists(_.message.contains("(researcherId, comparisonWindowKey)")), t)
    assertError(
      edit(DynamoDbV2)(o => o("items")(0)("duplicateItemKeys") = num(-1)),
      "$.items[0].duplicateItemKeys",
      ValidationCode.InvalidValue
    )
  }

  test("duplicateItemKeys is a DynamoDB mapping field: another mapping kind carrying it fails") {
    assertDecodeFailure(edit(S3V2)(o => o("objects")(0)("duplicateItemKeys") = num(0)))
    assertDecodeFailure(edit(NeptuneV2)(o => o("nodes")(0)("duplicateItemKeys") = num(0)))
  }

  test("v2 dynamodb: item key columns must exist in the table") {
    val pe = indexOf(DynamoDbV2, "items", "path-evidence")
    assertError(
      edit(DynamoDbV2)(o => o("items")(pe)("sortKeyColumn") = ujson.Str("itemSortKey")),
      s"$$.items[$pe].sortKeyColumn",
      ValidationCode.InvalidValue
    )
    assertError(
      edit(DynamoDbV2)(o => o("items")(pe)("sortKeyColumn") = ujson.Str("hopId")),
      s"$$.items[$pe].sortKeyColumn",
      ValidationCode.InvalidValue
    )
  }

  // ---- Neptune edges (v2)

  test("v2 neptune: every edge mapping names its policy version column") {
    val published = ujson
      .read(text(NeptuneV2))("edges")
      .arr
      .indexWhere(_("edgeType").str == "PUBLISHED_IN")
    // v1 (Phase 6): PUBLISHED_IN has no policy version column, which v1 allows.
    assert(Wire.decode[LoadManifest](text(NeptuneV1)).isRight)
    assertError(
      edit(NeptuneV2)(o => o("edges")(published).obj.remove("policyVersionColumn")),
      s"$$.edges[$published].policyVersionColumn",
      ValidationCode.MissingField
    )
    // The column (the head of a dotted path) must be a column of the edge table.
    assertError(
      edit(NeptuneV2)(o => o("edges")(published)("policyVersionColumn") = ujson.Str("nope.x")),
      s"$$.edges[$published].policyVersionColumn",
      ValidationCode.InvalidValue
    )
    assertError(
      edit(NeptuneV2)(o => o("edges")(published)("policyVersionColumn") = ujson.Str("nope")),
      s"$$.edges[$published].policyVersionColumn",
      ValidationCode.InvalidValue
    )
    // PUBLISHED_IN keeps its row filter.
    val n = Wire.decode[NeptuneLoadManifest](text(NeptuneV2)).fold(e => fail(e.toString), x => x)
    assert(n.edges(published).rowFilter == Some("venueId is not null"))
  }
}
