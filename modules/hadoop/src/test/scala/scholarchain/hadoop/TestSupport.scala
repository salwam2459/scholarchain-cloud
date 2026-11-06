package scholarchain.hadoop

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path as JPath}
import java.util.Locale

import org.scalatest.Assertions
import scholarchain.core.RunId
import scholarchain.hadoop.dblp.{DblpEntities, DblpExtractContext}

/** Shared test helpers and synthetic DBLP fixtures (all keys, names, and DOIs are invented). */
object TestSupport {

  val isWindows: Boolean =
    System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows")

  val HadoopRuntimeCancelMessage: String =
    "Hadoop runtime test canceled on Windows: Hadoop's local file system and LocalJobRunner need " +
      "winutils.exe there. These tests run for real on Linux (WSL Ubuntu, JDK 17) per Phase 4 " +
      "decision 5: sync to ~/src/scholarchain-cloud and run `sbt -batch hadoop/test`."

  private val Zero = "sha256:" + "0" * 64

  /** A well-formed run ID for tests (fixed inputs, so tests are deterministic). */
  def runId(nonceDigit: Char = '1'): String =
    RunId.of("hadoop.test", "test-code", Zero, Zero, nonceDigit.toString * 32).toOption.get

  val Snapshot = "test-snapshot-1"

  def testDtdText: String = {
    val in = getClass.getResourceAsStream("/dblp/test-dblp.dtd")
    try new String(in.readAllBytes(), StandardCharsets.ISO_8859_1)
    finally in.close()
  }

  def testDtdPath(dir: JPath): JPath = {
    val p = dir.resolve("test-dblp.dtd")
    Files.write(p, testDtdText.getBytes(StandardCharsets.ISO_8859_1))
    p
  }

  lazy val entities: DblpEntities = DblpEntities.fromDtd(testDtdText).toOption.get

  def context(
      elements: Set[String] = Set("article", "inproceedings", "proceedings"),
      prefixes: Vector[String] = Vector("journals/", "conf/")
  ): DblpExtractContext =
    DblpExtractContext(runId(), Snapshot, elements, prefixes, "hadoop.j01-dblp-extract")

  /**
   * The main fixture, in the real dump's layout: XML declaration, DOCTYPE, `<dblp>`, and records
   * whose closing and next opening tags share a line. ASCII only (non-ASCII names use entities).
   */
  val mainRecords: Vector[String] = Vector(
    // 0: three authors, ORCID, entity, multiline title with inline markup, DOI in upper case.
    """<article mdate="2020-01-01" key="journals/synth/Alpha20">
      |<author orcid="https://orcid.org/0000-0000-0000-001x">Ana Synth</author>
      |<author>J&uuml;rgen M&uuml;ller 0001</author>
      |<author>Bo Example</author>
      |<title>A <i>Synthetic</i> Study of
      |  Multiline Titles.</title>
      |<pages>1-10</pages>
      |<year>2020</year>
      |<journal>Synth. J.</journal>
      |<ee>https://doi.org/10.0000/SYNTH.Alpha</ee>
      |<url>db/journals/synth/synth1.html#Alpha20</url>
      |</article>""".stripMargin,
    // 1: two authors, arXiv link, booktitle venue.
    """<inproceedings mdate="2021-01-01" key="conf/synth/Beta21">
      |<author>Ana Synth</author>
      |<author>Carla Exempl&eacute;</author>
      |<title>Beta Results.</title>
      |<year>2021</year>
      |<booktitle>SYNTHCONF</booktitle>
      |<ee>https://arxiv.org/abs/0000.00001</ee>
      |</inproceedings>""".stripMargin,
    // 2: one author, same venue key, different venue name spelling.
    """<inproceedings mdate="2021-01-01" key="conf/synth/Gamma21">
      |<author>Dan Fixture</author>
      |<title>Gamma.</title>
      |<year>2021</year>
      |<booktitle>SynthConf</booktitle>
      |</inproceedings>""".stripMargin,
    // 3: same venue key again with the majority spelling.
    """<inproceedings mdate="2021-01-01" key="conf/synth/Delta21">
      |<author>Eve Sample</author>
      |<author>Fay Sample</author>
      |<title>Delta.</title>
      |<year>2021</year>
      |<booktitle>SYNTHCONF</booktitle>
      |</inproceedings>""".stripMargin,
    // 4: a person page: element not selected.
    """<www mdate="2020-01-01" key="homepages/00/0001">
      |<author>Ana Synth</author>
      |<title>Home Page</title>
      |</www>""".stripMargin,
    // 5: no key attribute.
    """<article mdate="2020-01-01">
      |<author>No Key</author>
      |<title>Missing key.</title>
      |<year>2020</year>
      |</article>""".stripMargin,
    // 6: no title.
    """<article mdate="2020-01-01" key="journals/synth/NoTitle20">
      |<author>No Title</author>
      |<year>2020</year>
      |<journal>Synth. J.</journal>
      |</article>""".stripMargin,
    // 7: undeclared entity.
    """<article mdate="2020-01-01" key="journals/synth/BadEntity20">
      |<author>Bad &notdeclared; Entity</author>
      |<title>Bad entity.</title>
      |<year>2020</year>
      |</article>""".stripMargin,
    // 8: repeated author name, malformed year, invalid ORCID, no venue name.
    """<article mdate="2022-01-01" key="journals/synth/Repeat22">
      |<author orcid="0000-0000-0000-0000">Same Person</author>
      |<author>Other Person</author>
      |<author>Same Person</author>
      |<title>Repeated authors.</title>
      |<year>20x2</year>
      |</article>""".stripMargin,
    // 9: key prefix not selected.
    """<article mdate="2020-01-01" key="phd/synth/Theta20">
      |<author>Phd Person</author>
      |<title>Thesis.</title>
      |<year>2020</year>
      |</article>""".stripMargin,
    // 10: proceedings with editors only (no authors).
    """<proceedings mdate="2021-01-01" key="conf/synth/2021">
      |<editor>Ed Itor</editor>
      |<title>Proceedings of SYNTHCONF 2021.</title>
      |<booktitle>SYNTHCONF</booktitle>
      |<year>2021</year>
      |</proceedings>""".stripMargin,
    // 11: six authors (oversize when the threshold is 5): 15 potential pairs.
    """<article mdate="2023-01-01" key="journals/synth/Big23">
      |<author>Big One</author>
      |<author>Big Two</author>
      |<author>Big Three</author>
      |<author>Big Four</author>
      |<author>Big Five</author>
      |<author>Big Six</author>
      |<title>Large team.</title>
      |<year>2023</year>
      |<journal>Synth. J.</journal>
      |</article>""".stripMargin,
    // 12: malformed XML (unclosed inline element).
    """<article mdate="2020-01-01" key="journals/synth/Broken20">
      |<author>Broken Markup</author>
      |<title>Unclosed <i>tag.</title>
      |<year>2020</year>
      |</article>""".stripMargin
  )

  /** Joins records the way the dump does: `</x><y ...>` on one line, with a header and footer. */
  def document(records: Vector[String], encoding: String = "ISO-8859-1"): String =
    s"""<?xml version="1.0" encoding="$encoding"?>
       |<!DOCTYPE dblp SYSTEM "dblp.dtd">
       |<dblp>
       |""".stripMargin + records.mkString("") + "\n</dblp>\n"

  lazy val mainDocument: String = document(mainRecords)

  /** Fails the calling test as canceled on Windows (Phase 4 decision 5). */
  def requireHadoopRuntime(a: Assertions): Unit =
    a.assume(!isWindows, HadoopRuntimeCancelMessage)
}
