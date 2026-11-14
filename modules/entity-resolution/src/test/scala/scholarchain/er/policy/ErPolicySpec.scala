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

  test("the versioned policy file loads through core's config with the er-v2 values") {
    val p = TestData.policy
    assert(p.policyVersion == "er-v2")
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
        "er-v2+er-rules-v2+er-features-v1+er-exact-id-rules-v1+er-normalization-v2"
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
      ErPolicy.load(TestData.env + ("SCHOLARCHAIN_ER_POLICY_VERSION" -> "er-v9")).left.toOption.get
    assert(e.exists(_.contains("er-policy.policy-version")), e)
    assert(withOverride("er-policy.rules-version = \"er-rules-v0\"").isLeft)
    assert(withOverride("er-policy.feature-version = \"er-features-v0\"").isLeft)
  }

  test("a blank, whitespace, or placeholder version key fails closed naming the key") {
    for {
      k <- Vector("policy-version", "rules-version", "feature-version")
      v <- Vector("\"\"", "\"   \"", "\"__UNSET__\"")
    } {
      val e = withOverride(s"er-policy.$k = $v").left.toOption
      assert(e.exists(_.exists(_.contains(s"er-policy.$k"))), s"$k = $v -> $e")
    }
    // Removing the key fails too (it is never a silent default).
    val removed = ErPolicy.policyResource.flatMap(r =>
      ErPolicy.fromLayers(TestData.env, r.withoutPath("er-policy.rules-version"))
    )
    assert(removed.left.toOption.exists(_.exists(_.contains("er-policy.rules-version"))), removed)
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

  private def mainSources: Vector[java.nio.file.Path] = {
    val root = Paths.get("modules/entity-resolution/src/main/scala")
    val base = if (Files.isDirectory(root)) root else Paths.get("src/main/scala")
    Files.walk(base).iterator().asScala.filter(_.toString.endsWith(".scala")).toVector
  }

  private def inPackage(p: java.nio.file.Path, pkg: String): Boolean =
    p.toString.replace('\\', '/').contains(s"/scholarchain/er/$pkg/")

  private def text(p: java.nio.file.Path): String = new String(Files.readAllBytes(p), "UTF-8")

  test("no label leakage: matching code never references gold or review data") {
    // The review-queue generator (package scholarchain.er.review) writes the labeling sheet, so it
    // names labels; the evaluation (package scholarchain.er.evaluation) is the only code that reads
    // them. Neither is scoring or decision code, which must never mention labels at all.
    val (review, rest) = mainSources.partition(inPackage(_, "review"))
    val (evaluation, sources) = rest.partition(inPackage(_, "evaluation"))
    assert(sources.nonEmpty && review.nonEmpty && evaluation.nonEmpty)
    sources.foreach { s =>
      val t = text(s).toLowerCase
      Vector("gold", "label", "review-queue", "ground truth", "scholarchain.er.review").foreach(w =>
        assert(!t.contains(w), s"$s: $w")
      )
    }
  }

  test("no label leakage: only the evaluation package reads labels, and no matching code uses it") {
    val all = mainSources
    val evaluation = all.filter(inPackage(_, "evaluation"))
    // Matching code is everything else: policy, features, rules, scoring, decision engine,
    // adjudication, runner, and the review-queue generator.
    val matching = all.filterNot(inPackage(_, "evaluation"))
    assert(evaluation.nonEmpty && matching.exists(inPackage(_, "review")))
    // Every top-level type of the evaluation package (GoldLabel, GoldSet, EvaluateGoldSet, ...).
    val declared =
      """(?m)^(?:final\s+|sealed\s+|abstract\s+|case\s+)*(?:class|object|trait)\s+([A-Z]\w*)""".r
    val types = evaluation.flatMap(e => declared.findAllMatchIn(text(e)).map(_.group(1))).distinct
    assert(Vector("GoldLabel", "GoldSet", "EvaluateGoldSet", "Metrics").forall(types.contains))
    val packageRef = """\bevaluation\.[A-Za-z_{]""".r
    matching.foreach { s =>
      val t = text(s)
      assert(!t.contains("scholarchain.er.evaluation"), s"$s imports the evaluation package")
      assert(packageRef.findFirstIn(t).isEmpty, s"$s refers to the evaluation package")
      types.foreach(n => assert(s"\\b$n\\b".r.findFirstIn(t).isEmpty, s"$s refers to $n"))
    }
    // The review-queue generator writes the labeling sheet with an empty label column and has no
    // label input: no labels flag, and no read of the label column of a parsed row.
    matching.filter(inPackage(_, "review")).foreach { s =>
      val t = text(s)
      assert(!t.contains("--labels"), s.toString)
      assert("""\(\s*(?:ReviewQueue\.)?LabelColumn\s*\)""".r.findFirstIn(t).isEmpty, s.toString)
    }
  }

  test("the leakage guard catches a matching source that names the evaluation package") {
    // Self-test of the two patterns above on hand-written text (no file is changed).
    val packageRef = """\bevaluation\.[A-Za-z_{]""".r
    assert(packageRef.findFirstIn("import evaluation.GoldSet").isDefined)
    assert(packageRef.findFirstIn("import scholarchain.er.evaluation._").isDefined)
    assert(packageRef.findFirstIn("used by the first evaluation. It makes no call").isEmpty)
    assert("""\bGoldLabel\b""".r.findFirstIn("val l: GoldLabel = x").isDefined)
    assert(
      """\(\s*(?:ReviewQueue\.)?LabelColumn\s*\)""".r.findFirstIn("row(LabelColumn)").isDefined
    )
  }

  test("source reliabilities: curated sources at 1.0, aggregated OpenAlex lowest") {
    val r = TestData.policy.features.sourceReliability
    assert(r(SourceType.Dblp) == 1.0 && r(SourceType.Orcid) == 1.0)
    assert(r(SourceType.OpenAlex) < r(SourceType.Crossref))
  }
}
