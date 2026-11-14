package scholarchain.er.policy

import java.io.File

import scala.util.Try

import com.typesafe.config.{Config, ConfigFactory, ConfigParseOptions, ConfigResolveOptions}
import scholarchain.core.SourceType
import scholarchain.core.config.{ConfigGroup, ConfigLoader, EntityResolutionSettings}
import scholarchain.er.features.{FeatureParams, ResearcherFeatures}
import scholarchain.er.identifiers.ExactIds
import scholarchain.er.normalization.ErNormalization

/** Log-odds evidence of one scored feature: `+match * f - nonMatch * (1 - f)`. */
final case class FeatureWeight(matchWeight: Double, nonMatchWeight: Double)

/**
 * A complete, validated entity-resolution policy: core's [[EntityResolutionSettings]] (policy
 * version and thresholds) plus the scoring parameters of the same policy version. Every value comes
 * from configuration; none is a code default.
 */
final case class ErPolicy(
    settings: EntityResolutionSettings,
    priorLogOdds: Double,
    weights: Map[String, FeatureWeight],
    features: FeatureParams,
    exactIdConfidence: Double,
    sourceIdConfidence: Double,
    deterministicConfidence: Double,
    deterministicMinCoauthorJaccard: Double,
    noScoreConfidence: Double
) {
  def policyVersion: String = settings.policyVersion

  /** The composite version recorded in decision provenance. */
  def provenanceVersion: String =
    Vector(
      settings.policyVersion,
      ErPolicy.RulesVersion,
      ResearcherFeatures.Version,
      ExactIds.Version,
      ErNormalization.Version
    ).mkString("+")

  /** A stable text rendering of every policy value (for the run's config digest). */
  def render: String = {
    val w = weights.toVector.sortBy(_._1).map { case (k, v) =>
      s"weight.$k=${v.matchWeight},${v.nonMatchWeight}"
    }
    val r = features.sourceReliability.toVector.sortBy(_._1.wire).map { case (k, v) =>
      s"reliability.${k.wire}=$v"
    }
    (Vector(
      s"policy-version=${settings.policyVersion}",
      s"provenance-version=$provenanceVersion",
      s"accept-threshold=${settings.acceptThreshold}",
      s"reject-threshold=${settings.rejectThreshold}",
      s"llm-band-min=${settings.llmBandMin}",
      s"llm-band-max=${settings.llmBandMax}",
      s"max-adjudications-per-run=${settings.maxAdjudicationsPerRun}",
      s"prior-log-odds=$priorLogOdds",
      s"year-horizon=${features.yearHorizon}",
      s"coauthor-saturation=${features.coauthorSaturation}",
      s"name-abbreviation-discount=${features.nameAbbreviationDiscount}",
      s"exact-id-confidence=$exactIdConfidence",
      s"source-id-confidence=$sourceIdConfidence",
      s"deterministic-confidence=$deterministicConfidence",
      s"deterministic-min-coauthor-jaccard=$deterministicMinCoauthorJaccard",
      s"no-score-confidence=$noScoreConfidence"
    ) ++ w ++ r).mkString("\n")
  }
}

/**
 * Loads an [[ErPolicy]].
 *
 * Layers, highest first: environment variables (core's `SCHOLARCHAIN_ER_*` keys and the core
 * group), the file named by `SCHOLARCHAIN_CONFIG_FILE` (optional), the versioned policy resource
 * [[ErPolicy.PolicyResource]] of this module, then core's placeholder defaults. Thresholds are read
 * only through core's `ConfigLoader` (`scholarchain.entity-resolution.*`); the scoring parameters
 * are read from `er-policy` in the merged file layers. Loading fails closed on any missing,
 * out-of-range, or inconsistent value.
 */
object ErPolicy {

  /** The version of the decision rules in code (exact-ID, deterministic, threshold mapping). */
  val RulesVersion = "er-rules-v2"

  /** The versioned policy file on the classpath. */
  val PolicyResource = "scholarchain/er/er-policy-v1.conf"

  val PolicyRoot = "er-policy"

  /** Sources that must have a reliability (every SourceType a candidate can carry). */
  val RequiredSources: Vector[SourceType] =
    Vector(SourceType.Dblp, SourceType.OpenAlex, SourceType.Crossref, SourceType.Orcid)

  private val strict = ConfigParseOptions.defaults().setAllowMissing(false)

  type Result[A] = Either[Vector[String], A]

  def policyResource: Result[Config] =
    Try(ConfigFactory.parseResources(getClass.getClassLoader, PolicyResource, strict)).toEither.left
      .map(e => Vector(s"$PolicyResource: ${e.getMessage}"))

  /** Loads from the process environment. */
  def loadFromEnvironment(): Result[ErPolicy] = load(sys.env)

  def load(env: Map[String, String]): Result[ErPolicy] =
    for {
      resource <- policyResource
      deploy <- env.get(ConfigLoader.ConfigFileEnvVar) match {
        case None => Right(None)
        case Some(path) =>
          Try(ConfigFactory.parseFile(new File(path), strict)).toEither.left
            .map(e => Vector(s"${ConfigLoader.ConfigFileEnvVar}: ${e.getMessage}"))
            .map(Some(_))
      }
      policy <- fromLayers(env, deploy.fold(resource)(_.withFallback(resource)))
    } yield policy

  /** Builds the policy from `env` and one merged file layer (exposed for tests). */
  def fromLayers(env: Map[String, String], fileLayer: Config): Result[ErPolicy] =
    for {
      defaults <- ConfigLoader.defaults.left.map(_.map(e => s"${e.key}: ${e.message}"))
      loaded <- ConfigLoader
        .resolve(env, Some(fileLayer), defaults, Set(ConfigGroup.EntityResolution))
        .left
        .map(_.map(e => s"${e.key}: ${e.message}"))
      settings <- loaded.config.entityResolution.toRight(Vector("entity-resolution group missing"))
      resolved <- Try(fileLayer.resolve(ConfigResolveOptions.noSystem())).toEither.left
        .map(e => Vector(s"$PolicyRoot: ${e.getMessage}"))
      policy <- scoring(settings, resolved)
    } yield policy

  private def scoring(settings: EntityResolutionSettings, c: Config): Result[ErPolicy] = {
    val errors = Vector.newBuilder[String]
    def at(key: String) = s"$PolicyRoot.$key"
    def num(key: String, lo: Double, hi: Double): Double =
      Try(c.getDouble(at(key))).fold(
        e => { errors += s"${at(key)}: ${e.getMessage}"; Double.NaN },
        d => {
          if (d.isNaN || d.isInfinite || d < lo || d > hi)
            errors += s"${at(key)}: must be in [$lo, $hi], got $d"
          d
        }
      )
    def int(key: String, lo: Int): Int =
      Try(c.getInt(at(key))).fold(
        e => { errors += s"${at(key)}: ${e.getMessage}"; 0 },
        n => { if (n < lo) errors += s"${at(key)}: must be >= $lo, got $n"; n }
      )
    // Fail closed: a present value must equal the code's version exactly, so a blank, whitespace,
    // or placeholder value is refused naming the key (it never switches the version guard off).
    def expect(key: String, expected: String): Unit =
      Try(c.getString(at(key))).fold(
        e => errors += s"${at(key)}: ${e.getMessage}",
        v => if (v != expected) errors += s"${at(key)}: expected '$expected', got '$v'"
      )
    expect("policy-version", settings.policyVersion)
    expect("rules-version", RulesVersion)
    expect("feature-version", ResearcherFeatures.Version)
    val prior = num("prior-log-odds", -20.0, 20.0)
    val weights = ResearcherFeatures.scored.map { f =>
      val key = "weights." + f.stripPrefix("er.")
      f -> FeatureWeight(num(s"$key.match", 0.0, 20.0), num(s"$key.non-match", 0.0, 20.0))
    }.toMap
    val reliability =
      RequiredSources.map(s => s -> num(s"source-reliability.${s.wire}", 0.0, 1.0)).toMap
    reliability.foreach { case (s, r) =>
      if (r == 0.0) errors += s"${at("source-reliability." + s.wire)}: must be > 0"
    }
    val params = FeatureParams(
      yearHorizon = int("year-horizon", 1),
      coauthorSaturation = int("coauthor-saturation", 1),
      nameAbbreviationDiscount = num("name-abbreviation-discount", 0.0, 1.0),
      sourceReliability = reliability
    )
    val exact = num("exact-id-confidence", 0.0, 1.0)
    val sourceId = num("source-id-confidence", 0.0, 1.0)
    val deterministic = num("deterministic-confidence", 0.0, 1.0)
    val minJaccard = num("deterministic-min-coauthor-jaccard", 0.0, 1.0)
    val noScore = num("no-score-confidence", 0.0, 1.0)
    // Threshold consistency beyond core's ordering checks.
    if (!(settings.rejectThreshold < settings.acceptThreshold))
      errors += "reject-threshold must be strictly below accept-threshold"
    Vector(
      "exact-id-confidence" -> exact,
      "source-id-confidence" -> sourceId,
      "deterministic-confidence" -> deterministic
    ).foreach { case (k, v) =>
      if (v < settings.acceptThreshold)
        errors += s"${at(k)}: an accepting rule's confidence must be >= accept-threshold"
    }
    if (!(noScore > settings.rejectThreshold && noScore < settings.acceptThreshold))
      errors += s"${at("no-score-confidence")}: must lie strictly between the thresholds"
    val found = errors.result()
    if (found.nonEmpty) Left(found)
    else
      Right(
        ErPolicy(
          settings,
          prior,
          weights,
          params,
          exact,
          sourceId,
          deterministic,
          minJaccard,
          noScore
        )
      )
  }
}
