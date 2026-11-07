package scholarchain.tests.hadoop

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import javax.xml.parsers.DocumentBuilderFactory

import scholarchain.core.RunId
import scholarchain.hadoop.dblp.*

/**
 * Shared helpers for the Phase 4 adversarial Hadoop suites (owner: test-engineer).
 *
 * These suites live in `tests/contracts`, whose test classpath has the `hadoop` module's classes
 * but not the Hadoop client runtime (Hadoop is `Provided` in `hadoop` and is not passed on to
 * dependents). They therefore drive the pure production functions that the J01 to J08 mappers and
 * reducers call (scanner, entities, parser, normalizers, key functions, pair expansion, team-size
 * policy). Every key, name, DOI, and ORCID iD here is synthetic.
 */
object AdversarialSupport {

  /** The repository root: the nearest ancestor of the working directory that holds build.sbt. */
  lazy val repoRoot: Path = {
    var p = Paths.get(System.getProperty("user.dir")).toAbsolutePath
    while (p != null && !Files.isRegularFile(p.resolve("build.sbt"))) p = p.getParent
    require(p != null, "build.sbt not found above the working directory")
    p
  }

  /**
   * The bounded local job configuration `modules/hadoop/conf/local-bounded.xml` (read-only). Values
   * are read from the file, never restated in tests, so the tests follow the documented bounds.
   */
  lazy val localBounded: Map[String, String] = {
    val file = repoRoot.resolve("modules/hadoop/conf/local-bounded.xml")
    val f = DocumentBuilderFactory.newInstance()
    f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    f.setExpandEntityReferences(false)
    val doc = f.newDocumentBuilder().parse(file.toFile)
    val props = doc.getElementsByTagName("property")
    (0 until props.getLength).map { i =>
      val e = props.item(i).asInstanceOf[org.w3c.dom.Element]
      e.getElementsByTagName("name").item(0).getTextContent.trim ->
        e.getElementsByTagName("value").item(0).getTextContent.trim
    }.toMap
  }

  def confInt(key: String): Int =
    localBounded.get(key).map(_.toInt).getOrElse(throw new NoSuchElementException(key))

  def confList(key: String): Vector[String] =
    localBounded
      .get(key)
      .map(_.split(',').toVector.map(_.trim).filter(_.nonEmpty))
      .getOrElse(throw new NoSuchElementException(key))

  // Documented configuration keys (modules/hadoop/docs/*.md).
  val OversizeThresholdKey = "scholarchain.hadoop.team.oversize-threshold"
  val MaxExpansionKey = "scholarchain.hadoop.team.max-expansion-size"
  val BlockMaxSizeKey = "scholarchain.hadoop.block.max-size"
  val MaxCoauthorKeysKey = "scholarchain.hadoop.block.max-coauthor-keys"
  val MaxRecordBytesKey = "scholarchain.hadoop.dblp.max-record-bytes"
  val RecordTypesKey = "scholarchain.hadoop.dblp.record-types"
  val KeyPrefixesKey = "scholarchain.hadoop.dblp.key-prefixes"

  private val ZeroDigest = "sha256:" + "0" * 64

  /** A well-formed, deterministic run ID for tests. */
  val runId: String =
    RunId.of("tests.adversarial", "test-code", ZeroDigest, ZeroDigest, "7" * 32).toOption.get

  val Snapshot = "adversarial-snapshot-1"

  /** The J01 context with the configured record types and key prefixes. */
  lazy val j01Context: DblpExtractContext =
    DblpExtractContext(
      runId,
      Snapshot,
      confList(RecordTypesKey).toSet,
      confList(KeyPrefixesKey),
      "hadoop.j01-dblp-extract"
    )

  /**
   * A synthetic DTD in the dblp.dtd shape: named entities with decimal, hexadecimal, and astral
   * character references, a parameter entity, comments, and an external entity declaration (which
   * must never be honored).
   */
  val Dtd: String =
    """<!-- synthetic adversarial DTD -->
      |<!ELEMENT dblp (article|inproceedings|proceedings|book|incollection|
      |                phdthesis|mastersthesis|www|person|data)*>
      |<!ENTITY % field "author|title|year">
      |<!ENTITY uuml   "&#252;" ><!-- u umlaut -->
      |<!ENTITY eacute "&#233;" >
      |<!ENTITY ouml   "&#xF6;" >
      |<!ENTITY Auml   "&#196;" >
      |<!ENTITY szlig  "&#223;" >
      |<!ENTITY frakU  "&#x1D518;" ><!-- astral plane: mathematical fraktur U -->
      |<!ENTITY lt2    "&#60;" >
      |<!ENTITY inj    "&#60;author&#62;Injected Person&#60;/author&#62;" >
      |<!ENTITY xxe SYSTEM "file:///etc/passwd" >
      |""".stripMargin

  lazy val entities: DblpEntities = DblpEntities.fromDtd(Dtd).toOption.get

  def parser: DblpRecordParser = new DblpRecordParser(entities)

  /** Parse then normalize one record text the way the J01 mapper does after decoding. */
  def outcome(
      recordXml: String,
      ctx: DblpExtractContext = j01Context
  ): Either[String, DblpOutcome] =
    parser.parse(recordXml) match {
      case Left(f)  => Left(f.code)
      case Right(r) => Right(DblpNormalizer.normalize(r, ctx))
    }

  def accepted(recordXml: String): DblpOutcome.Accepted =
    outcome(recordXml) match {
      case Right(a: DblpOutcome.Accepted) => a
      case other => throw new AssertionError(s"expected Accepted, got $other for $recordXml")
    }

  def rejected(recordXml: String): DblpOutcome.Rejected =
    outcome(recordXml) match {
      case Right(r: DblpOutcome.Rejected) => r
      case other => throw new AssertionError(s"expected Rejected, got $other for $recordXml")
    }

  /** An article record in the dump's layout with the given key and inner fields. */
  def article(key: String, fields: String): String =
    s"""<article mdate="2024-01-01" key="$key">$fields</article>"""

  /** One `<author>` element per name. */
  def authors(names: Seq[String]): String = names.map(n => s"<author>$n</author>").mkString

  /** Scans `bytes` as the J01 record reader does for the split `[start, end)`. */
  def scan(bytes: Array[Byte], start: Int, end: Long, max: Int = 1 << 20): Vector[ScannedRecord] = {
    val in = new ByteArrayInputStream(bytes, start, bytes.length - start)
    val s = new DblpRecordScanner(in, start.toLong, end, max)
    Iterator.continually(s.next()).takeWhile(_.isDefined).flatten.toVector
  }

  /** A comparable view of scanned records: offset, element, status, length, and exact bytes. */
  def summary(rs: Vector[ScannedRecord]): Vector[(Long, String, RecordStatus, Long, String)] =
    rs.map(r =>
      (
        r.offset,
        r.element,
        r.status,
        r.totalLength,
        new String(r.bytes, StandardCharsets.ISO_8859_1)
      )
    )

  /** Fixed-size splits `[0, s), [s, 2s), ...` covering `n` bytes, as FileInputFormat makes them. */
  def fixedSplits(n: Int, size: Int): Vector[(Int, Long)] =
    (0 until n by size).map(s => (s, math.min(n.toLong, s.toLong + size))).toVector

  /** Records of all splits concatenated in split order. */
  def scanSplits(bytes: Array[Byte], splits: Vector[(Int, Long)], max: Int = 1 << 20) =
    splits.flatMap { case (s, e) => scan(bytes, s, e, max) }

  /** The dump layout: XML declaration, DOCTYPE, `<dblp>`, records on shared lines, `</dblp>`. */
  def document(records: Seq[String], encoding: String = "UTF-8"): String =
    s"""<?xml version="1.0" encoding="$encoding"?>
       |<!DOCTYPE dblp SYSTEM "dblp.dtd">
       |<dblp>
       |""".stripMargin + records.mkString("") + "\n</dblp>\n"
}
