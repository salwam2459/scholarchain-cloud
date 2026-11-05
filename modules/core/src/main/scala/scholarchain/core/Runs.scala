package scholarchain.core

import upickle.default.{macroRW, ReadWriter}

/**
 * The immutable manifest of one pipeline run attempt. The run ID is stored here.
 *
 * `inputFingerprint` must equal [[RunFingerprint.of]](stage, codeVersion, inputManifestDigest,
 * configDigest); it is the same for every attempt with identical inputs. `attemptNonce` is the
 * caller-supplied 128-bit attempt part (32 lowercase hex, see [[RunNonce]]). `runId` must equal
 * [[RunId.fromFingerprint]](inputFingerprint, attemptNonce), so each attempt has its own run ID.
 * `startedAt` is an ISO-8601 UTC instant that is recorded for audit but is not part of any ID.
 * `provenance.runId` must equal `runId`.
 */
final case class RunManifest(
    schemaVersion: String,
    runId: String,
    attemptNonce: String,
    inputFingerprint: String,
    stage: String,
    codeVersion: String,
    inputManifestDigest: String,
    configDigest: String,
    startedAt: String,
    provenance: Provenance
)

object RunManifest {
  implicit val rw: ReadWriter[RunManifest] = macroRW

  implicit val validator: Validator[RunManifest] = Validator.instance[RunManifest] { (m, path) =>
    import Checks._
    val digestChecks =
      contentHash(s"$path.inputManifestDigest", Option(m.inputManifestDigest)) ++
        present(s"$path.inputManifestDigest", m.inputManifestDigest) ++
        contentHash(s"$path.configDigest", Option(m.configDigest)) ++
        present(s"$path.configDigest", m.configDigest)
    val fingerprintChecks =
      present(s"$path.inputFingerprint", m.inputFingerprint) ++
        when(
          (m.inputFingerprint ne null) && digestChecks.isEmpty && (m.stage ne null) &&
            (m.codeVersion ne null)
        )(
          RunFingerprint.of(m.stage, m.codeVersion, m.inputManifestDigest, m.configDigest) match {
            case Left(reason) =>
              error(s"$path.inputFingerprint", ValidationCode.IdMismatch, reason)
            case Right(expected) =>
              when(expected != m.inputFingerprint)(
                error(
                  s"$path.inputFingerprint",
                  ValidationCode.IdMismatch,
                  s"stored fingerprint '${m.inputFingerprint}' != recomputed '$expected'"
                )
              )
          }
        )
    val nonceChecks =
      if (m.attemptNonce eq null) present(s"$path.attemptNonce", m.attemptNonce)
      else
        when(!RunNonce.isValid(m.attemptNonce))(
          error(
            s"$path.attemptNonce",
            ValidationCode.MalformedId,
            "attemptNonce must be 32 lowercase hex characters (128 bits)"
          )
        )
    schemaVersion(s"$path.schemaVersion", m.schemaVersion, SchemaVersions.RunManifest) ++
      stableId(s"$path.runId", m.runId, Vector(IdNamespace.Run)) ++
      nonceChecks ++
      nonEmpty(s"$path.stage", m.stage) ++
      nonEmpty(s"$path.codeVersion", m.codeVersion) ++
      digestChecks ++
      fingerprintChecks ++
      when(
        RunId.isWellFormed(m.runId) && nonceChecks.isEmpty && fingerprintChecks.isEmpty &&
          Sha256.isContentHash(m.inputFingerprint)
      )(
        recomputedId(
          s"$path.runId",
          m.runId,
          RunId.fromFingerprint(m.inputFingerprint, m.attemptNonce)
        )
      ) ++
      instant(s"$path.startedAt", m.startedAt) ++
      when((m.provenance ne null) && (m.provenance.runId ne null) && m.provenance.runId != m.runId)(
        error(s"$path.runId", ValidationCode.InvalidValue, "runId differs from provenance.runId")
      ) ++
      provenance(s"$path.provenance", m.provenance)
  }
}
