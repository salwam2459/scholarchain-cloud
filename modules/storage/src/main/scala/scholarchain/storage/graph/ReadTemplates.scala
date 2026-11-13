package scholarchain.storage.graph

import scholarchain.core.{IdNamespace, StableId, TimeWindow}
import scholarchain.storage.config.NeptuneSettings
import scholarchain.storage.ports._

/**
 * Refuses openCypher text that could write. Applied to every template when the allowlist is built
 * (so a mutating template can never be registered) and again before every execution.
 *
 * The check is lexical and conservative: string literals, backtick-quoted names, and comments are
 * blanked out, then any remaining word that is a write or procedure keyword (CREATE, MERGE, SET,
 * DELETE, DETACH, REMOVE, DROP, LOAD, CALL, FOREACH, plus PERIODIC and COMMIT) refuses the text.
 * CALL is refused as a whole because procedure calls can write and none is needed for reads. More
 * than one statement (`;`) is refused, and the text must start with MATCH, OPTIONAL MATCH, WITH,
 * UNWIND, or RETURN. A false refusal of a read is acceptable; a false acceptance is not, so text
 * whose tokenization lexers could disagree on (see `blankLiterals`) is refused.
 */
object CypherGuard {
  val ForbiddenKeywords: Set[String] = Set(
    "CREATE",
    "MERGE",
    "SET",
    "DELETE",
    "DETACH",
    "REMOVE",
    "DROP",
    "LOAD",
    "CALL",
    "FOREACH",
    "PERIODIC",
    "COMMIT"
  )
  private val Starts = Set("MATCH", "OPTIONAL", "WITH", "UNWIND", "RETURN")
  private val Word = "[A-Za-z_][A-Za-z0-9_]*".r

  def readOnly(text: String): Either[String, Unit] =
    if (text == null || text.trim.isEmpty) Left("empty query")
    else
      blankLiterals(text).flatMap { code =>
        val words = Word.findAllIn(code).map(_.toUpperCase(java.util.Locale.ROOT)).toVector
        val forbidden = words.filter(ForbiddenKeywords.contains).distinct
        if (forbidden.nonEmpty) Left(s"mutating or procedure clause: ${forbidden.mkString(", ")}")
        else if (code.contains(';')) Left("more than one statement")
        else if (!words.headOption.exists(Starts.contains))
          Left(s"a read query starts with ${Starts.toVector.sorted.mkString(", ")}")
        else Right(())
      }

  /**
   * Characters refused anywhere in the text, because lexers disagree on them and a disagreement on
   * where a comment or literal ends can hide code: every control character except tab, LF, and CR
   * (this includes NUL and NEL, U+0085), and the Unicode line and paragraph separators U+2028 and
   * U+2029. Whether one of them ends a `//` comment differs between lexers, and either answer by
   * the guard can be the wrong one (ending early lets a later quote open a literal the database
   * never sees; ending late hides code), so the only safe answer is to refuse the text.
   */
  def ambiguousChar(c: Char): Boolean =
    (Character.isISOControl(c) && c != '\t' && c != '\n' && c != '\r') ||
      c == ' ' || c == ' '

  /** The escapes the openCypher grammar defines after `\` in a string literal (besides u and U). */
  private val SimpleEscapes = Set('\\', '\'', '"', 'b', 'B', 'f', 'F', 'n', 'N', 'r', 'R', 't', 'T')

  /**
   * The text with string literals, backtick names, and comments replaced by spaces, following the
   * openCypher lexical grammar, or why the text is refused. Fail closed: wherever lexers could
   * disagree on a token boundary, the text is refused rather than guessed.
   *
   *   - A `//` comment ends at CR or LF (the grammar's `~[\r\n]*`).
   *   - A block comment does not nest and must be closed; a block comment that contains `/ *` is
   *     refused (nesting lexers would end it at a different place).
   *   - A string literal (`'` or `"`) accepts only the grammar's escapes (`\\ \' \" \b \f \n \r
   *     \t`, `\u` with 4 hex digits, `\U` with 8); any other escape, an unterminated literal, or a
   *     quote directly after the closing quote (the doubled-quote escape some lexers accept and
   *     others do not) is refused.
   *   - A backtick name ends at a single backtick; a doubled backtick is an escaped backtick and a
   *     backslash is an ordinary character (the grammar's EscapedSymbolicName).
   *   - Outside literals and comments only ASCII is accepted, so no Unicode case folding (such as
   *     U+017F folding to `S`) or exotic whitespace can form a keyword the word scan does not see.
   *   - [[ambiguousChar]] characters are refused anywhere.
   */
  private def blankLiterals(text: String): Either[String, String] = {
    val n = text.length
    val bad = text.indexWhere(ambiguousChar)
    if (bad >= 0)
      Left(f"ambiguous character U+${text.charAt(bad).toInt}%04X at $bad")
    else {
      val out = new StringBuilder
      var i = 0
      var error: Option[String] = None
      while (i < n && error.isEmpty) {
        val c = text.charAt(i)
        if (c == '\'' || c == '"') {
          stringEnd(text, i + 1, c) match {
            case Left(e) => error = Some(s"$e (literal starting at $i)")
            case Right(end) if end + 1 < n && text.charAt(end + 1) == c =>
              error = Some(s"doubled quote at ${end + 1} is ambiguous")
            case Right(end) => out.append(" " * (end - i + 1)); i = end + 1
          }
        } else if (c == '`') {
          val end = backtickEnd(text, i + 1)
          if (end < 0) error = Some(s"unterminated name starting at $i")
          else { out.append(" " * (end - i + 1)); i = end + 1 }
        } else if (c == '/' && i + 1 < n && text.charAt(i + 1) == '/') {
          var end = i + 2
          while (end < n && text.charAt(end) != '\n' && text.charAt(end) != '\r') end += 1
          out.append(" " * (end - i)); i = end
        } else if (c == '/' && i + 1 < n && text.charAt(i + 1) == '*') {
          val end = text.indexOf("*/", i + 2)
          if (end < 0) error = Some(s"unterminated comment starting at $i")
          else if (text.substring(i + 2, end).contains("/*"))
            error = Some(s"nested block comment starting at $i is ambiguous")
          else { out.append(" " * (end + 2 - i)); i = end + 2 }
        } else if (c > '~') {
          error = Some(f"non-ASCII character U+${c.toInt}%04X outside a literal at $i")
        } else { out.append(c); i += 1 }
      }
      error.toLeft(out.toString)
    }
  }

  /** The index of the quote that closes a string literal opened before `from`, or why not. */
  private def stringEnd(text: String, from: Int, quote: Char): Either[String, Int] = {
    var i = from
    var result: Option[Either[String, Int]] = None
    while (result.isEmpty && i < text.length) {
      val c = text.charAt(i)
      if (c == '\\') {
        if (i + 1 >= text.length) result = Some(Left("unterminated literal"))
        else {
          val e = text.charAt(i + 1)
          if (SimpleEscapes.contains(e)) i += 2
          else if (e == 'u' && hexDigits(text, i + 2, 4)) i += 6
          else if (e == 'U' && hexDigits(text, i + 2, 8)) i += 10
          else result = Some(Left(s"unsupported escape at $i"))
        }
      } else if (c == quote) result = Some(Right(i))
      else i += 1
    }
    result.getOrElse(Left("unterminated literal"))
  }

  private def hexDigits(text: String, from: Int, count: Int): Boolean =
    from + count <= text.length &&
      (from until from + count).forall(j =>
        Character.digit(text.charAt(j), 16) >= 0 && text.charAt(j) < 0x80
      )

  /** The index of the backtick that closes a name opened before `from`, or -1. */
  private def backtickEnd(text: String, from: Int): Int = {
    var i = from
    var end = -1
    while (end < 0 && i < text.length) {
      if (text.charAt(i) == '`') {
        if (i + 1 < text.length && text.charAt(i + 1) == '`') i += 2 else end = i
      } else i += 1
    }
    end
  }
}

/** The kind of a template parameter, with the check its values must pass. */
sealed trait ParamKind

object ParamKind {

  /** A core stable ID in one of the namespaces. */
  final case class StableIdOf(namespaces: Vector[String]) extends ParamKind

  /** A canonical `YYYY-YYYY` window. */
  case object Window extends ParamKind

  /** A result limit, 1 to the configured `max-result-limit`. */
  case object Limit extends ParamKind

  /**
   * A fetch limit for a read that reports truncation: one more than a result limit, so 2 to the
   * configured `max-result-limit` + 1. The store returns at most this many rows; the typed read
   * keeps `fetchLimit - 1` and reports `truncated` when the extra row came back.
   */
  case object FetchLimit extends ParamKind

  /**
   * A positive integer count (1 to 2^53 - 1, so it travels exactly as a JSON number), for example
   * the joint publication count of a keyset cursor. It bounds nothing, so it is not a limit.
   */
  case object Count extends ParamKind

  /**
   * A researcher name key (core `TextNormalization.normalizeName` output form, see
   * [[scholarchain.storage.ports.NameKeyParam]]) of at most `maxBytes` UTF-8 bytes. The bound is
   * the configured `max-property-value-bytes`: the loader refuses any longer property value, so a
   * longer key cannot match a stored one.
   */
  final case class NameKey(maxBytes: Int) extends ParamKind
}

/**
 * One allowlisted read template. `text` is fixed when the allowlist is built; values only ever
 * travel in the parameters object, never in the text.
 */
final case class ReadTemplate(id: String, text: String, parameters: Map[String, ParamKind])

/**
 * The allowlist of read templates for runtime services. Bounds come from configuration: the path
 * depth is written into the variable-length pattern when the allowlist is built (openCypher does
 * not accept a parameter there), and `$limit` is checked against `max-result-limit` on every call.
 *
 * | id                            | parameters                                      |
 * |:------------------------------|:------------------------------------------------|
 * | researcher                    | researcherId                                    |
 * | coauthors                     | researcherId, window, limit                     |
 * | coauthor-edge-evidence        | edgeId                                          |
 * | works-of-researcher           | researcherId, limit                             |
 * | shared-works                  | researcherA, researcherB, limit                 |
 * | collaboration-paths           | fromResearcherId, toResearcherId, window, limit |
 * | researcher-candidates-by-name | nameKey, fetchLimit                             |
 *
 * [[fromSettings]] also allowlists the typed collaboration-read templates of
 * [[CollaborationTemplates]] (`coauthors-of`, `coauthor-edge`, `shortest-paths-d1` to
 * `shortest-paths-d<max-path-depth>`).
 *
 * `researcher-candidates-by-name` is read through the typed
 * [[AllowlistedGraphReader.researcherCandidatesByName]], which passes `fetchLimit = limit + 1` and
 * decodes the rows ([[ResearcherIdentityRows]]).
 */
final class ReadTemplates private (val all: Map[String, ReadTemplate], val maxResultLimit: Int)

object ReadTemplates {
  private val Researcher = ParamKind.StableIdOf(IdNamespace.researcherNamespaces)

  /** The largest integer a JSON number (IEEE double) holds exactly: 2^53 - 1. */
  val MaxExactCount: Long = 9007199254740991L

  /** The ID of the name-key candidate template. */
  val CandidatesByName = "researcher-candidates-by-name"

  /**
   * The configured allowlist: the templates above plus the typed collaboration-read templates
   * ([[CollaborationTemplates]], one shortest-path template per depth 1 to `max-path-depth`).
   */
  def fromSettings(s: NeptuneSettings): Either[Vector[String], ReadTemplates] =
    build(
      templates(s.maxPathDepth, s.maxPropertyValueBytes) ++
        CollaborationTemplates.templates(s.maxPathDepth),
      s.maxResultLimit
    )

  /**
   * Every template: the ID-keyed ones of `templates(maxPathDepth)` plus
   * `researcher-candidates-by-name`, whose name key may be at most `maxNameKeyBytes` UTF-8 bytes.
   */
  def templates(maxPathDepth: Int, maxNameKeyBytes: Int): Vector[ReadTemplate] =
    templates(maxPathDepth) :+ candidatesByName(maxNameKeyBytes)

  /**
   * Researchers by name key, ordered by ID, at most `$fetchLimit` rows. Every RESEARCHER property
   * loaded from the Spark `researcher-identity` table is returned under its own name, plus the ID
   * and the window the properties came from (`metricsWindow`). The text is fixed here; the key
   * travels only as the `nameKey` parameter.
   */
  def candidatesByName(maxNameKeyBytes: Int): ReadTemplate = {
    val properties = ResearcherIdentityRows.Columns
      .filterNot(c => c == "researcherId" || c == ResearcherIdentityRows.PropertiesWindow)
      .map(c => s"r.$c AS $c")
    val returns = ("id(r) AS researcherId" +: properties :+
      s"r.${GraphRecords.MetricsWindow} AS ${ResearcherIdentityRows.PropertiesWindow}")
      .grouped(3)
      .map(_.mkString(", "))
      .mkString(",\n  ")
    ReadTemplate(
      CandidatesByName,
      s"""MATCH (r:RESEARCHER) WHERE r.nameKey = $$nameKey
         |RETURN $returns
         |ORDER BY researcherId
         |LIMIT $$fetchLimit""".stripMargin,
      Map("nameKey" -> ParamKind.NameKey(maxNameKeyBytes), "fetchLimit" -> ParamKind.FetchLimit)
    )
  }

  /** Builds an allowlist, refusing any template the guard does not accept as read-only. */
  def build(
      templates: Vector[ReadTemplate],
      maxResultLimit: Int
  ): Either[Vector[String], ReadTemplates] = {
    val errors =
      templates.flatMap(t => CypherGuard.readOnly(t.text).left.toOption.map(e => s"${t.id}: $e")) ++
        templates.groupBy(_.id).collect { case (id, ts) if ts.size > 1 => s"$id: duplicate id" } ++
        templates.flatMap(t =>
          t.parameters.keys.toVector.sorted.collect {
            case p if !t.text.contains("$" + p) => s"${t.id}: parameter $p is not used"
          }
        ) ++
        templates.collect {
          case t if t.parameters.values.count(isLimit) > 1 =>
            s"${t.id}: more than one limit parameter"
        } ++
        templates.flatMap(t =>
          t.parameters.toVector.sortBy(_._1).collect {
            case (p, ParamKind.NameKey(n)) if n < 1 => s"${t.id}: parameter $p bound must be >= 1"
          }
        ) ++
        (if (maxResultLimit < 1) Vector("max-result-limit must be >= 1") else Vector.empty)
    if (errors.nonEmpty) Left(errors)
    else Right(new ReadTemplates(templates.map(t => t.id -> t).toMap, maxResultLimit))
  }

  /** A parameter kind that bounds the number of rows a template returns. */
  def isLimit(k: ParamKind): Boolean = k == ParamKind.Limit || k == ParamKind.FetchLimit

  /**
   * The ID-keyed templates (stable IDs, windows, and limits only). [[fromSettings]] also adds
   * `researcher-candidates-by-name` (see the two-argument `templates`).
   */
  def templates(maxPathDepth: Int): Vector[ReadTemplate] = Vector(
    ReadTemplate(
      "researcher",
      """MATCH (r:RESEARCHER) WHERE id(r) = $researcherId
        |RETURN id(r) AS researcherId, properties(r) AS properties""".stripMargin,
      Map("researcherId" -> Researcher)
    ),
    ReadTemplate(
      "coauthors",
      """MATCH (r:RESEARCHER)-[e:COAUTHORED_WITH]-(c:RESEARCHER)
        |WHERE id(r) = $researcherId AND e.window = $window
        |RETURN id(c) AS coauthorId, c.name AS name, id(e) AS edgeId,
        |  e.jointPublicationCount AS jointPublicationCount,
        |  e.firstCollaborationYear AS firstCollaborationYear,
        |  e.lastCollaborationYear AS lastCollaborationYear,
        |  e.sourceEvidence AS evidence, e.evidenceTable AS evidenceTable
        |ORDER BY jointPublicationCount DESC, coauthorId
        |LIMIT $limit""".stripMargin,
      Map("researcherId" -> Researcher, "window" -> ParamKind.Window, "limit" -> ParamKind.Limit)
    ),
    ReadTemplate(
      "coauthor-edge-evidence",
      """MATCH (a:RESEARCHER)-[e:COAUTHORED_WITH]->(b:RESEARCHER) WHERE id(e) = $edgeId
        |RETURN id(e) AS edgeId, id(a) AS researcherA, id(b) AS researcherB, e.window AS window,
        |  e.jointPublicationCount AS jointPublicationCount, e.policyVersion AS policyVersion,
        |  e.sourceEvidence AS evidence, e.evidenceTable AS evidenceTable""".stripMargin,
      Map("edgeId" -> ParamKind.StableIdOf(Vector(IdNamespace.GraphEdge)))
    ),
    ReadTemplate(
      "works-of-researcher",
      """MATCH (r:RESEARCHER)-[a:AUTHORED]->(w:WORK) WHERE id(r) = $researcherId
        |RETURN id(w) AS workId, w.name AS title, id(a) AS edgeId, a.sourceEvidence AS mentionId
        |ORDER BY workId
        |LIMIT $limit""".stripMargin,
      Map("researcherId" -> Researcher, "limit" -> ParamKind.Limit)
    ),
    ReadTemplate(
      "shared-works",
      """MATCH (a:RESEARCHER)-[:AUTHORED]->(w:WORK)<-[:AUTHORED]-(b:RESEARCHER)
        |WHERE id(a) = $researcherA AND id(b) = $researcherB
        |RETURN DISTINCT id(w) AS workId, w.name AS title
        |ORDER BY workId
        |LIMIT $limit""".stripMargin,
      Map("researcherA" -> Researcher, "researcherB" -> Researcher, "limit" -> ParamKind.Limit)
    ),
    ReadTemplate(
      "collaboration-paths",
      s"""MATCH p = (a:RESEARCHER)-[:COAUTHORED_WITH*1..$maxPathDepth]-(b:RESEARCHER)
         |WHERE id(a) = $$fromResearcherId AND id(b) = $$toResearcherId
         |  AND all(e IN relationships(p) WHERE e.window = $$window)
         |RETURN [n IN nodes(p) | id(n)] AS researcherIds,
         |  [e IN relationships(p) | id(e)] AS edgeIds, length(p) AS hops
         |ORDER BY hops
         |LIMIT $$limit""".stripMargin,
      Map(
        "fromResearcherId" -> Researcher,
        "toResearcherId" -> Researcher,
        "window" -> ParamKind.Window,
        "limit" -> ParamKind.Limit
      )
    )
  )

  /** The parameters object for a call, or why the values are refused. */
  def parameters(
      t: ReadTemplate,
      values: Map[String, QueryParam],
      maxResultLimit: Int
  ): Either[String, ujson.Obj] = {
    val missing = t.parameters.keySet -- values.keySet
    val extra = values.keySet -- t.parameters.keySet
    if (missing.nonEmpty) Left(s"missing parameters: ${missing.toVector.sorted.mkString(", ")}")
    else if (extra.nonEmpty) Left(s"unexpected parameters: ${extra.toVector.sorted.mkString(", ")}")
    else {
      val checked = t.parameters.toVector.sortBy(_._1).map { case (name, kind) =>
        (kind, values(name)) match {
          case (ParamKind.StableIdOf(ns), QueryParam.Text(v))
              if v != null && StableId.isWellFormed(v, ns) =>
            Right(name -> ujson.Str(v))
          case (ParamKind.Window, QueryParam.Text(v))
              if TimeWindow.parse(v).exists(w => s"${w.startYear}-${w.endYear}" == v) =>
            Right(name -> ujson.Str(v))
          case (ParamKind.Limit, QueryParam.Integer(n)) if n >= 1 && n <= maxResultLimit =>
            Right(name -> ujson.Num(n.toDouble))
          case (ParamKind.FetchLimit, QueryParam.Integer(n))
              if n >= 2 && n <= maxResultLimit.toLong + 1 =>
            Right(name -> ujson.Num(n.toDouble))
          case (ParamKind.Count, QueryParam.Integer(n))
              if n >= 1 && n <= ReadTemplates.MaxExactCount =>
            Right(name -> ujson.Num(n.toDouble))
          case (ParamKind.NameKey(max), QueryParam.Text(v))
              if NameKeyParam.problem(v, max).isEmpty =>
            Right(name -> ujson.Str(v))
          case (kind, _) => Left(s"parameter $name does not satisfy $kind")
        }
      }
      checked.collectFirst { case Left(e) => e } match {
        case Some(e) => Left(e)
        case None    => Right(ujson.Obj.from(checked.collect { case Right(kv) => kv }))
      }
    }
  }
}

/**
 * The [[GraphReadPort]] implementation: looks the template up by ID, checks the parameters, runs
 * the guard again, and sends the fixed text plus the parameters object to the executor. A result
 * with more rows than the requested limit is refused rather than truncated (it would mean the
 * template is not bounded as declared).
 */
final class AllowlistedGraphReader(executor: OpenCypherExecutor, templates: ReadTemplates)
    extends GraphReadPort {

  /**
   * Runs `researcher-candidates-by-name` with `fetchLimit = limit + 1` and decodes the rows: at
   * most `limit` candidates, `truncated` when the extra row came back. A row that does not decode
   * refuses the whole read.
   */
  def researcherCandidatesByName(
      nameKey: String,
      limit: Int
  ): Either[GraphReadError, ResearcherCandidates] =
    if (limit < 1 || limit > templates.maxResultLimit)
      Left(
        GraphReadError.InvalidParameters(
          s"limit $limit is outside 1 to max-result-limit ${templates.maxResultLimit}"
        )
      )
    else
      read(
        ReadTemplates.CandidatesByName,
        Map(
          "nameKey" -> QueryParam.Text(nameKey),
          "fetchLimit" -> QueryParam.Integer(limit.toLong + 1)
        )
      ).flatMap(rows =>
        ResearcherIdentityRows
          .candidates(nameKey, limit, rows)
          .left
          .map(e => GraphReadError.Store(StorageError.Malformed(ReadTemplates.CandidatesByName, e)))
      )

  def read(
      templateId: String,
      parameters: Map[String, QueryParam]
  ): Either[GraphReadError, Vector[ujson.Obj]] =
    templates.all.get(templateId) match {
      case None => Left(GraphReadError.UnknownTemplate(s"no allowlisted template '$templateId'"))
      case Some(t) =>
        for {
          params <- ReadTemplates
            .parameters(t, parameters, templates.maxResultLimit)
            .left
            .map(GraphReadError.InvalidParameters(_))
          _ <- CypherGuard.readOnly(t.text).left.map(GraphReadError.UnknownTemplate(_))
          result <- executor.execute(t.text, params).left.map(GraphReadError.Store(_))
          rows <- rowsOf(t, result, params)
        } yield rows
    }

  private def rowsOf(
      t: ReadTemplate,
      result: ujson.Value,
      params: ujson.Obj
  ): Either[GraphReadError, Vector[ujson.Obj]] = {
    val list = result match {
      case ujson.Obj(m) => m.get("results").orElse(Some(result))
      case other        => Some(other)
    }
    list match {
      case Some(ujson.Arr(items)) if items.forall(_.isInstanceOf[ujson.Obj]) =>
        val rows = items.toVector.map(_.asInstanceOf[ujson.Obj])
        val limit = t.parameters
          .collectFirst { case (p, k) if ReadTemplates.isLimit(k) => p }
          .flatMap(params.value.get)
          .map(_.num.toLong)
          .getOrElse(1L)
        if (rows.size.toLong > limit)
          Left(
            GraphReadError.Store(
              StorageError.Permanent(t.id, s"${rows.size} rows exceed the requested limit $limit")
            )
          )
        else Right(rows)
      case _ =>
        Left(GraphReadError.Store(StorageError.Permanent(t.id, "result is not a list of rows")))
    }
  }
}
