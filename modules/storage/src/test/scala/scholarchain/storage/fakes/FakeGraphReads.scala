package scholarchain.storage.fakes

import scala.collection.mutable

import scholarchain.core.NodeType
import scholarchain.storage.graph._
import scholarchain.storage.ports._

/**
 * An [[OpenCypherExecutor]] that evaluates the `researcher-candidates-by-name` template over the
 * nodes of a [[FakeNeptune]] graph, with the template's semantics: RESEARCHER nodes whose `nameKey`
 * property equals `$nameKey`, ordered by ID, at most `$fetchLimit`, each RETURN alias the node
 * property of that name (`researcherId` is the node ID, `propertiesWindow` the `metricsWindow`
 * property, an absent property is null), numbers and booleans as JSON numbers and booleans. Any
 * other query text is refused, so a test cannot pass by sending unexpected text. Real Neptune
 * result typing is modelled, not verified.
 */
final class FakeGraphReads(graph: FakeNeptune, templates: ReadTemplates)
    extends OpenCypherExecutor {
  val calls: mutable.Buffer[(String, ujson.Obj)] = mutable.Buffer.empty

  def execute(query: String, parameters: ujson.Obj): Either[StorageError, ujson.Value] = {
    calls += ((query, parameters))
    if (!templates.all.get(ReadTemplates.CandidatesByName).exists(_.text == query))
      Left(StorageError.Permanent("execute", "the fake evaluates only the candidate template"))
    else {
      val key = parameters("nameKey").str
      val fetch = parameters("fetchLimit").num.toInt
      val rows = graph.nodes.values.toVector
        .filter(n =>
          n.nodeType == NodeType.Researcher &&
            n.properties.get("nameKey").contains(PropertyValue.Text(key))
        )
        .sortBy(_.id)
        .take(fetch)
        .map(n => ujson.Obj.from(ResearcherIdentityRows.Columns.map(c => c -> valueOf(n, c))))
      Right(ujson.Obj("results" -> ujson.Arr.from(rows)))
    }
  }

  private def valueOf(n: NodeRecord, column: String): ujson.Value =
    if (column == "researcherId") ujson.Str(n.id)
    else {
      val name =
        if (column == ResearcherIdentityRows.PropertiesWindow) GraphRecords.MetricsWindow
        else column
      n.properties.get(name) match {
        case None                           => ujson.Null
        case Some(PropertyValue.Text(s))    => ujson.Str(s)
        case Some(PropertyValue.Int32(x))   => ujson.Num(x.toDouble)
        case Some(PropertyValue.Int64(x))   => ujson.Num(x.toDouble)
        case Some(PropertyValue.Float64(x)) => ujson.Num(x)
        case Some(PropertyValue.Bool(x))    => ujson.Bool(x)
      }
    }
}
