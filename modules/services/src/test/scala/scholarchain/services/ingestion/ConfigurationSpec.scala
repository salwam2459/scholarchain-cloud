package scholarchain.services.ingestion

import java.nio.charset.StandardCharsets
import java.nio.file.Files

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.rag.embedding.EmbeddingProvider

/** The example configuration and the pricing section. */
class ConfigurationSpec extends AnyFunSuite {

  private val deploymentEnv: Map[String, String] = Map(
    "SCHOLARCHAIN_ENVIRONMENT" -> "phase-08",
    "SCHOLARCHAIN_RAW_BUCKET" -> "example-raw",
    "SCHOLARCHAIN_CURATED_BUCKET" -> "example-curated",
    "SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX" -> "example-",
    "SCHOLARCHAIN_VECTOR_BUCKET" -> "example-vectors",
    "SCHOLARCHAIN_VECTOR_INDEX_RESEARCHER_PROFILE_V1" -> "researcher-profile-v1",
    "SCHOLARCHAIN_VECTOR_INDEX_COLLABORATION_COMMUNITY_V1" -> "collaboration-community-v1",
    "SCHOLARCHAIN_VECTOR_INDEX_PAPER_ABSTRACT_V1" -> "paper-abstract-v1",
    "SCHOLARCHAIN_VECTOR_INDEX_COLLABORATION_PATH_V1" -> "collaboration-path-v1",
    "SCHOLARCHAIN_VECTOR_INDEX_TOPIC_INSTITUTION_SUMMARY_V1" -> "topic-institution-summary-v1"
  )

  private def deploymentFile(body: String): String = {
    val f = Files.createTempFile("scholarchain-deployment", ".conf")
    Files.write(
      f,
      ("include classpath(\"scholarchain/services/embedding-ingestion-example.conf\")\n" + body)
        .getBytes(StandardCharsets.UTF_8)
    )
    f.toString
  }

  test("the example, with its deployment values set, passes every startup cross-check") {
    val file =
      deploymentFile("scholarchain.storage-loader.s3.root-prefix = \"scholarchain/phase-08\"")
    val s = Startup
      .load(deploymentEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> file))
      .fold(e => fail(e.mkString("\n")), identity)
    val sel = s.ingestion.queue.selection
    assert(sel.windows == Vector("2020-2026"))
    assert(sel.seed == "phase-08-bounded-v1" && sel.maxItems == 12000)
    assert(
      sel.perIndexMaxItems == Map(
        "researcher-profile-v1" -> 5500,
        "collaboration-community-v1" -> 3000,
        "paper-abstract-v1" -> 3000,
        "collaboration-path-v1" -> 100,
        "topic-institution-summary-v1" -> 1000
      )
    )
    assert(s.jsonl.maxLineBytes >= 32768)
    val v = s.storage.s3vectors
    assert(v.maxRowsPerTable >= 25091 && v.maxTextBytes == 32768 && v.maxListValues >= 8)
    assert(v.maxFilterableMetadataBytes >= 2048 && v.maxTopK >= 5)
    assert(v.indexes.forall(_.spec.dimension == 1024))
    assert(v.index("topic-institution-summary-v1").get.documentTypes == Vector("INSTITUTION"))
    assert(s.ingestion.bedrock.maxInputChars >= 2048)
    assert(s.ingestion.bedrock.allowedDimensions.contains(1024))
    val e = s.rag.embedding
    assert(e.provider == EmbeddingProvider.Bedrock && e.dimensions == 1024 && e.normalize)
    assert(e.region == "us-east-1" && e.credentialsProfile.contains("scholarchain"))
    assert(e.maxInputChars == 2048)
    assert(e.modelId == "amazon.titan-embed-text-v2:0")
    assert(
      s.binding.modelVersion == "embedding-model-v1|bedrock|amazon.titan-embed-text-v2:0|dim=1024|normalized|embedding-input-v1"
    )
    assert(s.runLedgerTable == "example-RunLedger")
    assert(s.services.runDirectory.isEmpty)
    assert(s.services.pricing.prices.isEmpty)
  }

  test("the example alone is refused, naming each deployment-specific key") {
    val file = deploymentFile("")
    val errors = Startup.load(Map("SCHOLARCHAIN_CONFIG_FILE" -> file)).left.toOption.get
    Vector(
      "scholarchain.environment",
      "scholarchain.storage.raw-bucket",
      "scholarchain.storage.vector-bucket",
      "scholarchain.storage.dynamodb-table-prefix",
      "scholarchain.storage.vector-indexes.researcher-profile-v1"
    ).foreach(k => assert(errors.exists(_.startsWith(k)), k))
    val storageOnly =
      Startup.load(deploymentEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> file)).left.toOption.get
    assert(storageOnly.exists(_.contains("s3.root-prefix")))
  }

  test("the run directory comes from the environment over the file") {
    val file = deploymentFile(
      "scholarchain.storage-loader.s3.root-prefix = \"p\"\nscholarchain.ingestion.run-directory = \"/from/file\""
    )
    val env = deploymentEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> file)
    assert(Startup.load(env).toOption.get.services.runDirectory.contains("/from/file"))
    val withEnv = env + (IngestionSettings.RunDirectoryEnvVar -> "/from/env")
    assert(Startup.load(withEnv).toOption.get.services.runDirectory.contains("/from/env"))
  }

  test("pricing: unset keys are unpriced, set keys must be decimals with a currency") {
    def parse(body: String) = Pricing.fromConfig(ConfigFactory.parseString(body), "p")
    assert(
      parse("p { currency = \"__UNSET__\", s3-put-per-1k = \"__UNSET__\" }") == Right(
        Pricing(None, Map.empty)
      )
    )
    assert(
      parse("p { s3-put-per-1k = \"0.005\" }").left.toOption.get.exists(_.contains("currency"))
    )
    assert(parse("p { currency = \"USD\", s3-put-per-1k = \"abc\" }").isLeft)
    assert(
      parse("p { currency = \"USD\", s3-put-per-1q = \"1\" }").left.toOption.get
        .exists(_.contains("unknown"))
    )
    val ok = parse("p { currency = \"USD\", s3-put-per-1k = \"0.005\" }").toOption.get
    val partial = CostEstimate(
      ok.currency,
      Vector(
        CostEstimate
          .line(ok, "puts", Pricing.S3PutPer1k, BigDecimal(2500), "requests", BigDecimal(1000)),
        CostEstimate
          .line(ok, "gets", Pricing.S3GetPer1k, BigDecimal(10), "requests", BigDecimal(1000))
      ),
      ""
    )
    assert(partial.token == "UNPRICED" && partial.unpriced == Vector(Pricing.S3GetPer1k))
    assert(partial.lines.head.cost.contains(BigDecimal("0.0125")))
    val full = partial.copy(lines = partial.lines.take(1))
    assert(full.token == "ESTIMATE:USD:0.012500")
  }
}
