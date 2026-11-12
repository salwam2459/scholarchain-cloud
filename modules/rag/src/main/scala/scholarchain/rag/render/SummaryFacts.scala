package scholarchain.rag.render

import scholarchain.storage.ports.CellValue

/** One evidence pointer of a semantic-summary fact: a cell of a Spark output table. */
final case class FactEvidence(table: String, window: String, key: String, column: String) {

  /**
   * The evidence reference quoted in rendered documents (`spark:<table>/<window>/<key>#<column>`).
   * It names one cell of one Spark output of the producing run; the runtime evidence stage turns it
   * into a core EvidenceItem by reading that cell from the deterministic store.
   */
  def ref: String = s"spark:$table/$window/$key#$column"
}

/** One fact of a semantic summary (Spark `facts` column, `spark-semantic-summary-v1`). */
final case class SummaryFact(
    name: String,
    value: String,
    untrustedText: Boolean,
    evidence: Vector[FactEvidence]
)

/**
 * Reads the `facts` content cell of a semantic-summary row, as the storage row source delivers it:
 * an array of structs `name: string, value: string, untrustedText: boolean, evidence:
 * array<struct<table, window, key, column, value>>`. Anything else refuses the row; nothing is
 * guessed or repaired.
 */
object SummaryFacts {

  private val Name = "[A-Za-z][A-Za-z0-9_]*(\\[[0-9]+\\])?(\\.[A-Za-z][A-Za-z0-9_]*)*".r

  def parse(content: CellValue): Either[String, Vector[SummaryFact]] = content match {
    case CellValue.Items(items) =>
      items.zipWithIndex
        .foldLeft[Either[String, Vector[SummaryFact]]](Right(Vector.empty)) {
          case (acc, (item, i)) => acc.flatMap(done => fact(item, i).map(done :+ _))
        }
        .flatMap { facts =>
          val dup = facts.groupBy(_.name).collect { case (n, fs) if fs.size > 1 => n }
          if (facts.isEmpty) Left("the summary has no facts")
          else if (dup.nonEmpty)
            Left(s"duplicate fact names: ${dup.toVector.sorted.mkString(", ")}")
          else Right(facts)
        }
    case CellValue.Null => Left("the facts cell is null")
    case other          => Left(s"the facts cell is not an array: ${kind(other)}")
  }

  private def fact(item: CellValue, i: Int): Either[String, SummaryFact] = item match {
    case CellValue.Struct(f) =>
      for {
        name <- text(f, "name", s"fact $i")
        _ <- if (Name.matches(name)) Right(()) else Left(s"fact $i: malformed name '$name'")
        value <- text(f, "value", s"fact $name")
        untrusted <- f.get("untrustedText") match {
          case Some(CellValue.Bool(b)) => Right(b)
          case other => Left(s"fact $name: untrustedText is not a boolean: ${other.map(kind)}")
        }
        evidence <- f.get("evidence") match {
          case Some(CellValue.Items(es)) =>
            es.foldLeft[Either[String, Vector[FactEvidence]]](Right(Vector.empty)) { (acc, e) =>
              acc.flatMap(done => evidenceOf(e, name).map(done :+ _))
            }
          case other => Left(s"fact $name: evidence is not an array: ${other.map(kind)}")
        }
        _ <- if (evidence.nonEmpty) Right(()) else Left(s"fact $name has no evidence")
      } yield SummaryFact(name, value, untrusted, evidence)
    case other => Left(s"fact $i is not a struct: ${kind(other)}")
  }

  private def evidenceOf(e: CellValue, factName: String): Either[String, FactEvidence] = e match {
    case CellValue.Struct(f) =>
      val where = s"fact $factName evidence"
      for {
        t <- token(f, "table", where)
        w <- token(f, "window", where)
        k <- token(f, "key", where)
        c <- token(f, "column", where)
      } yield FactEvidence(t, w, k, c)
    case other => Left(s"fact $factName: evidence entry is not a struct: ${kind(other)}")
  }

  private def text(f: Map[String, CellValue], k: String, where: String): Either[String, String] =
    f.get(k) match {
      case Some(CellValue.Text(s)) if s != null && s.nonEmpty => Right(s)
      case other => Left(s"$where: $k is missing or not text: ${other.map(kind)}")
    }

  /** A pointer part: non-empty text with no whitespace and no control character. */
  private def token(f: Map[String, CellValue], k: String, where: String): Either[String, String] =
    text(f, k, where).flatMap(s =>
      if (s.exists(c => Character.isWhitespace(c) || Character.isISOControl(c)))
        Left(s"$where: $k contains whitespace or a control character")
      else Right(s)
    )

  private def kind(v: CellValue): String = v match {
    case CellValue.Null        => "null"
    case _: CellValue.Text     => "text"
    case _: CellValue.Integral => "integer"
    case _: CellValue.Decimal  => "decimal"
    case _: CellValue.Bool     => "boolean"
    case _: CellValue.Struct   => "struct"
    case _: CellValue.Items    => "array"
  }
}
