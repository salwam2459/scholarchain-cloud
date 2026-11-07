package scholarchain.hadoop.sources

import scala.util.Try

import scholarchain.core.*
import scholarchain.hadoop.common.SnapshotSet
import scholarchain.core.normalization.{Identifiers, TextNormalization}
import scholarchain.core.resolution.{OrcidEmployment, OrcidProfile}

/** Run-level inputs of the source normalizers. */
final case class SourceContext(runId: String, snapshots: SnapshotSet, producer: String)

/** Reject reason codes of J02 (each also a `REJECT_<code>` counter). */
object SourceReject {
  val MalformedJson = "MALFORMED_JSON"
  val UnsupportedEnvelope = "UNSUPPORTED_ENVELOPE"
  val MissingKey = "MISSING_KEY"
  val MissingTitle = "MISSING_TITLE"
  val MissingAuthorName = "MISSING_AUTHOR_NAME"
  val OrcidMismatch = "ORCID_MISMATCH"
  val SchemaFailure = "SCHEMA_FAILURE"
  val OversizeRecord = "OVERSIZE_RECORD"
  val MalformedRow = "MALFORMED_ROW"
  val DuplicateKeyConflict = "DUPLICATE_KEY_CONFLICT"

  val all: Vector[String] = Vector(
    MalformedJson,
    UnsupportedEnvelope,
    MissingKey,
    MissingTitle,
    MissingAuthorName,
    OrcidMismatch,
    SchemaFailure,
    OversizeRecord,
    MalformedRow,
    DuplicateKeyConflict
  )
}

/** Field-level issues of J02 (counted, never rejecting). */
object SourceIssue {
  val DoiMismatch = "DOI_MISMATCH_REQUESTED_USED"
  val ReturnedDoiMissing = "RETURNED_DOI_MISSING"
  val YearMissing = "YEAR_MISSING"
  val OrcidInvalidDropped = "ORCID_INVALID_DROPPED"
  val AuthorIdInvalidDropped = "OPENALEX_AUTHOR_ID_INVALID_DROPPED"
  val InstitutionDropped = "INSTITUTION_DROPPED"
  val TopicDropped = "TOPIC_DROPPED"
  val VenueMissing = "VENUE_MISSING"
  val NoAuthors = "NO_AUTHORS"
  val AbstractKept = "ABSTRACT_KEPT"
  val WorkDoiInvalidDropped = "PROFILE_WORK_DOI_INVALID_DROPPED"

  val all: Vector[String] = Vector(
    DoiMismatch,
    ReturnedDoiMissing,
    YearMissing,
    OrcidInvalidDropped,
    AuthorIdInvalidDropped,
    InstitutionDropped,
    TopicDropped,
    VenueMissing,
    NoAuthors,
    AbstractKept,
    WorkDoiInvalidDropped
  )
}

/** Everything one source line normalizes to. */
final case class SourceBundle(
    work: Option[WorkRecord],
    extras: Option[SourceWorkExtras],
    abstractText: Option[SourceAbstract],
    venues: Vector[Venue],
    institutions: Vector[Institution],
    topics: Vector[Topic],
    profile: Option[OrcidProfile],
    request: Option[DoiRequest],
    gap: Option[FetchGap],
    issues: Vector[String]
) {

  /** The reducer key of the record this line describes: `<source>|<source record ID>`. */
  def recordKey: String =
    work
      .map(w => s"${w.source.wire}|${w.sourceRecordId}")
      .orElse(profile.map(p => s"ORCID|${p.orcid}"))
      .orElse(request.map(r => s"DOI_REQUEST|${r.doi}|${r.dblpKey}"))
      .orElse(gap.map(g => s"FETCH_GAP|${g.source}|${g.item}"))
      .getOrElse("")
}
object SourceBundle {
  val empty: SourceBundle =
    SourceBundle(
      None,
      None,
      None,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      None,
      None,
      None,
      Vector.empty
    )
}

sealed trait SourceOutcome
object SourceOutcome {
  final case class Accepted(bundle: SourceBundle) extends SourceOutcome
  final case class Rejected(code: String, key: Option[String], reasons: Vector[String])
      extends SourceOutcome
  final case class Skipped(code: String) extends SourceOutcome
}

/**
 * Normalizers for the selected enrichment datasets (version [[SourceNormalizers.Version]]), one per
 * dataset, plus the DOI-request and fetch-status row parsers. Pure functions; every produced core
 * record is checked by core's validator, and any error rejects the line as SCHEMA_FAILURE.
 */
object SourceNormalizers {
  val Version = "hadoop-source-normalization-v2"

  /**
   * The `policyVersion` of every J02 record: this normalizer version plus the text-normalization
   * version ([[TextNormalization.Version]]) that derives its normalized names, titles, and
   * name-keyed institution IDs, so a change to either rule set is visible in provenance. v2 of the
   * source normalizers changed no source mapping; it marks the move to `hadoop-normalization-v2`.
   */
  val PolicyVersion: String = s"$Version+${TextNormalization.Version}"

  private type Obj = upickle.core.LinkedHashMap[String, ujson.Value]

  private def obj(v: ujson.Value): Option[Obj] = v match {
    case o: ujson.Obj => Some(o.value)
    case _            => None
  }
  private def field(o: Obj, k: String): Option[ujson.Value] = o.get(k).filter(_ != ujson.Null)
  private def str(o: Obj, k: String): Option[String] =
    field(o, k).collect { case ujson.Str(s) => s }.map(TextNormalization.clean).filter(_.nonEmpty)
  private def arr(o: Obj, k: String): Vector[ujson.Value] =
    field(o, k).collect { case a: ujson.Arr => a.value.toVector }.getOrElse(Vector.empty)
  private def int(o: Obj, k: String): Option[Int] =
    field(o, k).collect { case ujson.Num(n) if n == math.floor(n) => n.toInt }

  def provenance(
      ctx: SourceContext,
      source: SourceType,
      sourceRecordId: String,
      snapshot: String,
      derivedFrom: Vector[String]
  ): Provenance =
    Provenance(
      SchemaVersions.Provenance.current,
      source,
      sourceRecordId,
      snapshot,
      ctx.runId,
      ctx.producer,
      Some(PolicyVersion),
      derivedFrom
    )

  private def errors[A](a: A)(implicit v: Validator[A]): Vector[String] =
    v.errors(a).map(e => s"${e.path} ${e.code.wire}: ${e.message}")

  private def parse(line: String): Either[SourceOutcome, Obj] =
    Try(ujson.read(line)).toOption.flatMap(obj) match {
      case None =>
        Left(SourceOutcome.Rejected(SourceReject.MalformedJson, None, Vector("not a JSON object")))
      case Some(o) => Right(o)
    }

  /** Envelope fields shared by the OpenAlex and Crossref subset files. */
  private def envelope(o: Obj): Either[SourceOutcome, (String, Obj, Option[String])] = {
    val requested = str(o, "requested_doi")
    val status = field(o, "http_status").collect { case ujson.Num(n) => n.toInt }
    val record = field(o, "record").flatMap(obj)
    (requested, status, record) match {
      case (None, _, _) =>
        Left(SourceOutcome.Rejected(SourceReject.MissingKey, None, Vector("no requested_doi")))
      case (Some(r), s, rec) if !s.contains(200) || rec.isEmpty =>
        Left(
          SourceOutcome.Rejected(
            SourceReject.UnsupportedEnvelope,
            Some(r),
            Vector(s"http_status ${s
                .getOrElse("missing")}, record ${if (rec.isEmpty) "missing" else "present"}")
          )
        )
      case (Some(r), _, Some(rec)) =>
        Doi.normalize(r) match {
          case Left(reason) =>
            Left(
              SourceOutcome.Rejected(
                SourceReject.MissingKey,
                Some(r),
                Vector(s"requested_doi: $reason")
              )
            )
          case Right(d) => Right((d, rec, str(o, "retrieved_at_utc")))
        }
      case _ =>
        Left(SourceOutcome.Rejected(SourceReject.UnsupportedEnvelope, None, Vector("bad envelope")))
    }
  }

  /** Builds the mentions; Left when an author has no name at all. */
  private def mentions(
      source: SourceType,
      sourceRecordId: String,
      workId: String,
      prov: Provenance,
      authors: Vector[(String, Option[String], Option[String])],
      issues: collection.mutable.Builder[String, Vector[String]]
  ): Either[String, Vector[AuthorMention]] =
    authors.zipWithIndex.foldLeft[Either[String, Vector[AuthorMention]]](Right(Vector.empty)) {
      case (Left(e), _) => Left(e)
      case (Right(acc), ((name, rawOrcid, personKey), i)) =>
        if (name.isEmpty) Left(s"author at position ${i + 1} has no name")
        else {
          val orcid = rawOrcid.flatMap { r =>
            Orcid.normalize(r) match {
              case Right(x) => Some(x)
              case Left(_)  => issues += SourceIssue.OrcidInvalidDropped; None
            }
          }
          MentionId.of(source, sourceRecordId, i + 1).map { id =>
            acc :+ AuthorMention(
              SchemaVersions.AuthorMention.current,
              id,
              workId,
              source,
              sourceRecordId,
              i + 1,
              name,
              TextNormalization.normalizeName(name),
              orcid,
              personKey,
              prov
            )
          }
        }
    }

  private def venue(
      ctx: SourceContext,
      source: SourceType,
      snapshot: String,
      namespace: String,
      key: String,
      name: String
  ): Option[Venue] =
    EntityKeyId.of(IdNamespace.Venue, namespace, key).toOption.map { id =>
      Venue(
        SchemaVersions.Venue.current,
        id,
        namespace,
        key,
        name,
        provenance(ctx, source, key, snapshot, Vector.empty)
      )
    }

  private def abstractRecord(
      ctx: SourceContext,
      source: SourceType,
      sourceRecordId: String,
      workId: String,
      snapshot: String,
      text: Option[String]
  ): Option[SourceAbstract] =
    text.map(TextNormalization.clean).filter(_.nonEmpty).map { t =>
      SourceAbstract(
        SourceAbstract.SchemaVersion,
        workId,
        source.wire,
        sourceRecordId,
        Sha256.contentHash(t),
        t,
        provenance(ctx, source, sourceRecordId, snapshot, Vector(workId))
      )
    }

  /** Rebuilds abstract text from OpenAlex's inverted index (word -> positions). */
  def invertedAbstract(v: Option[ujson.Value]): Option[String] =
    v.flatMap(obj)
      .map { idx =>
        idx.toVector
          .flatMap { case (word, positions) =>
            positions match {
              case a: ujson.Arr => a.value.collect { case ujson.Num(p) => (p.toInt, word) }
              case _            => Nil
            }
          }
          .sortBy(_._1)
          .map(_._2)
          .mkString(" ")
      }
      .filter(_.nonEmpty)

  private val JatsTag = "<[^>]+>".r

  private def finishWork(
      work: WorkRecord,
      extras: SourceWorkExtras,
      abstractRecord: Option[SourceAbstract],
      venues: Vector[Venue],
      institutions: Vector[Institution],
      topics: Vector[Topic],
      issues: Vector[String]
  ): SourceOutcome = {
    val errs = errors(work) ++ venues.flatMap(errors(_)) ++ institutions.flatMap(errors(_)) ++
      topics.flatMap(errors(_)) ++ errors(extras.provenance)
    if (errs.nonEmpty)
      SourceOutcome.Rejected(SourceReject.SchemaFailure, Some(work.sourceRecordId), errs)
    else
      SourceOutcome.Accepted(
        SourceBundle.empty.copy(
          work = Some(work),
          extras = Some(extras),
          abstractText = abstractRecord,
          venues = venues,
          institutions = institutions.distinctBy(_.institutionId).sortBy(_.institutionId),
          topics = topics.distinctBy(_.topicId).sortBy(_.topicId),
          issues = issues.distinct
        )
      )
  }

  // ---------------------------------------------------------------------------------- OpenAlex

  def openAlex(line: String, ctx: SourceContext): SourceOutcome =
    parse(line).flatMap(envelope) match {
      case Left(o) => o
      case Right((requested, rec, retrieved)) =>
        val snapshot = ctx.snapshots.openAlex
        val issues = Vector.newBuilder[String]
        str(rec, "id").map(Identifiers.openAlexWork) match {
          case None | Some(Left(_)) =>
            SourceOutcome.Rejected(
              SourceReject.MissingKey,
              Some(requested),
              Vector("no valid OpenAlex work id")
            )
          case Some(Right(wid)) =>
            val title = str(rec, "title").orElse(str(rec, "display_name")).getOrElse("")
            if (title.isEmpty)
              SourceOutcome.Rejected(SourceReject.MissingTitle, Some(wid), Vector("no title"))
            else {
              val workId = WorkId.of(WorkIdNamespace.OpenAlexWork, wid).toOption.get
              val prov =
                provenance(ctx, SourceType.OpenAlex, wid, snapshot, Vector(s"doi:$requested"))
              val returned = str(rec, "doi").flatMap(d => Doi.normalize(d).toOption)
              if (returned.isEmpty) issues += SourceIssue.ReturnedDoiMissing
              if (!returned.contains(requested)) issues += SourceIssue.DoiMismatch
              val year = int(rec, "publication_year").filter(_ >= 1)
              if (year.isEmpty) issues += SourceIssue.YearMissing
              val authorships = arr(rec, "authorships").flatMap(obj)
              val authorTuples = authorships.map { a =>
                val author = field(a, "author").flatMap(obj)
                val name = str(a, "raw_author_name")
                  .orElse(author.flatMap(str(_, "display_name")))
                  .getOrElse("")
                val personKey = author.flatMap(str(_, "id")).flatMap { r =>
                  Identifiers.openAlexAuthor(r) match {
                    case Right(x) => Some(x)
                    case Left(_)  => issues += SourceIssue.AuthorIdInvalidDropped; None
                  }
                }
                (name, author.flatMap(str(_, "orcid")), personKey)
              }
              if (authorTuples.isEmpty) issues += SourceIssue.NoAuthors
              mentions(SourceType.OpenAlex, wid, workId, prov, authorTuples, issues) match {
                case Left(reason) =>
                  SourceOutcome.Rejected(SourceReject.MissingAuthorName, Some(wid), Vector(reason))
                case Right(ms) =>
                  val instPairs = authorships.zip(ms).map { case (a, m) =>
                    val insts = arr(a, "institutions").flatMap(obj).flatMap { i =>
                      val key = str(i, "id").flatMap(x =>
                        Try(Identifiers.stripPrefix(x, Vector("https://openalex.org/"))).toOption
                      )
                      val name = str(i, "display_name")
                      (key, name) match {
                        case (Some(k), Some(n)) =>
                          EntityKeyId
                            .of(IdNamespace.Institution, "openalex-institution", k)
                            .toOption
                            .map { id =>
                              Institution(
                                SchemaVersions.Institution.current,
                                id,
                                "openalex-institution",
                                k,
                                n,
                                str(i, "country_code").filter(_.matches("[A-Z]{2}")),
                                provenance(ctx, SourceType.OpenAlex, k, snapshot, Vector.empty)
                              )
                            }
                        case _ => issues += SourceIssue.InstitutionDropped; None
                      }
                    }
                    val raw = arr(a, "raw_affiliation_strings")
                      .collect { case ujson.Str(s) => TextNormalization.clean(s) }
                      .filter(_.nonEmpty)
                    (
                      MentionAffiliation(
                        m.mentionId,
                        m.position,
                        insts.map(_.institutionId).distinct.sorted,
                        raw
                      ),
                      insts
                    )
                  }
                  val topicPairs = arr(rec, "topics").flatMap(obj).flatMap { t =>
                    val key = str(t, "id")
                      .map(x => Identifiers.stripPrefix(x, Vector("https://openalex.org/")))
                    (key, str(t, "display_name")) match {
                      case (Some(k), Some(label)) =>
                        EntityKeyId.of(IdNamespace.Topic, "openalex-topic", k).toOption.map { id =>
                          val score =
                            field(t, "score").collect { case ujson.Num(n) => n }.getOrElse(0.0)
                          (
                            TopicRef(id, k, score),
                            Topic(
                              SchemaVersions.Topic.current,
                              id,
                              "openalex-topic",
                              k,
                              label,
                              provenance(ctx, SourceType.OpenAlex, k, snapshot, Vector.empty)
                            )
                          )
                        }
                      case _ => issues += SourceIssue.TopicDropped; None
                    }
                  }
                  val primary = field(rec, "primary_location").flatMap(obj)
                  val src = primary.flatMap(p => field(p, "source")).flatMap(obj)
                  val ven = for {
                    s <- src
                    k <- str(s, "id").map(x =>
                      Identifiers.stripPrefix(x, Vector("https://openalex.org/"))
                    )
                    n <- str(s, "display_name")
                    v <- venue(ctx, SourceType.OpenAlex, snapshot, "openalex-source", k, n)
                  } yield v
                  if (ven.isEmpty) issues += SourceIssue.VenueMissing
                  val arxivId = arr(rec, "locations")
                    .flatMap(obj)
                    .flatMap(l => str(l, "landing_page_url"))
                    .flatMap(TextNormalization.arxivFromLink)
                    .headOption
                  val abs = abstractRecord(
                    ctx,
                    SourceType.OpenAlex,
                    wid,
                    workId,
                    snapshot,
                    invertedAbstract(field(rec, "abstract_inverted_index"))
                  )
                  if (abs.isDefined) issues += SourceIssue.AbstractKept
                  val ids = field(rec, "ids")
                    .flatMap(obj)
                    .toVector
                    .flatMap(_.toVector)
                    .collect { case (k, ujson.Str(v)) => k -> TextNormalization.clean(v) }
                    .sortBy(_._1)
                  val work = WorkRecord(
                    SchemaVersions.WorkRecord.current,
                    workId,
                    WorkIdNamespace.OpenAlexWork,
                    wid,
                    SourceType.OpenAlex,
                    wid,
                    title,
                    TextNormalization.normalizeTitle(title),
                    year,
                    ven.map(_.venueId),
                    Some(requested),
                    arxivId,
                    ms,
                    abs.map(_.textHash),
                    prov
                  )
                  val extras = SourceWorkExtras(
                    SourceWorkExtras.SchemaVersion,
                    workId,
                    SourceType.OpenAlex.wire,
                    wid,
                    Vector(requested),
                    returned,
                    returned.contains(requested),
                    str(rec, "type"),
                    ids,
                    topicPairs.map(_._1).sortBy(t => (t.topicId, t.score)),
                    instPairs.map(_._1),
                    retrieved.toVector,
                    prov
                  )
                  finishWork(
                    work,
                    extras,
                    abs,
                    ven.toVector,
                    instPairs.flatMap(_._2),
                    topicPairs.map(_._2),
                    issues.result()
                  )
              }
            }
        }
    }

  // ---------------------------------------------------------------------------------- Crossref

  def crossref(line: String, ctx: SourceContext): SourceOutcome =
    parse(line).flatMap(envelope) match {
      case Left(o) => o
      case Right((requested, rec, retrieved)) =>
        val snapshot = ctx.snapshots.crossref
        val issues = Vector.newBuilder[String]
        str(rec, "DOI").map(Doi.normalize) match {
          case None | Some(Left(_)) =>
            SourceOutcome.Rejected(
              SourceReject.MissingKey,
              Some(requested),
              Vector("no valid DOI in the record")
            )
          case Some(Right(doi)) =>
            val title = arr(rec, "title")
              .collectFirst {
                case ujson.Str(s) if TextNormalization.clean(s).nonEmpty =>
                  TextNormalization.clean(s)
              }
              .getOrElse("")
            if (title.isEmpty)
              SourceOutcome.Rejected(SourceReject.MissingTitle, Some(doi), Vector("no title"))
            else {
              val workId = WorkId.of(WorkIdNamespace.Doi, doi).toOption.get
              val prov =
                provenance(ctx, SourceType.Crossref, doi, snapshot, Vector(s"doi:$requested"))
              if (doi != requested) issues += SourceIssue.DoiMismatch
              def yearOf(k: String): Option[Int] =
                field(rec, k)
                  .flatMap(obj)
                  .map(o => arr(o, "date-parts"))
                  .flatMap(_.headOption)
                  .collect { case a: ujson.Arr => a.value }
                  .flatMap(_.headOption)
                  .collect { case ujson.Num(n) => n.toInt }
                  .filter(_ >= 1)
              val year = yearOf("issued").orElse(yearOf("published"))
              if (year.isEmpty) issues += SourceIssue.YearMissing
              val authors = arr(rec, "author").flatMap(obj)
              val tuples = authors.map { a =>
                val name = Vector(str(a, "given"), str(a, "family")).flatten.mkString(" ") match {
                  case "" => str(a, "name").getOrElse("")
                  case n  => n
                }
                (TextNormalization.clean(name), str(a, "ORCID"), None)
              }
              if (tuples.isEmpty) issues += SourceIssue.NoAuthors
              mentions(SourceType.Crossref, doi, workId, prov, tuples, issues) match {
                case Left(reason) =>
                  SourceOutcome.Rejected(SourceReject.MissingAuthorName, Some(doi), Vector(reason))
                case Right(ms) =>
                  val affs = authors.zip(ms).map { case (a, m) =>
                    val raw = arr(a, "affiliation").flatMap(obj).flatMap(str(_, "name"))
                    MentionAffiliation(m.mentionId, m.position, Vector.empty, raw)
                  }
                  val container = arr(rec, "container-title").collectFirst {
                    case ujson.Str(s) if TextNormalization.clean(s).nonEmpty =>
                      TextNormalization.clean(s)
                  }
                  val issn = arr(rec, "ISSN").collectFirst {
                    case ujson.Str(s) if s.trim.nonEmpty =>
                      s.trim.toUpperCase(java.util.Locale.ROOT)
                  }
                  val ven = container.flatMap { n =>
                    issn match {
                      case Some(i) =>
                        venue(ctx, SourceType.Crossref, snapshot, "crossref-issn", i, n)
                      case None =>
                        venue(
                          ctx,
                          SourceType.Crossref,
                          snapshot,
                          "crossref-container",
                          TextNormalization.normalizeTitle(n),
                          n
                        )
                    }
                  }
                  if (ven.isEmpty) issues += SourceIssue.VenueMissing
                  val abs = abstractRecord(
                    ctx,
                    SourceType.Crossref,
                    doi,
                    workId,
                    snapshot,
                    str(rec, "abstract").map(a => JatsTag.replaceAllIn(a, " "))
                  )
                  if (abs.isDefined) issues += SourceIssue.AbstractKept
                  val ids =
                    (Vector("doi" -> doi) ++ issn.map("issn" -> _) ++ str(rec, "publisher").map(
                      "publisher" -> _
                    )).sortBy(_._1)
                  val work = WorkRecord(
                    SchemaVersions.WorkRecord.current,
                    workId,
                    WorkIdNamespace.Doi,
                    doi,
                    SourceType.Crossref,
                    doi,
                    title,
                    TextNormalization.normalizeTitle(title),
                    year,
                    ven.map(_.venueId),
                    Some(requested),
                    None,
                    ms,
                    abs.map(_.textHash),
                    prov
                  )
                  val extras = SourceWorkExtras(
                    SourceWorkExtras.SchemaVersion,
                    workId,
                    SourceType.Crossref.wire,
                    doi,
                    Vector(requested),
                    Some(doi),
                    doi == requested,
                    str(rec, "type"),
                    ids,
                    Vector.empty,
                    affs,
                    retrieved.toVector,
                    prov
                  )
                  finishWork(
                    work,
                    extras,
                    abs,
                    ven.toVector,
                    Vector.empty,
                    Vector.empty,
                    issues.result()
                  )
              }
            }
        }
    }

  // ---------------------------------------------------------------------------------- ORCID

  def orcid(line: String, ctx: SourceContext): SourceOutcome =
    parse(line) match {
      case Left(o) => o
      case Right(env) =>
        val snapshot = ctx.snapshots.orcid
        val issues = Vector.newBuilder[String]
        val requested = str(env, "requested_orcid")
        val rec = field(env, "record").flatMap(obj)
        val status = field(env, "http_status").collect { case ujson.Num(n) => n.toInt }
        (requested.map(Orcid.normalize), rec) match {
          case (None | Some(Left(_)), _) =>
            SourceOutcome.Rejected(
              SourceReject.MissingKey,
              requested,
              Vector("no valid requested_orcid")
            )
          case (Some(Right(_)), None) =>
            SourceOutcome.Rejected(
              SourceReject.UnsupportedEnvelope,
              requested,
              Vector("record missing")
            )
          case (Some(Right(_)), _) if !status.contains(200) =>
            SourceOutcome.Rejected(
              SourceReject.UnsupportedEnvelope,
              requested,
              Vector(s"http_status ${status.getOrElse("missing")}")
            )
          case (Some(Right(req)), Some(r)) =>
            str(r, "orcid").map(Orcid.normalize) match {
              case Some(Right(o)) if o != req =>
                SourceOutcome.Rejected(
                  SourceReject.OrcidMismatch,
                  Some(req),
                  Vector(s"record is for $o")
                )
              case Some(Right(o)) =>
                val prov = provenance(ctx, SourceType.Orcid, o, snapshot, Vector.empty)
                val givenNames = str(r, "given_names")
                val family = str(r, "family_name")
                val credit = str(r, "credit_name")
                val display = credit
                  .orElse(Some(Vector(givenNames, family).flatten.mkString(" ")).filter(_.nonEmpty))
                  .getOrElse("")
                val emps = arr(r, "employments").flatMap(obj).flatMap { e =>
                  str(e, "organization_name").map { name =>
                    val ror = for {
                      s <- str(e, "disambiguation_source") if s.equalsIgnoreCase("ROR")
                      id <- str(e, "disambiguated_organization_id")
                    } yield Identifiers
                      .stripPrefix(id, Vector("https://ror.org/", "http://ror.org/"))
                      .toLowerCase(java.util.Locale.ROOT)
                    val (ns, key) = ror
                      .map(x => ("ror", x))
                      .getOrElse(("orcid-organization", TextNormalization.normalizeTitle(name)))
                    val inst = Some(key)
                      .filter(_.nonEmpty)
                      .flatMap(k =>
                        EntityKeyId.of(IdNamespace.Institution, ns, k).toOption.map { id =>
                          Institution(
                            SchemaVersions.Institution.current,
                            id,
                            ns,
                            k,
                            name,
                            None,
                            provenance(ctx, SourceType.Orcid, k, snapshot, Vector.empty)
                          )
                        }
                      )
                    if (inst.isEmpty) issues += SourceIssue.InstitutionDropped
                    (
                      OrcidEmployment(
                        inst.map(_.institutionId),
                        name,
                        ror,
                        int(e, "start_year"),
                        int(e, "end_year")
                      ),
                      inst
                    )
                  }
                }
                val works = arr(r, "works").flatMap(obj)
                val dois = works
                  .flatMap(w => arr(w, "external_ids").flatMap(obj))
                  .flatMap { x =>
                    if (
                      str(x, "type").contains("doi") && str(x, "relationship").forall(_ == "self")
                    )
                      str(x, "value").map(Doi.normalize) match {
                        case Some(Right(d)) => Some(d)
                        case Some(Left(_))  => issues += SourceIssue.WorkDoiInvalidDropped; None
                        case None           => None
                      }
                    else None
                  }
                  .distinct
                  .sorted
                val profile = OrcidProfile(
                  SchemaVersions.OrcidProfile.current,
                  o,
                  ResearcherId.orcid(o).toOption.get,
                  givenNames,
                  family,
                  credit,
                  TextNormalization.normalizeName(display),
                  emps.map(_._1),
                  dois,
                  works.size,
                  str(r, "last_modified"),
                  str(env, "retrieved_at_utc"),
                  prov
                )
                val insts = emps.flatMap(_._2)
                val errs = errors(profile) ++ insts.flatMap(errors(_))
                if (errs.nonEmpty) SourceOutcome.Rejected(SourceReject.SchemaFailure, Some(o), errs)
                else
                  SourceOutcome.Accepted(
                    SourceBundle.empty.copy(
                      profile = Some(profile),
                      institutions = insts.distinctBy(_.institutionId).sortBy(_.institutionId),
                      issues = issues.result().distinct
                    )
                  )
              case _ =>
                SourceOutcome.Rejected(
                  SourceReject.MissingKey,
                  Some(req),
                  Vector("record has no valid orcid")
                )
            }
        }
    }

  // ---------------------------------------------------------------------------------- TSV rows

  /** One `slice/dois.tsv` row; the header row is skipped. */
  def doiRequest(line: String, ctx: SourceContext): SourceOutcome = {
    val cols = line.split("\t", -1).toVector.map(_.trim)
    if (cols.headOption.contains("doi") && cols.lift(1).contains("dblp_key"))
      SourceOutcome.Skipped("HEADER_ROW")
    else if (cols.size != 5)
      SourceOutcome.Rejected(
        SourceReject.MalformedRow,
        None,
        Vector(s"expected 5 columns, got ${cols.size}")
      )
    else
      (Doi.normalize(cols(0)), WorkId.of(WorkIdNamespace.DblpKey, cols(1))) match {
        case (Left(r), _) =>
          SourceOutcome.Rejected(SourceReject.MissingKey, Some(cols(1)), Vector(s"doi: $r"))
        case (_, Left(r)) =>
          SourceOutcome.Rejected(SourceReject.MissingKey, Some(cols(0)), Vector(s"dblp_key: $r"))
        case (Right(doi), Right(wid)) =>
          val prov = provenance(ctx, SourceType.Dblp, cols(1), ctx.snapshots.run, Vector(wid))
          val req = DoiRequest(
            DoiRequest.SchemaVersion,
            doi,
            cols(1),
            wid,
            cols(2),
            cols(3).toIntOption.filter(_ >= 1),
            cols(4).toIntOption.filter(_ >= 0),
            prov
          )
          val errs = errors(prov)
          if (errs.nonEmpty) SourceOutcome.Rejected(SourceReject.SchemaFailure, Some(doi), errs)
          else SourceOutcome.Accepted(SourceBundle.empty.copy(request = Some(req)))
      }
  }

  /**
   * One `status.tsv` row (`item, state, http, attempts, retrieved_at_utc`, no header). `ok` rows
   * are counted only; every other state becomes a FetchGap.
   */
  def fetchStatus(line: String, source: SourceType, ctx: SourceContext): SourceOutcome = {
    val cols = line.split("\t", -1).toVector.map(_.trim)
    if (cols.size < 3 || cols(0).isEmpty || cols(1).isEmpty)
      SourceOutcome.Rejected(
        SourceReject.MalformedRow,
        None,
        Vector(s"expected >= 3 columns, got ${cols.size}")
      )
    else if (cols(1) == "ok") SourceOutcome.Skipped("FETCH_OK")
    else {
      val snapshot = source match {
        case SourceType.OpenAlex => ctx.snapshots.openAlex
        case SourceType.Crossref => ctx.snapshots.crossref
        case _                   => ctx.snapshots.orcid
      }
      val prov = provenance(ctx, source, cols(0), snapshot, Vector.empty)
      SourceOutcome.Accepted(
        SourceBundle.empty.copy(
          gap = Some(
            FetchGap(
              FetchGap.SchemaVersion,
              source.wire,
              cols(0),
              cols(1),
              cols(2),
              cols.lift(3).flatMap(_.toIntOption),
              prov
            )
          )
        )
      )
    }
  }
}
