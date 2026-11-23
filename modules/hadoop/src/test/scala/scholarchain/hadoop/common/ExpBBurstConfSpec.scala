package scholarchain.hadoop.common

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.hadoop.TestSupport
import scholarchain.hadoop.jobs.GraphCandidateExportJob

/**
 * Experiment B (WO-15-EB-2): `conf/exp-b-burst.xml` is Experiment A's `conf/local-bounded.xml` with
 * a header comment and the nine per-job reducer counts raised from 4 to 16, nothing else.
 */
class ExpBBurstConfSpec extends AnyFunSuite {

  private val SourceSha256 = "301deb0a1c10b6edb1640d22da927ac08b1ac0f256facf44ec26e693029f73fc"
  private val SourceReducers = 4
  private val BurstReducers = 16
  private val Jobs = Vector("j01", "j02", "j03", "j04", "j05", "j06", "j07", "j08", "j09")
  private val ReducerKeys = Jobs.map(j => s"scholarchain.hadoop.$j.reducers")

  private def confFile(name: String): File =
    Seq(s"modules/hadoop/conf/$name", s"conf/$name")
      .map(new File(_))
      .find(_.isFile)
      .getOrElse(fail(s"conf/$name not found from the test working directory"))

  private def bytes(f: File): Array[Byte] = Files.readAllBytes(f.toPath)

  private def sha256(b: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(b).map(x => f"${x & 0xff}%02x").mkString

  private def load(f: File): Configuration = {
    val c = new Configuration(false)
    c.addResource(new Path(f.toURI))
    c
  }

  private def properties(c: Configuration): Map[String, String] =
    c.iterator().asScala.map(e => e.getKey -> e.getValue).toMap

  private def withPerRunKeys(c: Configuration): Configuration = {
    val runKeys = Map(
      HadoopKeys.RunId -> TestSupport.runId(),
      HadoopKeys.Snapshot -> TestSupport.Snapshot,
      HadoopKeys.OutputRoot -> "file:///tmp/exp-b/out",
      HadoopKeys.DblpInput -> "file:///tmp/exp-b/in/dblp.xml",
      HadoopKeys.DblpDtd -> "file:///tmp/exp-b/in/dblp.dtd",
      HadoopKeys.J07Input -> "file:///tmp/exp-b/j01/works",
      HadoopKeys.J08Input -> "file:///tmp/exp-b/j07/teams",
      ChainKeys.SnapshotOpenAlex -> "openalex-test-1",
      ChainKeys.SnapshotCrossref -> "crossref-test-1",
      ChainKeys.SnapshotOrcid -> "orcid-test-1"
    )
    val inputKeys =
      (ChainSettings.J02Kinds ++ ChainSettings.J03Kinds ++ ChainSettings.J04Kinds ++
        ChainSettings.J05Kinds ++ ChainSettings.J06Kinds).map(_._2) ++
        GraphCandidateExportJob.inputTableNames.map(ChainKeys.j09Input)
    runKeys.foreach { case (k, v) => c.set(k, v) }
    inputKeys.distinct.zipWithIndex.foreach { case (k, i) => c.set(k, s"file:///tmp/exp-b/in/$i") }
    c
  }

  /** The reducer count each job's validated settings carry, by job. */
  private def reducersByJob(c: Configuration): Map[String, Int] = {
    def get[A](job: String, e: Either[Vector[String], A], r: A => Int): (String, Int) =
      job -> e.fold(errs => fail(s"$job: ${errs.mkString("; ")}"), r)
    Map(
      get("j01", JobSettings.j01(c), _.stage.reducers),
      get("j02", ChainSettings.j02(c), _.stage.reducers),
      get("j03", ChainSettings.j03(c), _.stage.reducers),
      get("j04", ChainSettings.j04(c), _.stage.reducers),
      get("j05", ChainSettings.j05(c), _.stage.reducers),
      get("j06", ChainSettings.j06(c), _.stage.reducers),
      get("j07", JobSettings.j07(c), _.stage.reducers),
      get("j08", JobSettings.j08(c), _.stage.reducers),
      get(
        "j09",
        ChainSettings.j09(c, GraphCandidateExportJob.inputTableNames),
        _.stage.reducers
      )
    )
  }

  test("the source is the exact local-bounded.xml that Experiment A staged for EMR") {
    assert(sha256(bytes(confFile("local-bounded.xml"))) == SourceSha256)
  }

  test("exp-b-burst.xml loads through JobSettings and gives 16 reducers to each of J01 to J09") {
    val burst = reducersByJob(withPerRunKeys(load(confFile("exp-b-burst.xml"))))
    assert(burst == Jobs.map(_ -> BurstReducers).toMap)
    val source = reducersByJob(withPerRunKeys(load(confFile("local-bounded.xml"))))
    assert(source == Jobs.map(_ -> SourceReducers).toMap)
  }

  test("as loaded properties, exp-b-burst.xml differs from the source only in the reducer keys") {
    val src = properties(load(confFile("local-bounded.xml")))
    val burst = properties(load(confFile("exp-b-burst.xml")))
    assert(src.keySet == burst.keySet)
    val changed = src.keySet.filter(k => src(k) != burst(k))
    assert(changed == ReducerKeys.toSet)
    ReducerKeys.foreach { k =>
      assert(src(k) == SourceReducers.toString, k)
      assert(burst(k) == BurstReducers.toString, k)
    }
  }

  test("byte for byte, exp-b-burst.xml is the source plus one header comment and nine values") {
    val src = new String(bytes(confFile("local-bounded.xml")), StandardCharsets.UTF_8)
    val burst = new String(bytes(confFile("exp-b-burst.xml")), StandardCharsets.UTF_8)
    val declaration = src.substring(0, src.indexOf('\n') + 1)
    assert(declaration == "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
    assert(burst.startsWith(declaration + "<!--\n  Experiment B (exp-b"))
    val headerEnd = burst.indexOf("-->\n", declaration.length) + "-->\n".length
    val header = burst.substring(declaration.length, headerEnd)
    assert(header.contains("modules/hadoop/conf/local-bounded.xml"))
    assert(header.contains(SourceSha256))
    assert(header.count(_ == '\n') == 11, header)

    val reducerValue =
      """(<name>scholarchain\.hadoop\.j0[1-9]\.reducers</name>\n    <value>)4(</value>)""".r
    assert(reducerValue.findAllMatchIn(src).size == 9)
    val expected =
      declaration + header +
        reducerValue.replaceAllIn(
          src.substring(declaration.length),
          m => scala.util.matching.Regex.quoteReplacement(m.group(1) + BurstReducers + m.group(2))
        )
    assert(burst == expected)
    assert(!burst.contains("\r"), "LF line endings, as in the source")
  }
}
