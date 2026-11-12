package scholarchain.rag.render

import scholarchain.core.{ChunkId, IdNamespace, Sha256, SourceType, StableId, TimeWindow}
import scholarchain.rag.RagSettings
import scholarchain.rag.embedding.EmbeddingInput
import scholarchain.storage.ports.{FilterAttributes, VectorSourceRow}

/**
 * One document ready to embed: the rendered document, its exact text and hash, the embedding input
 * derived from it, the chunk ID (only for chunked documents), and the filter attributes.
 */
final case class PreparedDocument(
    template: DocumentTemplate,
    chunkId: Option[String],
    document: RenderedDocument,
    text: String,
    textSha256: String,
    embeddingInput: String,
    attributes: FilterAttributes
)

/**
 * Renders semantic-summary rows into documents (templates in [[DocumentTemplate]], format in
 * [[DocumentCodec]], chunking in [[Chunking]]).
 *
 * Rules every template shares:
 *
 *   - The header is the row's identity: document type, subject, window, summary ID, and summary
 *     version, each one token. The index must be the one [[DocumentTypes]] assigns to the type.
 *   - Every untrusted fact (`untrustedText = true`) becomes a semantic line, neutralized. Every
 *     trusted fact becomes a store fact, in row order, with its origin (from the cited table,
 *     [[FactOrigin.byTable]]) and all its evidence references. No value is computed, rounded,
 *     summed, or inferred: a store fact quotes exactly the value Spark wrote.
 *   - Templates add label lines (names and titles for IDs, from the [[LabelIndex]]), bounded by
 *     `rendering.max-label-lines` per role.
 *   - Rendering is a pure function of the row, the label index, and the settings: the same inputs
 *     give byte-identical text and the same text hash.
 */
final class DocumentRenderer(settings: RagSettings, labels: LabelIndex) {
  private val r = settings.rendering

  def render(row: VectorSourceRow): Either[String, Vector[PreparedDocument]] =
    for {
      expectedIndex <- DocumentTypes.indexOf
        .get(row.documentType)
        .toRight(s"no template renders document type '${row.documentType}'")
      _ <-
        if (row.index == expectedIndex) Right(())
        else
          Left(s"document type ${row.documentType} belongs to $expectedIndex, not ${row.index}")
      window <- TimeWindow.parse(row.window)
      _ <-
        if (row.window == s"${window.startYear}-${window.endYear}") Right(())
        else Left(s"window '${row.window}' is not canonical YYYY-YYYY")
      _ <- Vector(
        "subject ID" -> row.subjectId,
        "source key" -> row.sourceKey,
        "source version" -> row.sourceVersion
      ).collectFirst { case (n, v) if !DocumentCodec.isToken(v) => s"$n '$v' is not one token" }
        .toLeft(())
      facts <- SummaryFacts.parse(row.content)
      storeFacts <- storeFactsOf(facts)
      docs <- byType(row, window, facts, storeFacts)
    } yield docs

  private def storeFactsOf(facts: Vector[SummaryFact]): Either[String, Vector[StoreFact]] =
    facts
      .filterNot(_.untrustedText)
      .foldLeft[Either[String, Vector[StoreFact]]](Right(Vector.empty)) { (acc, f) =>
        acc.flatMap { done =>
          val origins = f.evidence.map(e => e.table -> FactOrigin.byTable.get(e.table))
          origins.collectFirst { case (t, None) => t } match {
            case Some(t) =>
              Left(s"fact ${f.name} cites table '$t', which no fact-origin rule covers")
            case None =>
              Right(done :+ StoreFact(f.name, f.value, origins.head._2.get, f.evidence.map(_.ref)))
          }
        }
      }

  private def neutral(role: String, value: String, ref: Option[String]): SemanticLine = {
    val n = UntrustedText.neutralize(value, r.maxUntrustedValueChars)
    SemanticLine(role, n.value, ref, n.truncated)
  }

  /** Semantic lines of the untrusted facts, with the template's role names. */
  private def untrustedLines(
      facts: Vector[SummaryFact],
      roles: Map[String, String],
      skip: Set[String]
  ): Vector[SemanticLine] =
    facts
      .filter(f => f.untrustedText && !skip.contains(f.name))
      .map(f => neutral(roles.getOrElse(f.name, f.name), f.value, None))
      .filter(_.value.nonEmpty)

  /** Indexed facts `<prefix>[i].<suffix>`, sorted by the numeric index i. */
  private def indexed(
      facts: Vector[SummaryFact],
      prefix: String,
      suffix: String
  ): Vector[String] = {
    val P = (java.util.regex.Pattern.quote(prefix) + "\\[([0-9]+)\\]\\." +
      java.util.regex.Pattern.quote(suffix)).r
    facts
      .flatMap(f =>
        f.name match {
          case P(i) => Some(i.toInt -> f.value)
          case _    => None
        }
      )
      .sortBy(_._1)
      .map(_._2)
  }

  /** The IDs of a list-valued fact, written by Spark as `[a, b, c]`. */
  private def listValue(v: String): Vector[String] =
    v.stripPrefix("[").stripSuffix("]").split(",").toVector.map(_.trim).filter(_.nonEmpty)

  private def fact(facts: Vector[SummaryFact], name: String): Option[String] =
    facts.find(_.name == name).map(_.value)

  private def researcherLines(role: String, ids: Vector[String], window: String) =
    ids.distinct
      .flatMap(id => labels.researcherName(id, window).map(n => neutral(role, n, Some(id))))
      .filter(_.value.nonEmpty)
      .take(r.maxLabelLines)

  private def workLines(role: String, ids: Vector[String], window: String) =
    ids.distinct
      .flatMap(id => labels.work(id, window).map(w => neutral(role, w.title, Some(id))))
      .filter(_.value.nonEmpty)
      .take(r.maxLabelLines)

  private def sourcesOf(tokens: Vector[String]): Vector[String] = {
    val found = (SourceType.ScholarChain.wire +: tokens).flatMap(SourceType.fromWire).toSet
    SourceType.values.filter(found.contains).map(_.wire)
  }

  private def researchers(ids: Vector[String]): Vector[FilterId] =
    ids
      .filter(StableId.isWellFormed(_, IdNamespace.researcherNamespaces))
      .map(FilterId(FilterList.Researchers, _))

  private def communities(ids: Vector[String]): Vector[FilterId] =
    ids.filter(DocumentCodec.isToken).map(FilterId(FilterList.Communities, _))

  private def institutions(ids: Vector[String]): Vector[FilterId] =
    ids
      .filter(StableId.isWellFormed(_, Vector(IdNamespace.Institution)))
      .map(FilterId(FilterList.Institutions, _))

  private def byType(
      row: VectorSourceRow,
      window: TimeWindow,
      facts: Vector[SummaryFact],
      storeFacts: Vector[StoreFact]
  ): Either[String, Vector[PreparedDocument]] = {
    val w = row.window

    /** The filter attributes of this row: candidates in template priority order (filter-ids-v1). */
    def attributes(
        candidates: Vector[FilterId],
        sourceTokens: Vector[String] = Vector.empty
    ): Either[String, FilterAttributes] =
      FilterIds.select(
        row.documentType,
        row.subjectId,
        window,
        candidates,
        sourcesOf(sourceTokens),
        r
      )

    def one(
        t: DocumentTemplate,
        semantic: Vector[SemanticLine],
        attrs: FilterAttributes
    ): Either[String, Vector[PreparedDocument]] =
      prepare(t, row, 0, 1, semantic, storeFacts, attrs, None).map(Vector(_))

    row.documentType match {
      case DocumentTypes.ResearcherProfile =>
        for {
          _ <- requireId(row.subjectId, IdNamespace.researcherNamespaces, "researcher profile")
          _ <- require(facts, "displayName", untrusted = true)
          works = fact(facts, "maximumCoauthorsWorkIds").map(listValue).getOrElse(Vector.empty)
          semantic = untrustedLines(facts, Map("displayName" -> "name"), Set.empty) ++
            workLines("representative-work", works, w)
          attrs <- attributes(
            researchers(Vector(row.subjectId)) ++ communities(fact(facts, "communityId").toVector)
          )
          docs <- one(DocumentTemplate.ResearcherProfile, semantic, attrs)
        } yield docs

      case DocumentTypes.Community =>
        val rep = fact(facts, "representativeResearcherId").toVector
        val members = indexed(facts, "member", "researcherId")
        val semantic = untrustedLines(facts, Map.empty, Set.empty) ++
          researcherLines("representative-member", rep, w) ++
          researcherLines("member", members.filterNot(rep.contains), w)
        attributes(communities(Vector(row.subjectId)) ++ researchers(rep ++ members))
          .flatMap(one(DocumentTemplate.Community, semantic, _))

      case DocumentTypes.CollaborationPath =>
        for {
          source <- require(facts, "sourceResearcherId", untrusted = false)
          target <- require(facts, "targetResearcherId", untrusted = false)
          steps = indexed(facts, "hop", "toResearcherId")
          works = indexed(facts, "hop", "representativeWorkIds").flatMap(listValue)
          semantic = untrustedLines(facts, Map.empty, Set.empty) ++
            researcherLines("path-source", Vector(source), w) ++
            researcherLines("path-target", Vector(target), w) ++
            researcherLines("path-step", steps.filterNot(Set(source, target)), w) ++
            workLines("path-work", works, w)
          attrs <- attributes(researchers(Vector(source, target) ++ steps))
          docs <- one(DocumentTemplate.CollaborationPath, semantic, attrs)
        } yield docs

      case DocumentTypes.Work =>
        for {
          _ <- requireId(row.subjectId, Vector(IdNamespace.Work), "work")
          _ <- require(facts, "title", untrusted = true)
          roles = Map("title" -> "title", "venueName" -> "venue")
          base = untrustedLines(facts, roles, Set("abstract"))
          attrs <- attributes(
            researchers(indexed(facts, "author", "researcherId")),
            fact(facts, "source").toVector
          )
          docs <- abstractOf(facts) match {
            case None => one(DocumentTemplate.PaperTitleVenue, base, attrs)
            case Some(text) =>
              Chunking.split(text, settings.chunking).flatMap { chunks =>
                chunks.zipWithIndex.foldLeft[Either[String, Vector[PreparedDocument]]](
                  Right(Vector.empty)
                ) { case (acc, (chunk, i)) =>
                  acc.flatMap { done =>
                    ChunkId
                      .of(
                        row.subjectId,
                        row.sourceVersion,
                        row.documentType,
                        i,
                        Sha256.contentHash(chunk)
                      )
                      .flatMap(id =>
                        prepare(
                          DocumentTemplate.PaperAbstract,
                          row,
                          i,
                          chunks.size,
                          base :+ SemanticLine("abstract", chunk, None, truncated = false),
                          storeFacts,
                          attrs,
                          Some(id)
                        )
                      )
                      .map(done :+ _)
                  }
                }
              }
          }
        } yield docs

      case DocumentTypes.Institution =>
        for {
          _ <- requireId(row.subjectId, Vector(IdNamespace.Institution), "institution")
          _ <- require(facts, "name", untrusted = true)
          attrs <- attributes(
            institutions(Vector(row.subjectId)),
            fact(facts, "sourceDataset").toVector
          )
          docs <- one(
            DocumentTemplate.InstitutionSummary,
            untrustedLines(facts, Map("name" -> "institution"), Set.empty),
            attrs
          )
        } yield docs

      case other => Left(s"no template renders document type '$other'")
    }
  }

  /**
   * The neutralized abstract of a WORK row, when it has one and its `abstractSource` is permitted.
   * An abstract from a source that is not permitted is ignored entirely (licensing).
   */
  private def abstractOf(facts: Vector[SummaryFact]): Option[String] =
    for {
      a <- facts.find(f => f.name == "abstract" && f.untrustedText)
      source <- fact(facts, "abstractSource").flatMap(SourceType.fromWire)
      if settings.chunking.permittedAbstractSources.contains(source)
      text = UntrustedText.neutralize(a.value, Int.MaxValue).value
      if text.nonEmpty
    } yield text

  private def require(
      facts: Vector[SummaryFact],
      name: String,
      untrusted: Boolean
  ): Either[String, String] =
    facts.find(_.name == name) match {
      case Some(f) if f.untrustedText == untrusted => Right(f.value)
      case Some(_) => Left(s"fact $name must have untrustedText = $untrusted")
      case None    => Left(s"required fact $name is missing")
    }

  private def requireId(id: String, namespaces: Vector[String], what: String) =
    if (StableId.isWellFormed(id, namespaces)) Right(())
    else Left(s"$what subject '$id' is not a ${namespaces.mkString(" or ")} ID")

  private def prepare(
      t: DocumentTemplate,
      row: VectorSourceRow,
      ordinal: Int,
      count: Int,
      semantic: Vector[SemanticLine],
      facts: Vector[StoreFact],
      attrs: FilterAttributes,
      chunkId: Option[String]
  ): Either[String, PreparedDocument] = {
    val doc = RenderedDocument(
      DocumentHeader(
        t.id,
        row.index,
        row.documentType,
        row.subjectId,
        row.window,
        row.sourceKey,
        row.sourceVersion,
        ordinal,
        count
      ),
      semantic,
      facts
    )
    DocumentCodec.encode(doc).flatMap { text =>
      val bytes = DocumentCodec.utf8(text).length
      val input = EmbeddingInput.of(doc, t.kindPhrase)
      val inputChars = input.codePointCount(0, input.length)
      if (bytes > r.maxDocumentBytes)
        Left(
          s"the ${t.id} document is $bytes bytes, above rendering.max-document-bytes ${r.maxDocumentBytes}"
        )
      else if (inputChars > settings.embedding.maxInputChars)
        Left(
          s"the ${t.id} embedding input has $inputChars characters, above embedding.max-input-chars ${settings.embedding.maxInputChars}"
        )
      else
        Right(
          PreparedDocument(t, chunkId, doc, text, DocumentCodec.textHash(text), input, attrs)
        )
    }
  }
}
