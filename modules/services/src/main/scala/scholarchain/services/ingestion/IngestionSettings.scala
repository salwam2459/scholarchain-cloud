package scholarchain.services.ingestion

import scala.util.Try

import com.typesafe.config.Config

import scholarchain.core.config.ConfigLoader
import scholarchain.services.api.UnknownKeys

/**
 * Where the label rows (researcher names, work titles, venue names) of the rendered documents come
 * from, and how many may be held in memory.
 *
 * @param maxEntries
 *   the most label rows in total (rag's `LabelIndex.build` bound)
 * @param maxRowsPerTable
 *   the most rows read from one label table in one window (storage's row-source bound)
 */
final case class LabelSettings(
    maxEntries: Int,
    maxRowsPerTable: Int,
    researchersTable: String,
    worksTable: String,
    venuesTable: String
)

/** Bounds of the live retrieval smoke run. */
final case class SmokeSettings(maxLatencySamples: Int)

/**
 * The services-owned section `scholarchain.ingestion` of the same HOCON file:
 *
 * {{{
 * scholarchain.ingestion {
 *   settings-version = 1
 *   run-directory = "__UNSET__"   # SCHOLARCHAIN_INGESTION_RUN_DIRECTORY, or --run-dir
 *   labels { max-entries, max-rows-per-table, tables { researchers, works, venues } }
 *   smoke { max-latency-samples }
 *   pricing { currency, <price keys of Pricing.Keys> }   # every key optional
 * }
 * }}}
 *
 * The run directory may stay unset here; it is then required from the environment or the command
 * line by the modes that read a run (plan and ingest).
 */
final case class IngestionSettings(
    runDirectory: Option[String],
    labels: LabelSettings,
    smoke: SmokeSettings,
    pricing: Pricing
)

object IngestionSettings {
  val Root = "scholarchain.ingestion"
  val SupportedVersions: Set[Int] = Set(1)
  val RunDirectoryEnvVar = "SCHOLARCHAIN_INGESTION_RUN_DIRECTORY"

  private val TableName = "[a-z][a-z0-9-]{0,63}".r

  /** Every key [[fromConfig]] reads, relative to [[Root]] (`pricing` checks its own keys). */
  val Keys: Set[String] = Set(
    "settings-version",
    "run-directory",
    "labels.max-entries",
    "labels.max-rows-per-table",
    "labels.tables.researchers",
    "labels.tables.works",
    "labels.tables.venues",
    "smoke.max-latency-samples"
  )

  /** The keys below [[Root]] that no ingestion setting reads. */
  def unknownKeys(c: Config): Vector[String] =
    UnknownKeys.problems(c, Root, Keys, delegated = Set("pricing"))

  def fromConfig(c: Config, env: Map[String, String]): Either[Vector[String], IngestionSettings] = {
    val errors = Vector.newBuilder[String]
    def at(k: String) = s"$Root.$k"
    def raw(k: String): Option[String] =
      Try(c.getString(at(k)).trim).toEither match {
        case Left(e) => errors += s"${at(k)}: ${e.getMessage}"; None
        case Right(v) if v == ConfigLoader.Placeholder =>
          errors += s"${at(k)}: still ${ConfigLoader.Placeholder}"; None
        case Right(v) if v.isEmpty => errors += s"${at(k)}: empty"; None
        case Right(v)              => Some(v)
      }
    def int(k: String, lo: Int): Int =
      raw(k)
        .flatMap(v =>
          v.toIntOption match {
            case None              => errors += s"${at(k)}: not an integer"; None
            case Some(n) if n < lo => errors += s"${at(k)}: must be >= $lo, got $n"; None
            case Some(n)           => Some(n)
          }
        )
        .getOrElse(lo)
    def table(k: String): String = {
      val v = raw(k).getOrElse("")
      if (v.nonEmpty && !TableName.matches(v))
        errors += s"${at(k)}: not an export table name"
      v
    }

    val version = int("settings-version", 1)
    if (!SupportedVersions.contains(version))
      errors += s"${at("settings-version")}: unsupported version $version"
    errors ++= unknownKeys(c)

    val fromFile = Try(c.getString(at("run-directory")).trim).toOption
      .filter(v => v.nonEmpty && v != ConfigLoader.Placeholder)
    val fromEnv = env.get(RunDirectoryEnvVar).map(_.trim).filter(_.nonEmpty)
    if (!c.hasPath(at("run-directory")))
      errors += s"${at("run-directory")}: missing (use ${ConfigLoader.Placeholder} to leave it unset)"

    val labels = LabelSettings(
      maxEntries = int("labels.max-entries", 1),
      maxRowsPerTable = int("labels.max-rows-per-table", 1),
      researchersTable = table("labels.tables.researchers"),
      worksTable = table("labels.tables.works"),
      venuesTable = table("labels.tables.venues")
    )
    val smoke = SmokeSettings(int("smoke.max-latency-samples", 1))
    val pricing = Pricing.fromConfig(c, at("pricing"))
    pricing.left.foreach(errors ++= _)

    val all = errors.result()
    if (all.nonEmpty) Left(all)
    else pricing.map(p => IngestionSettings(fromEnv.orElse(fromFile), labels, smoke, p))
  }
}
