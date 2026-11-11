package scholarchain.storage.rows

import scholarchain.core.ExportColumn

/**
 * The Spark SQL column types (`DataType.simpleString`, as load manifests carry them) that the row
 * readers map to [[scholarchain.storage.ports.CellValue]]s. Every other type (maps, decimals,
 * dates, timestamps, binary) is refused, so a reader never guesses how a value was written.
 */
sealed trait SparkType {
  def simpleString: String
}

object SparkType {
  case object StringType extends SparkType {
    val simpleString = "string"
  }

  /** A whole-number type with its inclusive range. */
  final case class IntegralType(simpleString: String, min: Long, max: Long) extends SparkType

  final case class FractionalType(simpleString: String) extends SparkType

  case object BooleanType extends SparkType {
    val simpleString = "boolean"
  }

  final case class ArrayType(element: SparkType) extends SparkType {
    def simpleString: String = s"array<${element.simpleString}>"
  }

  /** Fields in declared order; names are distinct. */
  final case class StructType(fields: Vector[(String, SparkType)]) extends SparkType {
    def simpleString: String =
      fields.map { case (n, t) => s"$n:${t.simpleString}" }.mkString("struct<", ",", ">")
    def field(name: String): Option[SparkType] = fields.collectFirst { case (`name`, t) => t }
  }

  private val Primitives: Map[String, SparkType] = Map(
    "string" -> StringType,
    "tinyint" -> IntegralType("tinyint", Byte.MinValue.toLong, Byte.MaxValue.toLong),
    "smallint" -> IntegralType("smallint", Short.MinValue.toLong, Short.MaxValue.toLong),
    "int" -> IntegralType("int", Int.MinValue.toLong, Int.MaxValue.toLong),
    "bigint" -> IntegralType("bigint", Long.MinValue, Long.MaxValue),
    "float" -> FractionalType("float"),
    "double" -> FractionalType("double"),
    "boolean" -> BooleanType
  )

  final private class Failure(message: String) extends RuntimeException(message)

  /** Parses a `simpleString` type, or explains why it is not one the readers support. */
  def parse(text: String): Either[String, SparkType] =
    if (text == null) Left("no type")
    else {
      var i = 0
      def fail(why: String): Nothing = throw new Failure(s"type '$text' at offset $i: $why")
      def expect(c: Char): Unit =
        if (i < text.length && text.charAt(i) == c) i += 1 else fail(s"expected '$c'")
      def word(): String = {
        val start = i
        while (i < text.length && (text.charAt(i).isLetterOrDigit || text.charAt(i) == '_')) i += 1
        if (i == start) fail("expected a type or field name")
        text.substring(start, i)
      }
      def tpe(): SparkType =
        if (text.startsWith("struct<", i)) {
          i += "struct<".length
          val fields = Vector.newBuilder[(String, SparkType)]
          if (i < text.length && text.charAt(i) == '>') i += 1
          else {
            var more = true
            while (more) {
              val name = word()
              expect(':')
              fields += name -> tpe()
              if (i < text.length && text.charAt(i) == ',') i += 1
              else { expect('>'); more = false }
            }
          }
          val fs = fields.result()
          val names = fs.map(_._1)
          if (names.distinct.size != names.size) fail("duplicate struct field names")
          StructType(fs)
        } else if (text.startsWith("array<", i)) {
          i += "array<".length
          val element = tpe()
          expect('>')
          ArrayType(element)
        } else {
          val name = word()
          Primitives.getOrElse(name, fail(s"unsupported type '$name'"))
        }
      try {
        val t = tpe()
        if (i != text.length) fail("unexpected trailing text")
        Right(t)
      } catch { case f: Failure => Left(f.getMessage) }
    }

  /**
   * The type at a top-level column or a dotted path into a struct column of `columns`, or why the
   * path does not resolve (an unknown column, a field the struct type does not declare, or a step
   * into a non-struct type).
   */
  def resolve(columns: Vector[ExportColumn], path: String): Either[String, SparkType] = {
    val parts = path.split('.').toVector
    columns.find(c => (c ne null) && c.name == parts.head) match {
      case None => Left(s"column '${parts.head}' is not in the table's columns")
      case Some(c) =>
        parse(c.columnType)
          .flatMap { top =>
            parts.tail.foldLeft[Either[String, (SparkType, String)]](Right((top, parts.head))) {
              case (Right((s: StructType, at)), f) =>
                s.field(f) match {
                  case Some(t) => Right((t, s"$at.$f"))
                  case None =>
                    Left(s"struct column '$at' (${s.simpleString}) declares no field '$f'")
                }
              case (Right((other, at)), f) =>
                Left(s"'$at' is a ${other.simpleString}, not a struct, so it has no field '$f'")
              case (left, _) => left
            }
          }
          .map(_._1)
    }
  }
}
