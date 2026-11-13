package scholarchain.storage.serving

import scala.util.Try

import scholarchain.core._
import scholarchain.storage.items.{Attr, ItemProvenance, TableDefinition}
import scholarchain.storage.ports._
import scholarchain.storage.serving.ServingTables._

/**
 * Spark serving rows to DynamoDB items (loader side).
 *
 * Item layout (schema `serving-row-item-v1`): `pk`, `sk`, `schemaVersion`, `itemKind`,
 * `exportTable` (the Spark table), the normalized provenance (`sourceDataset`, `sourceRecordId`,
 * `snapshot`, `runId`, `producer`, `policyVersion` when present, `provenanceSchemaVersion`,
 * `provenanceDerivedFrom` as a JSON array string), `contentSha256` (added by the conditional
 * writer), and every other Spark column under its own name:
 *
 *   - string as S, integers as N (exact), boolean as BOOL;
 *   - double as N holding the shortest decimal that reads back as the same double
 *     (`Double.toString`, plain notation), so the stored number round-trips exactly; NaN,
 *     infinities, and magnitudes outside DynamoDB's number range are refused;
 *   - a null cell is no attribute (decoders treat an absent attribute as null).
 *
 * The provenance columns themselves (flat `<prefix>provenance*` or the `provenance` struct) are not
 * copied: both forms decode to the same normalized attributes, so readers decode one form.
 */
object ServingCodec {

  /** Spark SQL types a copied column may have. */
  val ScalarTypes: Set[String] =
    Set("string", "tinyint", "smallint", "int", "bigint", "float", "double", "boolean")

  /**
   * DynamoDB's number range (UNVERIFIED in this phase, see the storage README): magnitudes from
   * 1E-130 to below 1E126.
   */
  private val MinMagnitude = new java.math.BigDecimal("1E-130")
  private val MaxMagnitude = new java.math.BigDecimal("1E126")

  private def typeOk(t: String, accepted: Set[String]): Boolean =
    accepted.contains(t) || (accepted.contains("struct") && t.startsWith("struct<"))

  /** Why a manifest table cannot be served as `t`, or empty. Whole-mapping problems. */
  def mappingProblems(t: ServedTable, table: ExportTable): Vector[String] = {
    val types = table.columns.map(c => c.name -> c.columnType).toMap
    val missing = t.required.collect {
      case (c, accepted) if !types.get(c).exists(typeOk(_, accepted)) =>
        s"$c (${types.getOrElse(c, "absent")}, expected ${accepted.toVector.sorted.mkString("/")})"
    }
    val provenance = provenanceColumns(t.provenance)
    val copied = table.columns.filterNot(c => provenance.contains(c.name))
    val reserved = copied.collect { case c if Reserved.contains(c.name) => c.name }
    val nonScalar = copied.collect {
      case c if !ScalarTypes.contains(c.columnType) => s"${c.name} (${c.columnType})"
    }
    (if (table.partitionColumn != Window)
       Vector(s"partition column is '${table.partitionColumn}', expected '$Window'")
     else Vector.empty) ++
      (if (missing.nonEmpty) Vector(s"columns missing or mistyped: ${missing.mkString(", ")}")
       else Vector.empty) ++
      (if (reserved.nonEmpty) Vector(s"columns use reserved names: ${reserved.mkString(", ")}")
       else Vector.empty) ++
      (if (nonScalar.nonEmpty) Vector(s"columns are not scalar: ${nonScalar.mkString(", ")}")
       else Vector.empty)
  }

  /** The row's provenance (either form), validated by core, or why not. */
  def provenanceOf(form: ProvenanceForm, row: ExportRow): Either[String, Provenance] = {
    def text(c: CellValue, at: String): Either[String, String] = c match {
      case CellValue.Text(s) if s != null && s.trim.nonEmpty => Right(s)
      case _                                                 => Left(s"$at is null or blank")
    }
    def optText(c: CellValue, at: String): Either[String, Option[String]] = c match {
      case CellValue.Null => Right(None)
      case other          => text(other, at).map(Some(_))
    }
    val parts: Either[String, (Vector[CellValue], String)] = form match {
      case ProvenanceForm.Flat(p) =>
        Right((FlatProvenanceColumns.map { case (_, c) => row.at(p + c) }, p + "provenance"))
      case ProvenanceForm.Struct(col) =>
        row.at(col) match {
          case CellValue.Struct(fs) =>
            Right(
              (FlatProvenanceColumns.map { case (f, _) => fs.getOrElse(f, CellValue.Null) }, col)
            )
          case _ => Left(s"$col is not a struct")
        }
    }
    parts.flatMap { case (v, at) =>
      val derived: Either[String, Vector[String]] = (form, v(7)) match {
        case (ProvenanceForm.Flat(_), c) =>
          text(c, s"$at.derivedFrom").flatMap(stringArray(_, s"$at.derivedFrom"))
        case (_, CellValue.Items(xs)) =>
          traverse(xs.zipWithIndex) {
            case (CellValue.Text(s), _) => Right(s)
            case (_, i)                 => Left(s"$at.derivedFrom[$i] is not a string")
          }
        case _ => Left(s"$at.derivedFrom is not an array")
      }
      for {
        schema <- text(v(0), s"$at.schemaVersion")
        dsText <- text(v(1), s"$at.sourceDataset")
        ds <- SourceType.fromWire(dsText).toRight(s"$at.sourceDataset '$dsText' is unknown")
        record <- text(v(2), s"$at.sourceRecordId")
        snapshot <- text(v(3), s"$at.snapshot")
        run <- text(v(4), s"$at.runId")
        producer <- text(v(5), s"$at.producer")
        policy <- optText(v(6), s"$at.policyVersion")
        d <- derived
        p = Provenance(schema, ds, record, snapshot, run, producer, policy, d)
        errors = Provenance.validator.errors(p)
        _ <- check(
          errors.isEmpty,
          s"$at: ${errors.map(e => s"${e.path} ${e.message}").mkString("; ")}"
        )
      } yield p
    }
  }

  /** The normalized provenance attributes of `p`. */
  def provenanceAttributes(p: Provenance): Map[String, AttributeValue] =
    ItemProvenance.fromCore(p).attributes ++ Map(
      ProvenanceSchemaVersion -> AttributeValue.S(p.schemaVersion),
      ProvenanceDerivedFrom -> AttributeValue.S(
        ujson.write(ujson.Arr.from(p.derivedFrom.map(ujson.Str(_))))
      )
    )

  /** A double as the exact decimal DynamoDB can hold, or why it cannot. */
  def decimal(d: Double): Either[String, String] =
    if (d.isNaN || d.isInfinite) Left(s"$d is not finite")
    else if (d == 0.0) Right("0")
    else {
      val bd = new java.math.BigDecimal(java.lang.Double.toString(d))
      val abs = bd.abs()
      if (abs.compareTo(MinMagnitude) < 0 || abs.compareTo(MaxMagnitude) >= 0)
        Left(s"$d is outside the store's number range")
      else Right(bd.stripTrailingZeros().toPlainString)
    }

  /** One cell as an attribute (None for null), or why it cannot be stored. */
  def attribute(c: CellValue): Either[String, Option[AttributeValue]] = c match {
    case CellValue.Null        => Right(None)
    case CellValue.Text(s)     => Right(Some(AttributeValue.S(s)))
    case CellValue.Integral(n) => Right(Some(AttributeValue.long(n)))
    case CellValue.Bool(b)     => Right(Some(AttributeValue.Bool(b)))
    case CellValue.Decimal(d)  => decimal(d).map(s => Some(AttributeValue.N(s)))
    case _: CellValue.Struct   => Left("a struct value cannot be stored")
    case _: CellValue.Items    => Left("an array value cannot be stored")
  }

  /**
   * The items of one row of `t` in `window` for run `runId`, or a reject reason. The row's `window`
   * must equal the partition window and its provenance run ID the manifest's run ID.
   */
  def items(
      t: ServedTable,
      table: ExportTable,
      runId: String,
      window: String,
      row: ExportRow
  ): Either[(RejectReason, String), Vector[(TableDefinition, Item)]] = {
    val provenanceCols = provenanceColumns(t.provenance)
    val copied = table.columns.map(_.name).filterNot(provenanceCols.contains)
    val invalid = (s: String) => (RejectReason.InvalidRecord, s)
    for {
      _ <- (row.at(Window) match {
        case CellValue.Text(w) if w == window => Right(())
        case _ => Left(s"$Window is not the partition window $window")
      }).left.map(invalid)
      p <- provenanceOf(t.provenance, row).left.map(e => (RejectReason.InvalidMetadata, e))
      _ <- check(
        p.runId == runId,
        s"provenance run ID ${p.runId} is not the manifest's $runId"
      ).left
        .map(e => (RejectReason.InvalidMetadata, e))
      cells <- traverse(copied)(c =>
        attribute(row.at(c)).map(v => v.map(c -> _)).left.map(e => s"$c: $e")
      ).left.map(invalid)
      base = cells.flatten.toMap ++ provenanceAttributes(p) ++ Map(
        Attr.SchemaVersion -> AttributeValue.S(ItemSchemaVersion),
        SourceTable -> AttributeValue.S(t.sparkTable)
      )
      keyed <- traverse(t.projections)(pr =>
        pr.key(runId, window, row).map { case (pk, sk) =>
          pr.table -> Item(
            base ++ Map(
              Pk -> AttributeValue.S(pk),
              Sk -> AttributeValue.S(sk),
              ItemKind -> AttributeValue.S(pr.kind)
            )
          )
        }
      ).left.map(e => (RejectReason.InvalidKey, e))
    } yield keyed
  }

  /** The content attributes of a serving item: every attribute except the content hash. */
  def contentNames(item: Item): Set[String] = item.attributes.keySet - Attr.ContentSha256

  def stringArray(s: String, at: String): Either[String, Vector[String]] =
    Try(ujson.read(s)).toEither.left
      .map(_ => s"$at is not JSON")
      .flatMap {
        case ujson.Arr(xs) =>
          traverse(xs.toVector.zipWithIndex) {
            case (ujson.Str(x), _) => Right(x)
            case (_, i)            => Left(s"$at[$i] is not a string")
          }
        case _ => Left(s"$at is not a JSON array")
      }

  def check(ok: Boolean, why: => String): Either[String, Unit] = if (ok) Right(()) else Left(why)

  def traverse[A, B](xs: Vector[A])(f: A => Either[String, B]): Either[String, Vector[B]] =
    xs.foldLeft[Either[String, Vector[B]]](Right(Vector.empty)) { (acc, x) =>
      acc.flatMap(bs => f(x).map(bs :+ _))
    }
}

/**
 * Typed access to the attributes of one stored item, with fail-closed decoding: a required
 * attribute that is absent or of the wrong type is a reason string.
 */
final class ItemFields(item: Item) {
  import ServingCodec.check

  def str(n: String): Either[String, String] = item.attributes.get(n) match {
    case Some(AttributeValue.S(s)) if s.trim.nonEmpty => Right(s)
    case Some(AttributeValue.S(_))                    => Left(s"$n is blank")
    case Some(_)                                      => Left(s"$n is not a string")
    case None                                         => Left(s"$n is missing")
  }

  def optStr(n: String): Either[String, Option[String]] =
    item.attributes.get(n) match {
      case None                      => Right(None)
      case Some(AttributeValue.S(s)) => Right(Some(s))
      case Some(_)                   => Left(s"$n is not a string")
    }

  def long(n: String): Either[String, Long] = item.attributes.get(n) match {
    case Some(AttributeValue.N(v)) =>
      v.toLongOption.toRight(s"$n is not an integer: $v")
    case Some(_) => Left(s"$n is not a number")
    case None    => Left(s"$n is missing")
  }

  def count(n: String): Either[String, Long] =
    long(n).flatMap(x => check(x >= 0, s"$n is negative").map(_ => x))

  def int(n: String): Either[String, Int] =
    long(n).flatMap(x => if (x.isValidInt) Right(x.toInt) else Left(s"$n exceeds an int"))

  def optLong(n: String): Either[String, Option[Long]] =
    if (!item.attributes.contains(n)) Right(None) else long(n).map(Some(_))

  def dbl(n: String): Either[String, Double] = item.attributes.get(n) match {
    case Some(AttributeValue.N(v)) =>
      Try(new java.math.BigDecimal(v).doubleValue()).toOption
        .filter(d => !d.isNaN && !d.isInfinite)
        .toRight(s"$n is not a finite number: $v")
    case Some(_) => Left(s"$n is not a number")
    case None    => Left(s"$n is missing")
  }

  def optDbl(n: String): Either[String, Option[Double]] =
    if (!item.attributes.contains(n)) Right(None) else dbl(n).map(Some(_))

  def bool(n: String): Either[String, Boolean] = item.attributes.get(n) match {
    case Some(AttributeValue.Bool(b)) => Right(b)
    case Some(_)                      => Left(s"$n is not a boolean")
    case None                         => Left(s"$n is missing")
  }

  /** The normalized provenance attributes as a validated core Provenance. */
  def provenance: Either[String, Provenance] =
    for {
      p <- ItemProvenance.decode(item)
      schema <- str(ServingTables.ProvenanceSchemaVersion)
      derivedText <- str(ServingTables.ProvenanceDerivedFrom)
      derived <- ServingCodec.stringArray(derivedText, ServingTables.ProvenanceDerivedFrom)
      core = Provenance(
        schema,
        p.sourceDataset,
        p.sourceRecordId,
        p.snapshot,
        p.runId,
        p.producer,
        p.policyVersion,
        derived
      )
      errors = Provenance.validator.errors(core)
      _ <- check(
        errors.isEmpty,
        s"provenance: ${errors.map(e => s"${e.path} ${e.message}").mkString("; ")}"
      )
    } yield core
}
