package scholarchain.services.api

import scala.jdk.CollectionConverters.*

import com.typesafe.config.{Config, ConfigObject, ConfigUtil}

/**
 * Refuses keys that no reader of a services-owned configuration section reads (Phase 13, human
 * decision on finding R-P13-CONF-REFUSE). A misspelt bound (`drain-second` for `drain-seconds`) is
 * otherwise silently ignored, and the default applies while the operator believes the override is
 * in force.
 *
 * Every reader lists the keys it reads relative to its section root. A key below the root that is
 * neither listed, nor inside a listed key, nor inside a `delegated` child section (one that its own
 * reader checks) is refused. A problem names the key path only, never a value, and the path is
 * shortened to [[MaxShownPathChars]] characters.
 */
object UnknownKeys {

  /** The longest key path shown in a problem. */
  val MaxShownPathChars = 200

  private def segments(path: String): Vector[String] =
    ConfigUtil.splitPath(path).asScala.toVector

  /**
   * The unknown keys below `root` in `c` (empty when `root` is absent or not an object; its reader
   * reports that).
   *
   * @param known
   *   the keys the reader reads, relative to `root` (for example `server.host`); a value of any
   *   type may sit at a known key (a wrong type is the reader's refusal)
   * @param delegated
   *   child sections relative to `root` whose contents another reader checks
   */
  def problems(
      c: Config,
      root: String,
      known: Set[String],
      delegated: Set[String] = Set.empty
  ): Vector[String] = {
    val leaves = known.map(segments)
    val owned = delegated.map(segments)
    val prefixes = (leaves ++ owned).flatMap(s => (1 until s.size).map(s.take))
    def walk(o: ConfigObject, at: Vector[String]): Vector[String] =
      o.keySet.asScala.toVector.sorted.flatMap { k =>
        val path = at :+ k
        if (leaves.contains(path) || owned.contains(path)) Vector.empty
        else
          o.get(k) match {
            case child: ConfigObject if prefixes.contains(path) => walk(child, path)
            case _ =>
              val shown = ConfigUtil.joinPath((segments(root) ++ path).asJava)
              Vector(
                s"${shown.take(MaxShownPathChars)}: unknown key (no setting reads it; check the spelling)"
              )
          }
      }
    segments(root)
      .foldLeft(Option(c.root(): ConfigObject)) { (o, k) =>
        o.flatMap(x => Option(x.get(k)).collect { case child: ConfigObject => child })
      }
      .map(walk(_, Vector.empty))
      .getOrElse(Vector.empty)
  }
}
