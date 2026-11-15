package scholarchain.services.runtime

import scala.util.Try

import com.typesafe.config.Config

import scholarchain.core.config.ConfigLoader
import scholarchain.services.api.UnknownKeys

/**
 * Which language-model client the runtime workflow's planner and synthesis stages call.
 *
 * Only [[LlmProvider.DeterministicRules]] exists: rag's deterministic `FakePlannerModel` and
 * `FakeAnswerModel` (human scope decision: no Bedrock LLM call; no live `LlmPort` adapter exists
 * yet). The answers they produce are stamped with their own `fake:` model versions, so every audit
 * says which client ran. Any other value refuses the start.
 */
sealed abstract class LlmProvider(val wire: String)

object LlmProvider {
  case object DeterministicRules extends LlmProvider("deterministic-rules")

  val values: Vector[LlmProvider] = Vector(DeterministicRules)
  def fromWire(s: String): Option[LlmProvider] = values.find(_.wire == s)
}

/**
 * Settings of the runnable HTTP server (`scholarchain.api.runtime`), separate from the API's own
 * settings so that the composition and its tests stay independent of the transport's lifecycle.
 *
 * @param drainSeconds
 *   the whole graceful-shutdown budget after SIGTERM, 1 to [[RuntimeSettings.MaxDrainSeconds]]: the
 *   listener closes at once, in-flight HTTP exchanges and accepted query jobs get at most this long
 *   to finish, then everything left is stopped. Keep it below the ECS task's `stopTimeout` (default
 *   30 s), after which ECS sends SIGKILL.
 */
final case class RuntimeSettings(llmProvider: LlmProvider, drainSeconds: Int)

object RuntimeSettings {
  val Root = "scholarchain.api.runtime"
  val SupportedVersions: Set[Int] = Set(1)

  /** ECS allows a stopTimeout of at most 120 s; the drain must end before it. */
  val MaxDrainSeconds = 110

  /** Every key [[fromConfig]] reads, relative to [[Root]]. */
  val Keys: Set[String] = Set("settings-version", "llm-provider", "shutdown.drain-seconds")

  /** The keys below [[Root]] that no runtime setting reads. */
  def unknownKeys(c: Config): Vector[String] = UnknownKeys.problems(c, Root, Keys)

  def fromConfig(c: Config): Either[Vector[String], RuntimeSettings] = {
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
    def int(k: String, lo: Int, hi: Int): Int =
      raw(k)
        .flatMap(v =>
          v.toIntOption match {
            case Some(n) if n >= lo && n <= hi => Some(n)
            case Some(n) => errors += s"${at(k)}: must be in [$lo, $hi], got $n"; None
            case None    => errors += s"${at(k)}: not an integer"; None
          }
        )
        .getOrElse(lo)
    val version = int("settings-version", 1, Int.MaxValue)
    if (!SupportedVersions.contains(version))
      errors += s"${at("settings-version")}: unsupported version $version"
    errors ++= unknownKeys(c)
    val provider = raw("llm-provider").flatMap { v =>
      val p = LlmProvider.fromWire(v)
      if (p.isEmpty)
        errors += s"${at("llm-provider")}: not one of ${LlmProvider.values.map(_.wire).mkString(", ")}"
      p
    }
    val drain = int("shutdown.drain-seconds", 1, MaxDrainSeconds)
    val all = errors.result()
    if (all.nonEmpty) Left(all)
    else Right(RuntimeSettings(provider.get, drain))
  }
}
