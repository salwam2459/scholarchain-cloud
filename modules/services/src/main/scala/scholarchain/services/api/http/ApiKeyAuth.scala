package scholarchain.services.api.http

import java.security.MessageDigest

import scholarchain.services.api.{ApiError, ApiKey, ErrorCode}

/**
 * API-key authentication (the course deployment's method). The key travels in the configured header
 * (`scholarchain.api.auth.header`). The presented value is hashed with SHA-256 and compared with
 * the configured key's digest by `MessageDigest.isEqual`, which takes the same time for every pair
 * of equal-length digests, so neither the key's content nor its length leaks through timing.
 *
 * Missing, repeated, and wrong keys are all 401 UNAUTHORIZED with a `WWW-Authenticate` challenge
 * that names the header. The presented and expected values are never logged or returned.
 */
final class ApiKeyAuth(header: String, expected: ApiKey) {
  def check(req: ApiRequest): Either[ApiError, Unit] =
    req.header(header) match {
      case Vector() =>
        Left(ApiError(ErrorCode.Unauthorized, s"the $header header is required"))
      case Vector(presented) if MessageDigest.isEqual(ApiKey.sha256(presented), expected.digest) =>
        Right(())
      case _ =>
        Left(ApiError(ErrorCode.Unauthorized, "the API key is not valid"))
    }

  /** The challenge sent with every 401. */
  val challenge: String = s"""ApiKey header="$header""""
}
