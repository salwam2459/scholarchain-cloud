package scholarchain.services.ingestion

import scala.math.BigDecimal.RoundingMode
import scala.util.Try

import com.typesafe.config.Config

import scholarchain.core.config.ConfigLoader

/**
 * Configured unit prices (`scholarchain.ingestion.pricing`). Every price key is optional: a key
 * that is absent or `__UNSET__` is unpriced, and an estimate that needs it is reported as
 * `UNPRICED` (the counts are still printed). No price is ever a constant in code. A set price must
 * be a non-negative decimal; `currency` is required as soon as any price is set.
 */
final case class Pricing(currency: Option[String], prices: Map[String, BigDecimal]) {
  def price(key: String): Option[BigDecimal] = prices.get(key)
}

object Pricing {
  val BedrockTitanPer1kInputTokens = "bedrock-titan-v2-per-1k-input-tokens"
  val S3VectorsPutPerGb = "s3vectors-put-per-gb"
  val S3VectorsStoragePerGbMonth = "s3vectors-storage-per-gb-month"
  val S3VectorsQueryPer1kRequests = "s3vectors-query-per-1k-requests"
  val S3VectorsGetPer1kRequests = "s3vectors-get-per-1k-requests"
  val S3PutPer1k = "s3-put-per-1k"
  val S3GetPer1k = "s3-get-per-1k"
  val DynamoDbWritePerMillion = "dynamodb-write-per-million"

  val Keys: Vector[String] = Vector(
    BedrockTitanPer1kInputTokens,
    S3VectorsPutPerGb,
    S3VectorsStoragePerGbMonth,
    S3VectorsQueryPer1kRequests,
    S3VectorsGetPer1kRequests,
    S3PutPer1k,
    S3GetPer1k,
    DynamoDbWritePerMillion
  )

  private val Currency = "[A-Z]{3}".r

  def fromConfig(c: Config, root: String): Either[Vector[String], Pricing] = {
    val errors = Vector.newBuilder[String]
    def value(k: String): Option[String] =
      if (!Try(c.hasPath(s"$root.$k")).getOrElse(false)) None
      else
        Try(c.getString(s"$root.$k").trim).toEither match {
          case Left(e) => errors += s"$root.$k: ${e.getMessage}"; None
          case Right(v) if v == ConfigLoader.Placeholder || v.isEmpty => None
          case Right(v)                                               => Some(v)
        }
    val prices = Keys.flatMap { k =>
      value(k).flatMap { v =>
        Try(BigDecimal(v)).toOption match {
          case Some(d) if d >= 0 => Some(k -> d)
          case _ =>
            errors += s"$root.$k: '$v' is not a non-negative decimal"; None
        }
      }
    }.toMap
    if (Try(c.hasPath(root)).getOrElse(false) && Try(c.getObject(root)).isSuccess) {
      val ks = c.getObject(root).keySet()
      ks.toArray(new Array[String](0))
        .toVector
        .sorted
        .filterNot(k => k == "currency" || Keys.contains(k))
        .foreach(k => errors += s"$root.$k: unknown price key; known: ${Keys.mkString(", ")}")
    }
    val currency = value("currency")
    currency.filterNot(Currency.matches).foreach { v =>
      errors += s"$root.currency: '$v' is not an ISO 4217 code"
    }
    if (prices.nonEmpty && currency.isEmpty)
      errors += s"$root.currency: required when a price is set"
    val all = errors.result()
    if (all.nonEmpty) Left(all) else Right(Pricing(currency, prices))
  }
}

/**
 * One line of a cost estimate: a counted quantity times a configured price per `per` units.
 *
 * @param unit
 *   what was counted (for example `input tokens` or `bytes`)
 */
final case class CostLine(
    item: String,
    priceKey: String,
    quantity: BigDecimal,
    unit: String,
    per: BigDecimal,
    price: Option[BigDecimal]
) {
  def cost: Option[BigDecimal] = price.map(p => quantity / per * p)
}

/**
 * An ESTIMATE: counted requests, tokens, and bytes of this invocation times configured prices. It
 * is not a bill. `total` is None (UNPRICED) when any line has no configured price.
 */
final case class CostEstimate(currency: Option[String], lines: Vector[CostLine], note: String) {
  def unpriced: Vector[String] = lines.filter(_.price.isEmpty).map(_.priceKey).distinct
  def total: Option[BigDecimal] =
    if (unpriced.nonEmpty || currency.isEmpty) None else Some(lines.flatMap(_.cost).sum)

  /** The token of the DONE line: `UNPRICED` or `ESTIMATE:<currency>:<total, 6 decimals>`. */
  def token: String =
    total.fold("UNPRICED")(t =>
      s"ESTIMATE:${currency.get}:${t.setScale(6, RoundingMode.HALF_UP).bigDecimal.toPlainString}"
    )

  def toJson: ujson.Obj =
    ujson.Obj(
      "kind" -> "cost-estimate",
      "label" -> "ESTIMATE: counted quantities of this invocation times configured unit prices; not a bill",
      "status" -> (if (total.isDefined) "PRICED" else "UNPRICED"),
      "currency" -> currency.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "total" -> total.fold[ujson.Value](ujson.Null)(t => ujson.Str(CostEstimate.plain(t))),
      "unpriced" -> ujson.Arr.from(unpriced.map(ujson.Str(_))),
      "note" -> note,
      "lines" -> ujson.Arr.from(lines.map { l =>
        ujson.Obj(
          "item" -> l.item,
          "priceKey" -> l.priceKey,
          "quantity" -> CostEstimate.plain(l.quantity),
          "unit" -> l.unit,
          "per" -> CostEstimate.plain(l.per),
          "price" -> l.price.fold[ujson.Value](ujson.Null)(p => ujson.Str(CostEstimate.plain(p))),
          "cost" -> l.cost.fold[ujson.Value](ujson.Null)(c => ujson.Str(CostEstimate.plain(c)))
        )
      })
    )
}

object CostEstimate {

  /** Bytes per GB in the estimate (GiB, 2^30). */
  val BytesPerGb: BigDecimal = BigDecimal(1L << 30)

  def plain(d: BigDecimal): String =
    d.setScale(6, RoundingMode.HALF_UP).bigDecimal.stripTrailingZeros().toPlainString

  def line(
      pricing: Pricing,
      item: String,
      key: String,
      quantity: BigDecimal,
      unit: String,
      per: BigDecimal
  ): CostLine = CostLine(item, key, quantity, unit, per, pricing.price(key))
}
