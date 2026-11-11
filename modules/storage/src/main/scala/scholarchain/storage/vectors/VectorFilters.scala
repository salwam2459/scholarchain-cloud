package scholarchain.storage.vectors

import scholarchain.core.{SourceType, TimeWindow}
import scholarchain.storage.ports.{MetadataCondition, MetadataValue}
import scholarchain.storage.ports.MetadataCondition._

/**
 * The typed metadata-filter builder. Each method builds a condition on one filterable key of
 * [[VectorMetadataSchema]]; [[VectorFilters.render]] turns a condition into the S3 Vectors filter
 * syntax (a JSON object) and is the only way a filter reaches the store, so no caller text is ever
 * spliced into a filter.
 *
 * Operators used: `$eq` (string keys), `$in` (string and string-list keys; on a list key a vector
 * matches when any element is in the given values), `$gte` and `$lte` (number keys), and `$and`.
 */
object VectorFilters {
  import VectorMetadataSchema._

  def documentType(t: String): MetadataCondition = Equals(DocType, MetadataValue.Str(t))
  def subject(id: String): MetadataCondition = Equals(SubjectId, MetadataValue.Str(id))
  def researcher(ids: String*): MetadataCondition = AnyOf(ResearcherIds, ids.toVector)
  def community(ids: String*): MetadataCondition = AnyOf(CommunityIds, ids.toVector)
  def topic(ids: String*): MetadataCondition = AnyOf(TopicIds, ids.toVector)
  def institution(ids: String*): MetadataCondition = AnyOf(InstitutionIds, ids.toVector)
  def source(sources: SourceType*): MetadataCondition = AnyOf(Sources, sources.toVector.map(_.wire))

  /** Summary windows that lie inside `w` (start >= w.start and end <= w.end). */
  def windowWithin(w: TimeWindow): MetadataCondition =
    AllOf(Vector(AtLeast(WindowStart, w.startYear.toLong), AtMost(WindowEnd, w.endYear.toLong)))

  /** Summary windows that share at least one year with `w`. */
  def windowOverlapping(w: TimeWindow): MetadataCondition =
    AllOf(Vector(AtMost(WindowStart, w.endYear.toLong), AtLeast(WindowEnd, w.startYear.toLong)))

  def all(conditions: MetadataCondition*): MetadataCondition = AllOf(conditions.toVector)

  /**
   * Renders a condition. Refused: a key that is not filterable, an operator that does not fit the
   * key's type, an empty or oversized value list (`maxListValues`), an empty or blank value, and an
   * empty conjunction. Nested conjunctions are flattened; a single condition renders without
   * `$and`.
   */
  def render(condition: MetadataCondition, maxListValues: Int): Either[String, ujson.Obj] = {
    def flatten(c: MetadataCondition): Vector[MetadataCondition] = c match {
      case AllOf(cs) => cs.flatMap(flatten)
      case other     => Vector(other)
    }
    def one(c: MetadataCondition): Either[String, ujson.Obj] = c match {
      case Equals(k, MetadataValue.Str(v)) if StringKeys.contains(k) =>
        nonBlank(k, v).map(t => ujson.Obj(k -> ujson.Obj("$eq" -> t)))
      case Equals(k, v) =>
        Left(s"$k: $$eq is supported only for a string value of $StringKeysText, got $v")
      case AnyOf(k, vs) if StringKeys.contains(k) || ListKeys.contains(k) =>
        if (vs.isEmpty) Left(s"$k: $$in needs at least one value")
        else if (vs.size > maxListValues)
          Left(s"$k: ${vs.size} values, above max-list-values $maxListValues")
        else
          vs.foldLeft[Either[String, Vector[String]]](Right(Vector.empty)) { (acc, v) =>
            acc.flatMap(a => nonBlank(k, v).map(a :+ _))
          }.map(ts =>
            ujson.Obj(k -> ujson.Obj("$in" -> ujson.Arr.from(ts.distinct.map(ujson.Str(_)))))
          )
      case AnyOf(k, _) => Left(s"$k: $$in is not supported for this key")
      case AtLeast(k, n) if NumberKeys.contains(k) =>
        Right(ujson.Obj(k -> ujson.Obj("$gte" -> ujson.Num(n.toDouble))))
      case AtMost(k, n) if NumberKeys.contains(k) =>
        Right(ujson.Obj(k -> ujson.Obj("$lte" -> ujson.Num(n.toDouble))))
      case AtLeast(k, _) => Left(s"$k: $$gte is supported only for $NumberKeysText")
      case AtMost(k, _)  => Left(s"$k: $$lte is supported only for $NumberKeysText")
      case AllOf(_)      => Left("nested conjunction") // flattened before
    }
    val parts = flatten(condition)
    if (parts.isEmpty) Left("an empty conjunction is not a filter")
    else
      parts
        .foldLeft[Either[String, Vector[ujson.Obj]]](Right(Vector.empty)) { (acc, c) =>
          acc.flatMap(a => one(c).map(a :+ _))
        }
        .map {
          case Vector(single) => single
          case many           => ujson.Obj("$and" -> ujson.Arr.from(many))
        }
  }

  private val StringKeysText = StringKeys.toVector.sorted.mkString(", ")
  private val NumberKeysText = NumberKeys.toVector.sorted.mkString(", ")

  private def nonBlank(k: String, v: String): Either[String, String] =
    if (v == null || v.trim.isEmpty) Left(s"$k: empty filter value")
    else if (v.exists(Character.isISOControl(_))) Left(s"$k: filter value has a control character")
    else Right(v)
}
