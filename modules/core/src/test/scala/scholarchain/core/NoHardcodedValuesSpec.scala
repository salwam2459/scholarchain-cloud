package scholarchain.core

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

/**
 * Guards the "configuration is externalized" law for core's production sources and resources: no S3
 * URIs, ARNs, AWS endpoints, 12-digit account IDs, or URLs other than the identifier resolver
 * prefixes that normalization strips.
 */
class NoHardcodedValuesSpec extends AnyFunSuite {

  private val mainDir: File = {
    val candidates = Vector(
      new File("modules/core/src/main"),
      new File(System.getProperty("user.dir"), "modules/core/src/main")
    )
    candidates
      .find(_.isDirectory)
      .getOrElse(
        fail(s"core main sources not found from ${System.getProperty("user.dir")}")
      )
  }

  private def files(dir: File): Vector[File] =
    Option(dir.listFiles()).toVector.flatten.flatMap(f =>
      if (f.isDirectory) files(f) else Vector(f)
    )

  /** Resolver prefixes stripped during ID normalization; they are not endpoints of this system. */
  private val allowedUrls = Set(
    "https://doi.org/",
    "http://doi.org/",
    "https://dx.doi.org/",
    "http://dx.doi.org/",
    "https://openalex.org/",
    "http://openalex.org/",
    "https://orcid.org/",
    "http://orcid.org/"
  )

  private val forbidden = Vector(
    "s3://" -> "S3 URI",
    "arn:aws" -> "ARN",
    "amazonaws.com" -> "AWS endpoint"
  )

  test("core main sources and resources contain no hardcoded cloud locations or account IDs") {
    val sources =
      files(mainDir).filter(f => f.getName.endsWith(".scala") || f.getName.endsWith(".conf"))
    assert(sources.nonEmpty)
    val findings = sources.flatMap { f =>
      val text = new String(Files.readAllBytes(f.toPath), StandardCharsets.UTF_8)
      val literal = forbidden.collect { case (s, what) if text.contains(s) => s"$what '$s'" }
      val accountIds =
        "(?<![0-9a-f])[0-9]{12}(?![0-9a-f])".r.findAllIn(text).map(m => s"12-digit number $m")
      val urls = "https?://[^\\s\"`)]*".r
        .findAllIn(text)
        .filterNot(allowedUrls.contains)
        .map(u => s"URL $u")
      (literal ++ accountIds ++ urls).map(x => s"${f.getName}: $x")
    }
    assert(findings.isEmpty, findings.mkString("\n"))
  }
}
