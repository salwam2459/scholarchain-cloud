package scholarchain.core

import upickle.default.{macroRW, ReadWriter}

/**
 * An external researcher identifier (component of CanonicalResearcher; it carries no provenance of
 * its own because the enclosing record does). `value` is in normalized form for its scheme.
 */
final case class ExternalId(scheme: ExternalIdScheme, value: String)

object ExternalId {
  implicit val rw: ReadWriter[ExternalId] = macroRW

  implicit val validator: Validator[ExternalId] = Validator.instance[ExternalId] { (e, path) =>
    import Checks._
    present(s"$path.scheme", e.scheme) ++ nonEmpty(s"$path.value", e.value) ++
      when((e.scheme ne null) && (e.value ne null)) {
        ResearcherId.normalizeExternal(e.scheme, e.value) match {
          case Left(reason) => error(s"$path.value", ValidationCode.MalformedId, reason)
          case Right(n) =>
            when(n != e.value)(
              error(s"$path.value", ValidationCode.MalformedId, s"not normalized; expected '$n'")
            )
        }
      }
  }
}

/**
 * A resolved researcher identity.
 *
 * Exactly one of `idBasis` (a validated ORCID iD) or `identityAnchor` (the anchor key of a
 * ScholarChain identity) is set, and `researcherId` must equal the ID recomputed from it:
 * [[ResearcherId.orcid]](idBasis.value), giving `researcher:v1:orcid:<iD>`, or
 * [[ResearcherId.identity]](identityPolicyVersion, identityAnchor), giving
 * `researcher-identity:v1:<hex>`. ORCID is the only scheme allowed as `idBasis`; a researcher known
 * only by OpenAlex author IDs or dblp person keys uses an identity anchor, and those IDs go in
 * `externalIds`. When `idBasis` is set it must also appear in `externalIds`. `externalIds` is
 * distinct and holds at most one ORCID iD. `confidence` is the identity resolution confidence in
 * [0, 1].
 */
final case class CanonicalResearcher(
    schemaVersion: String,
    researcherId: String,
    idBasis: Option[ExternalId],
    identityAnchor: Option[String],
    identityPolicyVersion: String,
    displayName: String,
    externalIds: Vector[ExternalId],
    mentionIds: Vector[String],
    confidence: Double,
    provenance: Provenance
)

object CanonicalResearcher {
  implicit val rw: ReadWriter[CanonicalResearcher] = macroRW

  implicit val validator: Validator[CanonicalResearcher] =
    Validator.instance[CanonicalResearcher] { (r, path) =>
      import Checks._
      val basisChecks =
        if ((r.idBasis eq null) || (r.identityAnchor eq null))
          present(s"$path.idBasis", r.idBasis) ++ present(s"$path.identityAnchor", r.identityAnchor)
        else
          (r.idBasis, r.identityAnchor) match {
            case (Some(basis), None) =>
              val basisErrors = nested(s"$path.idBasis", basis)
              val schemeErrors =
                when(
                  (basis ne null) && (basis.scheme ne null) && !ResearcherId.validatedSchemes
                    .contains(basis.scheme)
                )(
                  error(
                    s"$path.idBasis.scheme",
                    ValidationCode.InvalidValue,
                    s"${basis.scheme.wire} is not a validated researcher ID scheme (only orcid); " +
                      "use identityAnchor and a researcher-identity ID"
                  )
                )
              basisErrors ++ schemeErrors ++
                stableId(s"$path.researcherId", r.researcherId, Vector(IdNamespace.Researcher)) ++
                when(
                  basisErrors.isEmpty && schemeErrors.isEmpty &&
                    StableId.isWellFormed(r.researcherId)
                )(
                  recomputedId(
                    s"$path.researcherId",
                    r.researcherId,
                    ResearcherId.external(basis.scheme, basis.value)
                  )
                ) ++
                when(
                  basisErrors.isEmpty && (r.externalIds ne null) && !r.externalIds.contains(basis)
                )(
                  error(
                    s"$path.externalIds",
                    ValidationCode.InvalidValue,
                    "idBasis must also appear in externalIds"
                  )
                )
            case (None, Some(anchor)) =>
              nonEmpty(s"$path.identityAnchor", anchor) ++
                stableId(
                  s"$path.researcherId",
                  r.researcherId,
                  Vector(IdNamespace.ResearcherIdentity)
                ) ++
                when(StableId.isWellFormed(r.researcherId))(
                  recomputedId(
                    s"$path.researcherId",
                    r.researcherId,
                    ResearcherId.identity(r.identityPolicyVersion, anchor)
                  )
                )
            case _ =>
              error(
                s"$path.idBasis",
                ValidationCode.InvalidValue,
                "exactly one of idBasis and identityAnchor must be set"
              )
          }
      schemaVersion(
        s"$path.schemaVersion",
        r.schemaVersion,
        SchemaVersions.CanonicalResearcher
      ) ++
        basisChecks ++
        nonEmpty(s"$path.identityPolicyVersion", r.identityPolicyVersion) ++
        nonEmpty(s"$path.displayName", r.displayName) ++
        each(s"$path.externalIds", r.externalIds)((e, at) => nested(at, e)) ++
        when((r.externalIds ne null) && !r.externalIds.contains(null)) {
          val orcids =
            r.externalIds.filter(_.scheme == ExternalIdScheme.Orcid).map(_.value).distinct
          when(r.externalIds.distinct.size != r.externalIds.size)(
            error(s"$path.externalIds", ValidationCode.InvalidValue, "list contains duplicates")
          ) ++
            when(orcids.size > 1)(
              error(
                s"$path.externalIds",
                ValidationCode.InvalidValue,
                s"conflicting ORCID iDs: ${orcids.mkString(", ")}"
              )
            )
        } ++
        each(s"$path.mentionIds", r.mentionIds)((m, at) =>
          stableId(at, m, Vector(IdNamespace.Mention))
        ) ++
        distinct(s"$path.mentionIds", r.mentionIds) ++
        confidence(s"$path.confidence", r.confidence) ++
        provenance(s"$path.provenance", r.provenance)
    }
}

/**
 * Links one author mention on one work to one canonical researcher. `matchConfidence` is in [0, 1];
 * `matchDecisionId`, when present, points at the MatchDecision that made the link.
 */
final case class AuthorshipRecord(
    schemaVersion: String,
    workId: String,
    researcherId: String,
    mentionId: String,
    authorPosition: Int,
    year: Option[Int],
    matchConfidence: Double,
    matchDecisionId: Option[String],
    provenance: Provenance
)

object AuthorshipRecord {
  implicit val rw: ReadWriter[AuthorshipRecord] = macroRW

  implicit val validator: Validator[AuthorshipRecord] = Validator.instance[AuthorshipRecord] {
    (a, path) =>
      import Checks._
      schemaVersion(s"$path.schemaVersion", a.schemaVersion, SchemaVersions.AuthorshipRecord) ++
        stableId(s"$path.workId", a.workId, Vector(IdNamespace.Work)) ++
        stableId(s"$path.researcherId", a.researcherId, IdNamespace.researcherNamespaces) ++
        stableId(s"$path.mentionId", a.mentionId, Vector(IdNamespace.Mention)) ++
        atLeast(s"$path.authorPosition", a.authorPosition.toLong, 1L) ++
        present(s"$path.year", a.year) ++
        confidence(s"$path.matchConfidence", a.matchConfidence) ++
        optionalStableId(
          s"$path.matchDecisionId",
          a.matchDecisionId,
          Vector(IdNamespace.MatchDecision)
        ) ++
        provenance(s"$path.provenance", a.provenance)
  }
}
