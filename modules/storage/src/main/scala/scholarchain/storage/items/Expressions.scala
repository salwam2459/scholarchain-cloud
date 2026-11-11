package scholarchain.storage.items

import scholarchain.storage.ports.{AttributeValue, Condition, KeySchema}

/**
 * A DynamoDB expression with its placeholder maps. Attribute names and values never appear in the
 * expression text: names are `#<prefix><n>` and values `:<prefix><n>` placeholders, so record
 * content cannot change the meaning of an expression.
 */
final case class RenderedExpression(
    expression: String,
    names: Map[String, String],
    values: Map[String, AttributeValue]
)

/** Renders the port's conditions, updates, and key conditions to DynamoDB expressions. */
object Expressions {

  def condition(c: Condition): RenderedExpression = {
    var n = 0
    val names = Map.newBuilder[String, String]
    val values = Map.newBuilder[String, AttributeValue]
    def name(a: String): String = { val p = s"#c$n"; n += 1; names += p -> a; p }
    def value(v: AttributeValue): String = { val p = s":c$n"; n += 1; values += p -> v; p }
    def go(c: Condition): String = c match {
      case Condition.AttributeNotExists(a) => s"attribute_not_exists(${name(a)})"
      case Condition.AttributeExists(a)    => s"attribute_exists(${name(a)})"
      case Condition.Equals(a, v) =>
        val np = name(a)
        s"$np = ${value(v)}"
      case Condition.And(l, r) => s"(${go(l)}) AND (${go(r)})"
    }
    val text = go(c)
    RenderedExpression(text, names.result(), values.result())
  }

  /** `SET #u0 = :u0, ...` in ascending attribute-name order. */
  def update(set: Map[String, AttributeValue]): RenderedExpression = {
    val entries = set.toVector.sortBy(_._1).zipWithIndex
    RenderedExpression(
      "SET " + entries.map { case (_, i) => s"#u$i = :u$i" }.mkString(", "),
      entries.map { case ((a, _), i) => s"#u$i" -> a }.toMap,
      entries.map { case ((_, v), i) => s":u$i" -> v }.toMap
    )
  }

  /** `#k0 = :k0`, plus `AND begins_with(#k1, :k1)` when a sort-key prefix is given. */
  def keyCondition(
      schema: KeySchema,
      partitionValue: String,
      sortPrefix: Option[String]
  ): RenderedExpression =
    sortPrefix match {
      case None =>
        RenderedExpression(
          "#k0 = :k0",
          Map("#k0" -> schema.partitionKey),
          Map(":k0" -> AttributeValue.S(partitionValue))
        )
      case Some(p) =>
        RenderedExpression(
          "#k0 = :k0 AND begins_with(#k1, :k1)",
          Map("#k0" -> schema.partitionKey, "#k1" -> schema.sortKey),
          Map(":k0" -> AttributeValue.S(partitionValue), ":k1" -> AttributeValue.S(p))
        )
    }

  /** Joins two expressions' placeholder maps (their placeholder prefixes must differ). */
  def placeholders(
      parts: RenderedExpression*
  ): (Map[String, String], Map[String, AttributeValue]) =
    (parts.flatMap(_.names).toMap, parts.flatMap(_.values).toMap)
}
