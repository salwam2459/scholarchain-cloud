package scholarchain.er.policy

import java.nio.file.{Files, Paths}

import scala.jdk.CollectionConverters._

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.SourceType
import scholarchain.er.TestData
import scholarchain.er.features.ResearcherFeatures

class ErPolicySpec extends AnyFunSuite {

  private def withOverride(hocon: String): Either[Vector[String], ErPolicy] =
    ErPolicy.policyResource.flatMap(r =>
      ErPolicy.fromLayers(TestData.env, ConfigFactory.parseString(hocon).withFallback(r))
    )

  test("the versioned policy file loads through core's config with the er-v1 values") {
    val p = TestData.policy
    assert(p.policyVersion == "er-v1")
    assert(p.settings.acceptThreshold == 0.93)
    assert(p.settings.rejectThreshold == 0.35)
    assert(p.settings.llmBandMin == 0.65)
    assert(p.settings.llmBandMax == 0.93)
    assert(p.settings.maxAdjudicationsPerRun == 500)
    assert(p.priorLogOdds == -1.0)
    assert(p.weights.keySet == ResearcherFeatures.scored.toSet)
    assert(ErPolicy.RequiredSources.forall(p.features.sourceReliability.contains))
    assert(
      p.provenanceVersion ==
        "er-v1+er-rules-v1+er-features-v1+er-exact-id-rules-v1+er-normalization-v1"
    )
  }

  test("core's environment variables override the file thresholds") {
    val p =
      ErPolicy.load(TestData.env + ("SCHOLARCHAIN_ER_ACCEPT_THRESHOLD" -> "0.95")).toOption.get
    assert(p.settings.acceptThreshold == 0.95)
  }

  test("loading fails closed without the core group (no defaults in code)") {
    val e = ErPolicy.load(Map.empty).left.toOption.get
    assert(e.exists(_.contains("scholarchain.environment")))
  }

  test("a missing weight fails closed") {
    val e = withOverride("er-policy.weights.nameSimilarity = null").left.toOption.get
    assert(e.exists(_.contains("weights.nameSimilarity")), e)
  }

  test("the weights belong to the policy version: a version mismatch fails") {
    val e =
      ErPolicy.load(TestData.env + ("SCHOLARCHAIN_ER_POLICY_VERSION" -> "er-v2")).left.toOption.get
    assert(e.exists(_.contains("er-policy.policy-version")), e)
    assert(withOverride("er-policy.rules-version = \"er-rules-v0\"").isLeft)
    assert(withOverride("er-policy.feature-version = \"er-features-v0\"").isLeft)
  }

  test("reject must be strictly below accept") {
    val e = withOverride(
      "scholarchain.entity-resolution { reject-threshold = 0.93, llm-band-min = 0.93, llm-band-max = 0.93 }"
    ).left.toOption.get
    assert(e.exists(_.contains("strictly below")), e)
  }

  test("core's threshold ordering checks still apply") {
    assert(withOverride("scholarchain.entity-resolution.llm-band-max = 0.2").isLeft)
  }

  test("an accepting rule's confidence below the accept threshold is refused") {
    val e = withOverride("er-policy.source-id-confidence = 0.9").left.toOption.get
    assert(e.exists(_.contains("source-id-confidence")), e)
  }

  test("out-of-range values are refused") {
    assert(withOverride("er-policy.source-reliability.DBLP = 1.5").isLeft)
    assert(withOverride("er-policy.source-reliability.DBLP = 0").isLeft)
    assert(withOverride("er-policy.weights.coauthorOverlap.match = -1").isLeft)
    assert(withOverride("er-policy.year-horizon = 0").isLeft)
    assert(withOverride("er-policy.no-score-confidence = 0.2").isLeft)
  }

  test("a deployment file overrides the policy resource") {
    val f = Files.createTempFile("er-policy-override", ".conf")
    try {
      Files.write(
        f,
        "scholarchain.config-version = 1\ner-policy.prior-log-odds = -2.0\n".getBytes("UTF-8")
      )
      val p = ErPolicy.load(TestData.env + ("SCHOLARCHAIN_CONFIG_FILE" -> f.toString)).toOption.get
      assert(p.priorLogOdds == -2.0)
      assert(p.settings.acceptThreshold == 0.93)
    } finally Files.delete(f)
  }

  test("render is stable and covers every value") {
    val r = TestData.policy.render
    assert(r == TestData.policy.render)
    assert(r.contains("accept-threshold=0.93"))
    assert(r.contains("reliability.OPENALEX=0.95"))
    assert(ResearcherFeatures.scored.forall(f => r.contains(s"weight.$f=")))
  }

  test("no label leakage: matching code never references gold or review data") {
    val root = Paths.get("modules/entity-resolution/src/main/scala")
    val base = if (Files.isDirectory(root)) root else Paths.get("src/main/scala")
    val all = Files.walk(base).iterator().asScala.filter(_.toString.endsWith(".scala")).toVector
    // The review-queue generator (package scholarchain.er.review) writes the labeling sheet, so it
    // names labels; it is not matching code, and matching code must never depend on it.
    def inReview(p: java.nio.file.Path) =
      p.toString.replace('\\', '/').contains("/scholarchain/er/review/")
    val (review, sources) = all.partition(inReview)
    assert(sources.nonEmpty && review.nonEmpty)
    sources.foreach { s =>
      val text = new String(Files.readAllBytes(s), "UTF-8").toLowerCase
      Vector("gold", "label", "review-queue", "ground truth", "scholarchain.er.review").foreach(w =>
        assert(!text.contains(w), s"$s: $w")
      )
    }
  }

  test("source reliabilities: curated sources at 1.0, aggregated OpenAlex lowest") {
    val r = TestData.policy.features.sourceReliability
    assert(r(SourceType.Dblp) == 1.0 && r(SourceType.Orcid) == 1.0)
    assert(r(SourceType.OpenAlex) < r(SourceType.Crossref))
  }
}
