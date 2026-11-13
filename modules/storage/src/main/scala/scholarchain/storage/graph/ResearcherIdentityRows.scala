package scholarchain.storage.graph

import scala.util.Try

import scholarchain.core._
import scholarchain.storage.ports._

/**
 * Decodes the rows of the `researcher-candidates-by-name` template (RESEARCHER node properties
 * loaded from the Spark `researcher-identity` table) into [[ResearcherIdentity]] values. Strict and
 * fail-closed: every column the table defines as non-null must be present with its type, the list
 * properties must be compact JSON arrays of the documented element shape (encoding
 * `json-array-v1`), the counts must agree with the kept entries and the truncation flags, IDs must
 * be well-formed core IDs, and the provenance must pass core validation. Anything else is a reason
 * string, and the caller refuses the whole read.
 */
object ResearcherIdentityRows {

  /** The `identitySchemaVersion` values this decoder understands. */
  val SupportedSchemaVersions: Set[String] = Set("spark-researcher-identity-v2")

  /** The node property that holds the window whose identity row was attached. */
  val PropertiesWindow = "propertiesWindow"

  /**
   * The RETURN aliases of the template (node property name, or `researcherId` for `id(r)` and
   * [[PropertiesWindow]] for `r.metricsWindow`).
   */
  val Columns: Vector[String] = Vector(
    "researcherId",
    "nameKey",
    "displayName",
    "externalIds",
    "externalIdCount",
    "externalIdsTruncated",
    "identityConfidence",
    "resolutionStatus",
    "reasonCodes",
    "reasonCodeCount",
    "reasonCodesTruncated",
    "mentionCount",
    "affiliationInstitutions",
    "affiliationInstitutionCount",
    "affiliationInstitutionsTruncated",
    "affiliationInstitutionsUnnamedCount",
    "affiliationRawStrings",
    "affiliationRawStringCount",
    "affiliationRawStringsTruncated",
    "affiliationMentionCount",
    "identityPolicyVersion",
    "identitySchemaVersion",
    "provenanceSchemaVersion",
    "provenanceSourceDataset",
    "provenanceSourceRecordId",
    "provenanceSnapshot",
    "provenanceRunId",
    "provenanceProducer",
    "provenancePolicyVersion",
    "provenanceDerivedFrom",
    PropertiesWindow
  )

  /** The typed candidates of one read, or why the rows are refused. */
  def candidates(
      nameKey: String,
      limit: Int,
      rows: Vector[ujson.Obj]
  ): Either[String, ResearcherCandidates] = {
    val decoded = rows.zipWithIndex.map { case (r, i) =>
      decode(r).left.map(e => s"row $i: $e")
    }
    decoded.collectFirst { case Left(e) => e } match {
      case Some(e) => Left(e)
      case None =>
        val ids = decoded.collect { case Right(x) => x }
        val wrongKey = ids.find(_.nameKey != nameKey)
        val sorted = ids.map(_.researcherId) == ids.map(_.researcherId).sorted
        val distinct = ids.map(_.researcherId).distinct.size == ids.size
        if (wrongKey.nonEmpty)
          Left(s"row for ${wrongKey.get.researcherId} has another name key")
        else if (!distinct) Left("a researcher appears in more than one row")
        else if (!sorted) Left("rows are not ordered by researcher ID")
        else Right(ResearcherCandidates(nameKey, limit, ids.take(limit), ids.size > limit))
    }
  }

  /** One row as a [[ResearcherIdentity]], or why it is refused. */
  def decode(row: ujson.Obj): Either[String, ResearcherIdentity] = {
    val m = row.value
    def field(k: String): Either[String, ujson.Value] =
      m.get(k) match {
        case None | Some(ujson.Null) => Left(s"$k is missing or null")
        case Some(v)                 => Right(v)
      }
    def text(k: String): Either[String, String] = field(k).flatMap {
      case ujson.Str(s) if s.trim.nonEmpty => Right(s)
      case ujson.Str(_)                    => Left(s"$k is blank")
      case other                           => Left(s"$k is not a string: ${kind(other)}")
    }
    def optText(k: String): Either[String, Option[String]] = m.get(k) match {
      case None | Some(ujson.Null) => Right(None)
      case Some(_)                 => text(k).map(Some(_))
    }
    def long(k: String): Either[String, Long] = field(k).flatMap {
      case ujson.Num(n) if n.isWhole && n >= 0 && n <= 9.007199254740991e15 => Right(n.toLong)
      case other => Left(s"$k is not a non-negative integer: ${kind(other)}")
    }
    def int(k: String): Either[String, Int] =
      long(k).flatMap(n => if (n.isValidInt) Right(n.toInt) else Left(s"$k exceeds an int"))
    def bool(k: String): Either[String, Boolean] = field(k).flatMap {
      case ujson.Bool(b) => Right(b)
      case other         => Left(s"$k is not a boolean: ${kind(other)}")
    }
    def array(k: String): Either[String, Vector[ujson.Value]] =
      text(k)
        .flatMap(s =>
          Try(ujson.read(s)).toEither.left
            .map(_ => s"$k is not JSON")
            .flatMap {
              case ujson.Arr(xs) => Right(xs.toVector)
              case other         => Left(s"$k is not a JSON array: ${kind(other)}")
            }
        )
    def strings(k: String): Either[String, Vector[String]] =
      array(k).flatMap(xs =>
        traverse(xs.zipWithIndex) {
          case (ujson.Str(s), _) => Right(s)
          case (other, i)        => Left(s"$k[$i] is not a string: ${kind(other)}")
        }
      )
    def bounded[A](
        k: String,
        countKey: String,
        flagKey: String,
        values: Either[String, Vector[A]]
    ): Either[String, BoundedList[A]] =
      for {
        vs <- values
        total <- int(countKey)
        flag <- bool(flagKey)
        _ <- check(vs.size <= total, s"$k keeps ${vs.size} entries but $countKey is $total")
        _ <- check(
          flag == (vs.size < total),
          s"$flagKey is $flag but $k keeps ${vs.size} of $total entries"
        )
        _ <- check(vs.distinct.size == vs.size, s"$k has duplicate entries")
      } yield BoundedList(vs, total, flag)

    val externalIds = array("externalIds").flatMap(xs =>
      traverse(xs.zipWithIndex) { case (x, i) =>
        val at = s"externalIds[$i]"
        x match {
          case ujson.Obj(o) if o.keySet == Set("scheme", "value") =>
            (o("scheme"), o("value")) match {
              case (ujson.Str(s), ujson.Str(v)) =>
                ExternalIdScheme.fromWire(s) match {
                  case None => Left(s"$at.scheme '$s' is not a core ExternalIdScheme")
                  case Some(scheme) =>
                    val id = ExternalId(scheme, v)
                    val errors = ExternalId.validator.errors(id)
                    if (errors.isEmpty) Right(id)
                    else Left(s"$at: ${errors.map(_.message).mkString("; ")}")
                }
              case _ => Left(s"$at has a non-string scheme or value")
            }
          case other => Left(s"$at is not an object {scheme, value}: ${kind(other)}")
        }
      }
    )
    val institutions = array("affiliationInstitutions").flatMap(xs =>
      traverse(xs.zipWithIndex) { case (x, i) =>
        val at = s"affiliationInstitutions[$i]"
        x match {
          case ujson.Obj(o) if o.keySet == Set("institutionId", "name") =>
            (o("institutionId"), o("name")) match {
              case (ujson.Str(id), _)
                  if !StableId.isWellFormed(id, Vector(IdNamespace.Institution)) =>
                Left(s"$at.institutionId is not a core institution ID")
              case (ujson.Str(id), ujson.Null)    => Right(AffiliationInstitution(id, None))
              case (ujson.Str(id), ujson.Str(nm)) => Right(AffiliationInstitution(id, Some(nm)))
              case _ => Left(s"$at has a non-string institutionId or name")
            }
          case other => Left(s"$at is not an object {institutionId, name}: ${kind(other)}")
        }
      }
    )

    for {
      researcherId <- text("researcherId")
      _ <- check(
        StableId.isWellFormed(researcherId, IdNamespace.researcherNamespaces),
        "researcherId is not a core researcher ID"
      )
      nameKey <- text("nameKey")
      displayName <- text("displayName")
      ids <- bounded("externalIds", "externalIdCount", "externalIdsTruncated", externalIds)
      confidence <- field("identityConfidence").flatMap {
        case ujson.Num(d) if d >= 0.0 && d <= 1.0 => Right(d)
        case other => Left(s"identityConfidence is not a number in [0, 1]: ${kind(other)}")
      }
      statusText <- text("resolutionStatus")
      status <- IdentityResolutionStatus
        .fromWire(statusText)
        .toRight(s"resolutionStatus '$statusText' is not MERGED or SINGLETON")
      codes <- bounded(
        "reasonCodes",
        "reasonCodeCount",
        "reasonCodesTruncated",
        strings("reasonCodes")
      )
      mentionCount <- long("mentionCount")
      inst <- bounded(
        "affiliationInstitutions",
        "affiliationInstitutionCount",
        "affiliationInstitutionsTruncated",
        institutions
      )
      _ <- check(
        inst.values.map(_.institutionId).distinct.size == inst.values.size,
        "affiliationInstitutions repeats an institution ID"
      )
      unnamed <- int("affiliationInstitutionsUnnamedCount")
      _ <- check(
        unnamed <= inst.total && unnamed >= inst.values.count(_.name.isEmpty),
        s"affiliationInstitutionsUnnamedCount $unnamed disagrees with the institution list"
      )
      raw <- bounded(
        "affiliationRawStrings",
        "affiliationRawStringCount",
        "affiliationRawStringsTruncated",
        strings("affiliationRawStrings")
      )
      affMentions <- long("affiliationMentionCount")
      _ <- check(
        affMentions <= mentionCount,
        s"affiliationMentionCount $affMentions exceeds mentionCount $mentionCount"
      )
      policy <- text("identityPolicyVersion")
      schema <- text("identitySchemaVersion")
      _ <- check(
        SupportedSchemaVersions.contains(schema),
        s"identitySchemaVersion '$schema' is not one of " +
          SupportedSchemaVersions.toVector.sorted.mkString(", ")
      )
      window <- text(PropertiesWindow)
      _ <- check(
        TimeWindow.parse(window).exists(w => s"${w.startYear}-${w.endYear}" == window),
        s"$PropertiesWindow '$window' is not a canonical window"
      )
      provenance <- provenanceOf(text, optText, strings)
    } yield ResearcherIdentity(
      researcherId,
      nameKey,
      displayName,
      ids,
      confidence,
      status,
      codes,
      mentionCount,
      inst,
      unnamed,
      raw,
      affMentions,
      policy,
      schema,
      window,
      provenance
    )
  }

  private def provenanceOf(
      text: String => Either[String, String],
      optText: String => Either[String, Option[String]],
      strings: String => Either[String, Vector[String]]
  ): Either[String, Provenance] =
    for {
      schema <- text("provenanceSchemaVersion")
      datasetText <- text("provenanceSourceDataset")
      dataset <- SourceType
        .fromWire(datasetText)
        .toRight(s"provenanceSourceDataset '$datasetText' is not a core SourceType")
      record <- text("provenanceSourceRecordId")
      snapshot <- text("provenanceSnapshot")
      runId <- text("provenanceRunId")
      producer <- text("provenanceProducer")
      policy <- optText("provenancePolicyVersion")
      derived <- strings("provenanceDerivedFrom")
      p = Provenance(schema, dataset, record, snapshot, runId, producer, policy, derived)
      errors = Provenance.validator.errors(p)
      _ <- check(
        errors.isEmpty,
        s"provenance: ${errors.map(e => s"${e.path}: ${e.message}").mkString("; ")}"
      )
    } yield p

  private def check(ok: Boolean, why: => String): Either[String, Unit] =
    if (ok) Right(()) else Left(why)

  private def traverse[A, B](xs: Vector[A])(f: A => Either[String, B]): Either[String, Vector[B]] =
    xs.foldLeft[Either[String, Vector[B]]](Right(Vector.empty)) { (acc, x) =>
      acc.flatMap(bs => f(x).map(bs :+ _))
    }

  private def kind(v: ujson.Value): String = v match {
    case _: ujson.Str  => "string"
    case _: ujson.Num  => "number"
    case _: ujson.Bool => "boolean"
    case _: ujson.Arr  => "array"
    case _: ujson.Obj  => "object"
    case _             => "null"
  }
}
