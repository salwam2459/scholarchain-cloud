package scholarchain.hadoop.common

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path

/** Configuration keys of J02 to J06 and J09 (all required; no defaults in code). */
object ChainKeys {
  // Per-source snapshot labels (record-level provenance of enrichment records). The run snapshot
  // (`scholarchain.snapshot`) is the anchor snapshot used in every output path.
  val SnapshotOpenAlex = "scholarchain.hadoop.snapshot.openalex"
  val SnapshotCrossref = "scholarchain.hadoop.snapshot.crossref"
  val SnapshotOrcid = "scholarchain.hadoop.snapshot.orcid"

  // J02 inputs, one key per input kind
  val J02OpenAlex = "scholarchain.hadoop.j02.openalex.input"
  val J02Crossref = "scholarchain.hadoop.j02.crossref.input"
  val J02Orcid = "scholarchain.hadoop.j02.orcid.input"
  val J02DoiRequests = "scholarchain.hadoop.j02.doi-requests.input"
  val J02StatusOpenAlex = "scholarchain.hadoop.j02.fetch-status.openalex.input"
  val J02StatusCrossref = "scholarchain.hadoop.j02.fetch-status.crossref.input"
  val J02StatusOrcid = "scholarchain.hadoop.j02.fetch-status.orcid.input"
  val J02Reducers = "scholarchain.hadoop.j02.reducers"
  val MaxLineBytes = "scholarchain.hadoop.source.max-line-bytes"

  // J03
  val J03Works = "scholarchain.hadoop.j03.works.input"
  val J03Profiles = "scholarchain.hadoop.j03.orcid-profiles.input"
  val J03Requests = "scholarchain.hadoop.j03.doi-requests.input"
  val J03Reducers = "scholarchain.hadoop.j03.reducers"
  val MaxPostings = "scholarchain.hadoop.identifier.max-postings"

  // J04
  val J04Index = "scholarchain.hadoop.j04.index.input"
  val J04Works = "scholarchain.hadoop.j04.works.input"
  val J04Reducers = "scholarchain.hadoop.j04.reducers"

  // J05
  val J05Works = "scholarchain.hadoop.j05.works.input"
  val J05Mentions = "scholarchain.hadoop.j05.mentions.input"
  val J05Reducers = "scholarchain.hadoop.j05.reducers"
  val BlockMaxSize = "scholarchain.hadoop.block.max-size"
  val BlockMaxCoauthorKeys = "scholarchain.hadoop.block.max-coauthor-keys"

  // J06
  val J06Blocks = "scholarchain.hadoop.j06.blocks.input"
  val J06Reducers = "scholarchain.hadoop.j06.reducers"

  // J09: one input key per exported table, `scholarchain.hadoop.j09.input.<table>`
  def j09Input(table: String): String = s"scholarchain.hadoop.j09.input.$table"
  val J09Reducers = "scholarchain.hadoop.j09.reducers"
}

/** Snapshot labels a J02 to J09 job accepts on input records. */
final case class SnapshotSet(run: String, openAlex: String, crossref: String, orcid: String) {
  def all: Set[String] = Set(run, openAlex, crossref, orcid)
}

final case class J02Settings(
    stage: StageSettings,
    snapshots: SnapshotSet,
    inputs: Vector[(String, Vector[Path])],
    maxLineBytes: Int
)

final case class J03Settings(
    stage: StageSettings,
    snapshots: SnapshotSet,
    inputs: Vector[(String, Vector[Path])],
    maxPostings: Int
)

final case class J04Settings(
    stage: StageSettings,
    snapshots: SnapshotSet,
    inputs: Vector[(String, Vector[Path])],
    maxPostings: Int
)

final case class J05Settings(
    stage: StageSettings,
    snapshots: SnapshotSet,
    inputs: Vector[(String, Vector[Path])],
    maxBlockSize: Int,
    maxCoauthorKeys: Int
)

final case class J06Settings(
    stage: StageSettings,
    snapshots: SnapshotSet,
    inputs: Vector[(String, Vector[Path])],
    maxBlockSize: Int
)

final case class J09Settings(
    stage: StageSettings,
    snapshots: SnapshotSet,
    inputs: Vector[(String, Vector[Path])]
)

object ChainSettings {
  import ChainKeys.*

  /** Input kinds of J02 (kind name -> key). */
  val J02Kinds: Vector[(String, String)] = Vector(
    "openalex" -> J02OpenAlex,
    "crossref" -> J02Crossref,
    "orcid" -> J02Orcid,
    "doi-requests" -> J02DoiRequests,
    "status-openalex" -> J02StatusOpenAlex,
    "status-crossref" -> J02StatusCrossref,
    "status-orcid" -> J02StatusOrcid
  )
  val J03Kinds: Vector[(String, String)] =
    Vector("works" -> J03Works, "orcid-profiles" -> J03Profiles, "doi-requests" -> J03Requests)
  val J04Kinds: Vector[(String, String)] = Vector("index" -> J04Index, "works" -> J04Works)
  val J05Kinds: Vector[(String, String)] = Vector("works" -> J05Works, "mentions" -> J05Mentions)
  val J06Kinds: Vector[(String, String)] = Vector("blocks" -> J06Blocks)

  private def snapshots(r: JobSettings.ConfReader, s: StageSettings): SnapshotSet =
    SnapshotSet(
      s.snapshot,
      r.string(SnapshotOpenAlex),
      r.string(SnapshotCrossref),
      r.string(SnapshotOrcid)
    )

  private def inputs(
      r: JobSettings.ConfReader,
      kinds: Vector[(String, String)]
  ): Vector[(String, Vector[Path])] = {
    val in = kinds.map { case (k, key) => k -> r.paths(key) }
    val all = in.flatMap(_._2.map(_.toString))
    if (all.distinct.size != all.size) r.errors += "an input path is listed under two input kinds"
    in
  }

  def j02(conf: Configuration): Either[Vector[String], J02Settings] = {
    val r = new JobSettings.ConfReader(conf)
    val s = JobSettings.stage(r, J02Reducers)
    val snaps = snapshots(r, s)
    val in = inputs(r, J02Kinds)
    val maxLine = r.positiveInt(MaxLineBytes)
    JobSettings.finish(r, J02Settings(s, snaps, in, maxLine))
  }

  def j03(conf: Configuration): Either[Vector[String], J03Settings] = {
    val r = new JobSettings.ConfReader(conf)
    val s = JobSettings.stage(r, J03Reducers)
    val snaps = snapshots(r, s)
    val in = inputs(r, J03Kinds)
    val max = r.positiveInt(MaxPostings)
    if (max == 1) r.errors += s"$MaxPostings must be >= 2"
    JobSettings.finish(r, J03Settings(s, snaps, in, max))
  }

  def j04(conf: Configuration): Either[Vector[String], J04Settings] = {
    val r = new JobSettings.ConfReader(conf)
    val s = JobSettings.stage(r, J04Reducers)
    val snaps = snapshots(r, s)
    val in = inputs(r, J04Kinds)
    val max = r.positiveInt(MaxPostings)
    JobSettings.finish(r, J04Settings(s, snaps, in, max))
  }

  def j05(conf: Configuration): Either[Vector[String], J05Settings] = {
    val r = new JobSettings.ConfReader(conf)
    val s = JobSettings.stage(r, J05Reducers)
    val snaps = snapshots(r, s)
    val in = inputs(r, J05Kinds)
    val max = r.positiveInt(BlockMaxSize)
    if (max == 1) r.errors += s"$BlockMaxSize must be >= 2"
    val coauthors = r.positiveInt(BlockMaxCoauthorKeys)
    JobSettings.finish(r, J05Settings(s, snaps, in, max, coauthors))
  }

  def j06(conf: Configuration): Either[Vector[String], J06Settings] = {
    val r = new JobSettings.ConfReader(conf)
    val s = JobSettings.stage(r, J06Reducers)
    val snaps = snapshots(r, s)
    val in = inputs(r, J06Kinds)
    val max = r.positiveInt(BlockMaxSize)
    JobSettings.finish(r, J06Settings(s, snaps, in, max))
  }

  def j09(conf: Configuration, tables: Vector[String]): Either[Vector[String], J09Settings] = {
    val r = new JobSettings.ConfReader(conf)
    val s = JobSettings.stage(r, J09Reducers)
    val snaps = snapshots(r, s)
    val in = inputs(r, tables.map(t => t -> j09Input(t)))
    JobSettings.finish(r, J09Settings(s, snaps, in))
  }

  /** Throws with every problem; for task setup, where the driver already validated. */
  def orThrow[A](e: Either[Vector[String], A]): A =
    e.fold(errs => throw new IllegalStateException(errs.mkString("; ")), identity)
}

/**
 * Finds which configured input kind a split's file belongs to: the kind whose qualified path equals
 * the file or is a directory prefix of it. Per task; no shared state.
 */
final class InputRouting(conf: Configuration, kinds: Vector[(String, Vector[Path])]) {
  private val qualified: Vector[(String, String)] = kinds.flatMap { case (k, ps) =>
    ps.map(p => k -> p.getFileSystem(conf).makeQualified(p).toString.stripSuffix("/"))
  }

  def kindOf(file: String): Option[String] =
    qualified
      .filter { case (_, p) => file == p || file.startsWith(p + "/") }
      .sortBy { case (_, p) => -p.length }
      .headOption
      .map(_._1)
}
