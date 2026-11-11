package scholarchain.core

import java.time.Instant
import java.time.format.DateTimeParseException

import upickle.default.{macroRW, ReadWriter}

/** One validation failure. `path` is a JSON-path-like location such as `$.provenance.runId`. */
final case class ValidationError(path: String, code: ValidationCode, message: String)

object ValidationError {
  implicit val rw: ReadWriter[ValidationError] = macroRW
}

/**
 * Record validation. Decoding alone is not enough: uPickle maps a JSON `null` to a Scala `null` for
 * strings, collections, nested records, and vocabulary members, so every validator checks for nulls
 * before it checks values.
 */
trait Validator[A] {
  protected def check(a: A, path: String): Vector[ValidationError]

  /** Errors for `a` at `path`. A null value yields one MISSING_FIELD error. */
  final def errorsAt(a: A, path: String): Vector[ValidationError] =
    if (a.asInstanceOf[AnyRef] eq null)
      Vector(ValidationError(path, ValidationCode.MissingField, "value is missing or null"))
    else check(a, path)

  final def errors(a: A): Vector[ValidationError] = errorsAt(a, "$")
}

object Validator {
  def apply[A](implicit v: Validator[A]): Validator[A] = v

  def instance[A](f: (A, String) => Vector[ValidationError]): Validator[A] =
    new Validator[A] {
      protected def check(a: A, path: String): Vector[ValidationError] = f(a, path)
    }
}

/** Reusable, null-safe field checks. Each returns the errors it found (empty when valid). */
object Checks {
  type Errors = Vector[ValidationError]

  private val TokenPattern = "[A-Za-z0-9][A-Za-z0-9._:-]*".r.pattern

  val none: Errors = Vector.empty

  def error(path: String, code: ValidationCode, message: String): Errors =
    Vector(ValidationError(path, code, message))

  def when(condition: Boolean)(errors: => Errors): Errors = if (condition) errors else none

  def present(path: String, value: AnyRef): Errors =
    when(value eq null)(error(path, ValidationCode.MissingField, "value is missing or null"))

  def nonEmpty(path: String, value: String): Errors =
    if (value eq null) error(path, ValidationCode.MissingField, "value is missing or null")
    else when(value.trim.isEmpty)(error(path, ValidationCode.InvalidValue, "value is empty"))

  def optionalNonEmpty(path: String, value: Option[String]): Errors =
    if (value eq null) error(path, ValidationCode.MissingField, "value is missing or null")
    else value.fold(none)(v => nonEmpty(path, v))

  /** A query, claim, or similar runtime token: ASCII letters, digits, and `._:-` only. */
  def token(path: String, value: String): Errors =
    nonEmpty(path, value) match {
      case e if e.nonEmpty => e
      case _ =>
        when(!TokenPattern.matcher(value).matches())(
          error(path, ValidationCode.MalformedId, s"not a valid token: $value")
        )
    }

  def schemaVersion(path: String, actual: String, schema: SchemaVersions.Schema): Errors =
    if (actual eq null) error(path, ValidationCode.MissingField, "schemaVersion is missing")
    else
      when(!schema.accepted.contains(actual))(
        error(
          path,
          ValidationCode.UnsupportedSchemaVersion,
          s"${schema.recordType} schema version '$actual' is not supported; accepted: " +
            schema.accepted.toVector.sorted.mkString(", ")
        )
      )

  def stableId(path: String, id: String, namespaces: Vector[String]): Errors =
    if (id eq null) error(path, ValidationCode.MissingField, "ID is missing or null")
    else
      when(!StableId.isWellFormed(id, namespaces))(
        error(
          path,
          ValidationCode.MalformedId,
          s"'$id' is not a stable ID in namespace(s) ${namespaces.mkString(", ")}"
        )
      )

  def anyStableId(path: String, id: String): Errors = stableId(path, id, IdNamespace.all)

  def optionalStableId(path: String, id: Option[String], namespaces: Vector[String]): Errors =
    if (id eq null) error(path, ValidationCode.MissingField, "value is missing or null")
    else id.fold(none)(v => stableId(path, v, namespaces))

  /** Compares a stored ID with the ID recomputed from the record's own fields. */
  def recomputedId(path: String, stored: String, recomputed: Either[String, String]): Errors =
    recomputed match {
      case Left(reason) =>
        error(path, ValidationCode.IdMismatch, s"ID cannot be recomputed: $reason")
      case Right(expected) =>
        when(stored != expected)(
          error(path, ValidationCode.IdMismatch, s"stored ID '$stored' != recomputed '$expected'")
        )
    }

  def confidence(path: String, value: Double): Errors =
    when(value.isNaN || value < 0.0 || value > 1.0)(
      error(path, ValidationCode.ConfidenceOutOfRange, s"confidence $value is outside [0, 1]")
    )

  def finite(path: String, value: Double): Errors =
    when(value.isNaN || value.isInfinite)(
      error(path, ValidationCode.InvalidValue, s"$value is not a finite number")
    )

  def finiteNonNegative(path: String, value: Double): Errors =
    finite(path, value) match {
      case e if e.nonEmpty => e
      case _ =>
        when(value < 0.0)(error(path, ValidationCode.InvalidValue, s"$value is negative"))
    }

  def atLeast(path: String, value: Long, minimum: Long): Errors =
    when(value < minimum)(
      error(path, ValidationCode.InvalidValue, s"$value is below the minimum $minimum")
    )

  def window(path: String, w: TimeWindow): Errors =
    if (w eq null) error(path, ValidationCode.MissingField, "window is missing or null")
    else
      when(w.startYear > w.endYear)(
        error(
          path,
          ValidationCode.InvalidWindow,
          s"start year ${w.startYear} is after end year ${w.endYear}"
        )
      )

  /** Undirected pair rule: `a` sorts strictly before `b`; equal IDs are rejected. */
  def canonicalPair(path: String, a: String, b: String): Errors =
    when((a ne null) && (b ne null) && !CoauthorPair.isCanonical(a, b))(
      error(
        path,
        ValidationCode.NonCanonicalPair,
        if (a == b) s"self pair: $a" else s"'$a' must sort strictly before '$b'"
      )
    )

  def instant(path: String, value: String): Errors =
    nonEmpty(path, value) match {
      case e if e.nonEmpty => e
      case _ =>
        try { Instant.parse(value); none }
        catch {
          case _: DateTimeParseException =>
            error(path, ValidationCode.InvalidValue, s"not an ISO-8601 UTC instant: $value")
        }
    }

  def contentHash(path: String, value: Option[String]): Errors =
    if (value eq null) error(path, ValidationCode.MissingField, "value is missing or null")
    else
      value.fold(none)(h =>
        when(!Sha256.isContentHash(h))(
          error(path, ValidationCode.InvalidValue, "content hash must be sha256:<64 lowercase hex>")
        )
      )

  /** Validates every element; a null vector is MISSING_FIELD. */
  def each[A](path: String, items: Vector[A])(f: (A, String) => Errors): Errors =
    if (items eq null) error(path, ValidationCode.MissingField, "list is missing or null")
    else items.zipWithIndex.flatMap { case (item, i) => f(item, s"$path[$i]") }

  def nested[A](path: String, value: A)(implicit v: Validator[A]): Errors =
    v.errorsAt(value, path)

  /**
   * Elements in strictly ascending `String` order (so also distinct). A null element is reported by
   * the caller's element check, not here; a null list is MISSING_FIELD.
   */
  def strictlyAscending(path: String, items: Vector[String]): Errors =
    if (items eq null) error(path, ValidationCode.MissingField, "list is missing or null")
    else
      items
        .zip(items.drop(1))
        .zipWithIndex
        .collect {
          case ((a, b), i) if (a ne null) && (b ne null) && a.compareTo(b) >= 0 =>
            ValidationError(
              s"$path[${i + 1}]",
              ValidationCode.InvalidValue,
              if (a == b) s"duplicate element '$b'" else s"'$b' must sort after '$a'"
            )
        }

  def distinct(path: String, items: Vector[String]): Errors =
    when((items ne null) && items.distinct.size != items.size)(
      error(path, ValidationCode.InvalidValue, "list contains duplicates")
    )

  /** Provenance is mandatory: null is MISSING_PROVENANCE, otherwise its fields are validated. */
  def provenance(path: String, p: Provenance): Errors =
    if (p eq null) error(path, ValidationCode.MissingProvenance, "provenance is missing or null")
    else Provenance.validator.errorsAt(p, path)

  def stringMap(path: String, m: Map[String, String]): Errors =
    if (m eq null) error(path, ValidationCode.MissingField, "map is missing or null")
    else
      m.toVector.sortBy(_._1).flatMap { case (k, v) =>
        nonEmpty(s"$path.<key>", k) ++ present(s"$path.$k", v)
      }

  def numberMap(path: String, m: Map[String, Double]): Errors =
    if (m eq null) error(path, ValidationCode.MissingField, "map is missing or null")
    else
      m.toVector.sortBy(_._1).flatMap { case (k, v) =>
        nonEmpty(s"$path.<key>", k) ++ finite(s"$path.$k", v)
      }
}

/**
 * Codecs for string-keyed maps on the wire (`GraphNode.properties`, `GraphEdge.properties`,
 * `MatchDecision.features`). They write object keys in ascending `String` order, so the JSON text
 * does not depend on the Scala collection implementation (Scala 2.12 and Scala 3 iterate hash maps
 * in different orders). A JSON `null` reads as a null map, which the validators reject as
 * MISSING_FIELD. Records with map fields import these implicits so they take precedence over
 * uPickle's defaults.
 */
object SortedKeyCodecs {

  def sortedKeyMap[V](implicit valueRw: ReadWriter[V]): ReadWriter[Map[String, V]] =
    upickle.default
      .readwriter[ujson.Value]
      .bimap[Map[String, V]](
        m =>
          if (m eq null) ujson.Null
          else {
            val obj = ujson.Obj()
            m.toVector.sortBy(_._1).foreach { case (k, v) =>
              obj.value(k) = upickle.default.writeJs(v)
            }
            obj
          },
        {
          case ujson.Null => null
          case js =>
            js.obj.toVector.map { case (k, v) => k -> upickle.default.read[V](v) }.toMap
        }
      )

  implicit val stringMapRw: ReadWriter[Map[String, String]] = sortedKeyMap[String]
  implicit val doubleMapRw: ReadWriter[Map[String, Double]] = sortedKeyMap[Double]
  implicit val longMapRw: ReadWriter[Map[String, Long]] = sortedKeyMap[Long]
}

/**
 * JSON wire codec. `encode` writes the frozen wire form. `decode` parses and then validates, so a
 * successful decode always returns a valid record.
 */
object Wire {

  def encode[A](value: A)(implicit rw: ReadWriter[A]): String = upickle.default.write(value)

  /** Encodes only a valid record. */
  def encodeValid[A](
      value: A
  )(implicit rw: ReadWriter[A], v: Validator[A]): Either[Vector[ValidationError], String] =
    validate(value).map(encode(_))

  def decode[A](
      json: String
  )(implicit rw: ReadWriter[A], v: Validator[A]): Either[Vector[ValidationError], A] = {
    val parsed: Either[Vector[ValidationError], A] =
      try Right(upickle.default.read[A](json))
      catch {
        case e: Exception =>
          Left(
            Vector(
              ValidationError(
                "$",
                ValidationCode.DecodeFailure,
                s"${e.getClass.getSimpleName}: ${e.getMessage}"
              )
            )
          )
      }
    parsed.flatMap(a => validate(a))
  }

  def validate[A](value: A)(implicit v: Validator[A]): Either[Vector[ValidationError], A] = {
    val errors = v.errors(value)
    if (errors.isEmpty) Right(value) else Left(errors)
  }
}
