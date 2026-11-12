package scholarchain.tests.embedding

import java.math.{BigDecimal as JBig, RoundingMode}

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.services.ingestion.{IngestionApp, Pricing}
import scholarchain.storage.embedding.EmbeddingRunSummary
import scholarchain.storage.vectors.VectorMetadataSchema
import scholarchain.tests.embedding.EmbeddingKit.*

/**
 * Phase 8 gate: "cost and object counts are reported" (owners: storage-engineer for the counts,
 * service-engineer for the estimate).
 *
 * Requirements covered:
 *   - R-P8-CNT-1: the run summary's object, vector, request, and token counts equal what the fake
 *     stores and the fake model actually received; PutVectors bytes equal the documented logical
 *     size estimate, recomputed here.
 *   - R-P8-CNT-2: a rerun reports only its own work (0 objects, 0 vectors, 0 tokens).
 *   - R-P8-COST-1: with prices unset the estimate is UNPRICED (counts still present); with one
 *     price missing it is UNPRICED and names that price.
 *   - R-P8-COST-2: with every price set the estimate equals the arithmetic of the counted
 *     quantities and the configured prices, recomputed here with exact decimals.
 *   - R-P8-COST-3: invalid pricing configuration (price without currency, negative, unknown key) is
 *     refused.
 */
class CostAndCountsSpec extends AnyFunSuite {

  private val rows = QueueHarness.profiles(5) ++ Vector(
    QueueHarness.row("summary-c0", "COMMUNITY", "community-0", "community zero"),
    QueueHarness.row("summary-c1", "COMMUNITY", "community-1", "community one")
  )

  private def cleanRun(): (QueueHarness, EmbeddingRunSummary) = {
    val h = new QueueHarness(env(), rows)
    val s = h.run()
    assert(s.status == EmbeddingRunSummary.Complete, s.toJson)
    (h, s)
  }

  test("R-P8-CNT-1: summary counts equal the objects, vectors, requests, and tokens observed") {
    val (h, s) = cleanRun()
    val o = s.objects
    assert(o.textObjectsCreated == h.textObjects.size && h.textObjects.size == rows.size)
    assert(o.checkpointObjectsCreated == h.checkpointObjects.size)
    assert(o.objectsCreated == h.objects.objects.size)
    assert(o.bytesCreated == h.objects.objects.values.map(_.body.length.toLong).sum)
    assert(o.writeRequests == h.objects.count("putIfAbsent"))
    assert(o.headRequests == h.objects.count("head") && o.readRequests == h.objects.count("read"))
    val v = s.vectors
    assert(v.putRequests == h.vectors.putBatches.size && v.putRequests == h.vectors.count("put"))
    assert(v.putVectors == h.vectors.putBatches.map(_._2.size).sum && v.putVectors == rows.size)
    assert(v.getRequests == h.vectors.count("get"))
    val expectedBytes = h.vectors.putBatches
      .flatMap(_._2)
      .map { sv =>
        sv.key.length.toLong + 4L * sv.data.size +
          metadataBytes(sv.metadata, VectorMetadataSchema.AllKeys)
      }
      .sum
    assert(v.putBytes == expectedBytes)
    assert(
      s.bedrock.invocations == h.port.successes && s.bedrock.inputTokens == h.port.reportedTokens
    )
    assert(s.bedrock.inputTokens > 0)
    s.indexes.foreach { c =>
      val physical = scholarchain.tests.storage.StorageKit.IndexNames(c.index)
      assert(c.physicalName == physical)
      assert(c.inIndex == h.vectors.index(physical).size, c)
    }
    assert(s.vectorsInIndexes == h.storedVectors.size)
  }

  test("R-P8-CNT-2: a rerun reports only its own work") {
    val (h, _) = cleanRun()
    val objectsBefore = h.objects.objects.size
    val s = h.run()
    assert(s.objects.objectsCreated == 0 && h.objects.objects.size == objectsBefore)
    assert(s.vectors.putRequests == 0 && s.vectors.putVectors == 0 && s.vectors.putBytes == 0)
    assert(s.bedrock.invocations == 0 && s.bedrock.inputTokens == 0)
    assert(s.vectorsInIndexes == rows.size && s.vectorsResumed == rows.size)
  }

  private val prices: Map[String, String] = Map(
    Pricing.BedrockTitanPer1kInputTokens -> "0.00002",
    Pricing.S3VectorsPutPerGb -> "0.2",
    Pricing.S3VectorsStoragePerGbMonth -> "0.06",
    Pricing.S3VectorsQueryPer1kRequests -> "0.0025",
    Pricing.S3VectorsGetPer1kRequests -> "0.0004",
    Pricing.S3PutPer1k -> "0.005",
    Pricing.S3GetPer1k -> "0.0004",
    Pricing.DynamoDbWritePerMillion -> "1.25"
  )

  private def pricing(hocon: String): Either[Vector[String], Pricing] =
    Pricing.fromConfig(ConfigFactory.parseString(hocon).resolve(), "p")

  private def priced(ps: Map[String, String], currency: String = "\"USD\""): Pricing =
    pricing(
      s"p { currency = $currency\n" + ps
        .map { case (k, v) => s"$k = \"$v\"" }
        .mkString("\n") + "\n}"
    ).fold(e => fail(e.mkString("; ")), identity)

  test("R-P8-COST-1: unset prices give UNPRICED with the counts still reported") {
    val (_, s) = cleanRun()
    val unset = pricing(
      "p { currency = \"__UNSET__\"\n" + prices.keys
        .map(k => s"$k = \"__UNSET__\"")
        .mkString("\n") + "\n}"
    ).fold(e => fail(e.mkString("; ")), identity)
    val c = IngestionApp.ingestCost(unset, s, 5L, 40L)
    assert(c.token == "UNPRICED" && c.total.isEmpty)
    val json = c.toJson
    assert(json("status").str == "UNPRICED")
    assert(json("lines").arr.exists(l => l("quantity").str == s.bedrock.inputTokens.toString))
    val partial = IngestionApp.ingestCost(priced(prices - Pricing.S3PutPer1k), s, 5L, 40L)
    assert(partial.token == "UNPRICED" && partial.unpriced == Vector(Pricing.S3PutPer1k))
  }

  test("R-P8-COST-2: set prices give exactly quantity / per * price, summed") {
    val (_, s) = cleanRun()
    val indexCalls = 5L
    val ledgerItems = 37L
    val c = IngestionApp.ingestCost(priced(prices), s, indexCalls, ledgerItems)
    def p(k: String) = new JBig(prices(k))
    val gb = new JBig(1L << 30)
    def term(q: Long, per: JBig, k: String) =
      new JBig(q).multiply(p(k)).divide(per) // exact: per is 1000, 10^6, or 2^30
    val exact = Vector(
      term(s.bedrock.inputTokens, new JBig(1000), Pricing.BedrockTitanPer1kInputTokens),
      term(s.vectors.putBytes, gb, Pricing.S3VectorsPutPerGb),
      term(s.vectors.putBytes, gb, Pricing.S3VectorsStoragePerGbMonth),
      term(s.vectors.getRequests + indexCalls, new JBig(1000), Pricing.S3VectorsGetPer1kRequests),
      term(s.objects.writeRequests, new JBig(1000), Pricing.S3PutPer1k),
      term(s.objects.headRequests + s.objects.readRequests, new JBig(1000), Pricing.S3GetPer1k),
      term(ledgerItems, new JBig(1000000), Pricing.DynamoDbWritePerMillion)
    ).reduce(_ add _)
    val total = c.total.getOrElse(fail("the estimate is unpriced although every price is set"))
    assert(
      total.bigDecimal.subtract(exact).abs.compareTo(new JBig("1e-20")) < 0,
      s"$total vs $exact"
    )
    val rounded = exact.setScale(6, RoundingMode.HALF_UP).toPlainString
    assert(c.token == s"ESTIMATE:USD:$rounded", c.token)
    assert(c.toJson("status").str == "PRICED")
    assert(c.lines.map(_.priceKey).toSet == (prices.keySet - Pricing.S3VectorsQueryPer1kRequests))
  }

  test("R-P8-COST-3: a price without currency, a negative price, or an unknown key is refused") {
    assert(pricing(s"p { ${Pricing.S3PutPer1k} = \"0.005\" }").isLeft)
    assert(pricing(s"p { currency = \"USD\", ${Pricing.S3PutPer1k} = \"-1\" }").isLeft)
    assert(pricing("p { currency = \"USD\", s3-put-per-10 = \"1\" }").isLeft)
    assert(pricing("p { currency = \"usd\", s3-put-per-1k = \"1\" }").isLeft)
    assert(pricing("p { currency = \"__UNSET__\" }").map(_.prices).contains(Map.empty))
  }
}
