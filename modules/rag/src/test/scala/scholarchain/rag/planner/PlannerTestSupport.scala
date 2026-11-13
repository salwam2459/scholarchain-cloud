package scholarchain.rag.planner

/** Proposal JSON builders for scripted model replies. */
object PlannerTestSupport {

  def window(a: Int, b: Int): ujson.Obj = ujson.Obj("startYear" -> a, "endYear" -> b)

  def proposal(
      intents: Seq[String],
      names: Seq[String] = Nil,
      window: Option[ujson.Value] = None,
      comparison: Seq[ujson.Value] = Nil,
      topics: Seq[String] = Nil,
      venues: Seq[String] = Nil,
      institutions: Seq[String] = Nil,
      metric: Option[String] = None
  ): ujson.Obj = {
    def arr(v: Seq[String]) = ujson.Arr.from(v.map(ujson.Str(_)))
    ujson.Obj(
      "schemaVersion" -> PlanProposal.SchemaVersion,
      "intents" -> arr(intents),
      "researcherNames" -> arr(names),
      "window" -> window.getOrElse(ujson.Null),
      "comparisonWindows" -> ujson.Arr.from(comparison),
      "topics" -> arr(topics),
      "venues" -> arr(venues),
      "institutions" -> arr(institutions),
      "rankingMetric" -> metric.fold[ujson.Value](ujson.Null)(ujson.Str(_))
    )
  }

  def text(o: ujson.Obj): String = ujson.write(o)

  /** The same object with one member changed, removed (value None), or added. */
  def edit(o: ujson.Obj, member: String, value: Option[ujson.Value]): String = {
    val c = ujson.Obj.from(o.value.toSeq)
    value match {
      case Some(v) => c(member) = v
      case None    => c.value.remove(member)
    }
    ujson.write(c)
  }
}
