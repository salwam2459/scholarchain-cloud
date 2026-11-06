package scholarchain.hadoop.common

import java.nio.charset.StandardCharsets

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.hadoop.TestSupport

class JobSettingsSpec extends AnyFunSuite {

  private def conf(values: (String, String)*): Configuration = {
    val c = new Configuration(false)
    values.foreach { case (k, v) => c.set(k, v) }
    c
  }

  private val complete: Seq[(String, String)] = Seq(
    HadoopKeys.RunId -> TestSupport.runId(),
    HadoopKeys.Snapshot -> TestSupport.Snapshot,
    HadoopKeys.OutputRoot -> "file:///tmp/out",
    HadoopKeys.DblpInput -> "file:///tmp/in/a.xml, file:///tmp/in/b.xml",
    HadoopKeys.DblpDtd -> "file:///tmp/in/dblp.dtd",
    HadoopKeys.DblpEncoding -> "ISO-8859-1",
    HadoopKeys.DblpRecordTypes -> "article,inproceedings",
    HadoopKeys.DblpKeyPrefixes -> "journals/,conf/",
    HadoopKeys.DblpMaxRecordBytes -> "1048576",
    HadoopKeys.TeamOversizeThreshold -> "100",
    HadoopKeys.RejectExcerptChars -> "256",
    HadoopKeys.J01Reducers -> "4",
    HadoopKeys.IntermediateCodec -> "org.apache.hadoop.io.compress.DefaultCodec",
    HadoopKeys.OutputCodec -> "org.apache.hadoop.io.compress.GzipCodec"
  )

  test("a complete configuration parses into typed settings") {
    val s = JobSettings.j01(conf(complete*)).fold(e => fail(e.mkString("; ")), identity)
    assert(s.inputs.map(_.toString) == Vector("file:/tmp/in/a.xml", "file:/tmp/in/b.xml"))
    assert(s.recordTypes == Set("article", "inproceedings"))
    assert(s.keyPrefixes == Vector("journals/", "conf/"))
    assert(s.reducers == 4)
    assert(s.outputCodec.contains("org.apache.hadoop.io.compress.GzipCodec"))
  }

  test(
    "conf/local-bounded.xml plus the five per-run keys gives valid settings, and holds no paths"
  ) {
    val file = Seq("modules/hadoop/conf/local-bounded.xml", "conf/local-bounded.xml")
      .map(new java.io.File(_))
      .find(_.isFile)
      .getOrElse(fail("conf/local-bounded.xml not found from the test working directory"))
    val c = new Configuration(false)
    c.addResource(new Path(file.toURI))
    val perRun = Seq(
      HadoopKeys.RunId,
      HadoopKeys.Snapshot,
      HadoopKeys.OutputRoot,
      HadoopKeys.DblpInput,
      HadoopKeys.DblpDtd
    )
    perRun.foreach(k => assert(c.get(k) == null, s"$k must be supplied per run, not in the file"))
    val missing = JobSettings.j01(c).left.toOption.get
    assert(missing.forall(e => perRun.exists(k => e.startsWith(k))), missing)
    perRun.foreach(k => assert(missing.exists(_.startsWith(k)), k))
    complete.filter { case (k, _) => perRun.contains(k) }.foreach { case (k, v) => c.set(k, v) }
    val s = JobSettings.j01(c).fold(e => fail(e.mkString("; ")), identity)
    assert(s.keyPrefixes == Vector("journals/", "conf/"))
    assert(s.encoding == "ISO-8859-1")
  }

  test("an empty configuration fails closed and names every missing key") {
    val errors = JobSettings.j01(conf()).left.toOption.get
    complete.map(_._1).foreach(k => assert(errors.exists(_.startsWith(k)), k))
  }

  test("bad values are refused with the key in the message") {
    def errorsWith(k: String, v: String): Vector[String] =
      JobSettings
        .j01(conf((complete.toMap + (k -> v)).toSeq*))
        .left
        .toOption
        .getOrElse(Vector.empty)
    assert(errorsWith(HadoopKeys.RunId, "run:v1:short").exists(_.contains(HadoopKeys.RunId)))
    assert(errorsWith(HadoopKeys.Snapshot, "a/b").exists(_.contains(HadoopKeys.Snapshot)))
    assert(errorsWith(HadoopKeys.DblpEncoding, "no-such-charset").nonEmpty)
    assert(
      errorsWith(HadoopKeys.DblpRecordTypes, "article,booktitle").exists(_.contains("booktitle"))
    )
    assert(errorsWith(HadoopKeys.J01Reducers, "0").nonEmpty)
    assert(errorsWith(HadoopKeys.TeamOversizeThreshold, "many").nonEmpty)
    assert(errorsWith(HadoopKeys.IntermediateCodec, "java.lang.String").nonEmpty)
    assert(errorsWith(HadoopKeys.IntermediateCodec, "none").nonEmpty, "intermediates must compress")
  }

  test("'*' selects every key prefix and 'none' disables final-output compression") {
    val s = JobSettings
      .j01(
        conf(
          (complete.toMap ++ Map(
            HadoopKeys.DblpKeyPrefixes -> "*",
            HadoopKeys.OutputCodec -> "none"
          )).toSeq*
        )
      )
      .toOption
      .get
    assert(s.keyPrefixes.isEmpty)
    assert(s.outputCodec.isEmpty)
  }

  test("output layout: job / snapshot / run token, with ':' mapped to '-' one to one") {
    val runId = TestSupport.runId()
    val root = OutputLayout.jobRoot(new Path("file:///o"), "j01-dblp-extract", "snap-1", runId)
    assert(
      root.toString == s"file:/o/j01-dblp-extract/snapshot=snap-1/run_id=${runId.replace(':', '-')}"
    )
    assert(!runId.contains("-"), "the token mapping relies on run IDs holding no '-'")
    assert(OutputLayout.countersReport(root).toString.endsWith("/_reports/counters.json"))
  }

  test("partitioner: depends only on key bytes and reducer count, always in range") {
    val keys = (1 to 500).map(i => s"W|journals/synth/K$i")
    keys.foreach { k =>
      val b = k.getBytes(StandardCharsets.UTF_8)
      val p = TaggedKeyPartitioner.partitionOf(b, b.length, 7)
      assert(p >= 0 && p < 7)
      assert(p == TaggedKeyPartitioner.partitionOf(b, b.length, 7))
      val t = new org.apache.hadoop.io.Text(k)
      assert(new TaggedKeyPartitioner().getPartition(t, t, 7) == p)
    }
    // A fixed value pins the function: hash("W|a") = ((31 + 'W') * 31 + '|') * 31 + 'a'.
    val b = "W|a".getBytes(StandardCharsets.UTF_8)
    assert(TaggedKeyPartitioner.hash(b, b.length) == ((31 + 'W') * 31 + '|') * 31 + 'a')
    val used = keys.map { k =>
      val bytes = k.getBytes(StandardCharsets.UTF_8)
      TaggedKeyPartitioner.partitionOf(bytes, bytes.length, 7)
    }.toSet
    assert(used.size == 7, "500 keys spread over all 7 reducers")
  }
}
