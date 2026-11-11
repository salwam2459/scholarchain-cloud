package scholarchain.storage.s3vectors

import org.scalatest.funsuite.AnyFunSuite
import software.amazon.awssdk.core.document.Document
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.s3vectors.model.{
  AccessDeniedException,
  NotFoundException,
  ServiceQuotaExceededException,
  TooManyRequestsException,
  ValidationException
}

import scala.jdk.CollectionConverters._

import scholarchain.storage.fakes.VectorFixtures
import scholarchain.storage.ports._
import scholarchain.storage.vectors.{VectorFilters, VectorMetadataSchema}

/** SDK conversions and error mapping of the S3 Vectors adapters (no network). */
class S3VectorsAdaptersSpec extends AnyFunSuite {

  test("metadata survives the conversion to an SDK document and back") {
    val m = Map[String, MetadataValue](
      "docType" -> MetadataValue.Str("RESEARCHER_PROFILE"),
      "windowStart" -> MetadataValue.Num(2001),
      "flag" -> MetadataValue.Bool(true),
      "researcherIds" -> MetadataValue.StrList(Vector(VectorFixtures.A, VectorFixtures.B))
    )
    assert(S3Vectors.metadataOf("k", S3Vectors.documentOf(m)) == m)
  }

  test("vector data keeps every float32 component in order") {
    val v = Vector(0.25f, -1.5f, 3.0e-7f, 42f)
    assert(S3Vectors.dataOf(v).float32().asScala.map(_.floatValue()).toVector == v)
  }

  test("metadata types the schema never writes fail the call instead of being coerced") {
    val float = Document.fromMap(Map("windowStart" -> Document.fromNumber(2001.5)).asJava)
    assert(scala.util.Try(S3Vectors.metadataOf("k", float)).isFailure)
    val mixed = Document.fromMap(
      Map(
        "sources" -> Document.fromList(
          java.util.List.of(Document.fromString("DBLP"), Document.fromNumber(1))
        )
      ).asJava
    )
    assert(scala.util.Try(S3Vectors.metadataOf("k", mixed)).isFailure)
    assert(
      S3Vectors.attempt("GetVectors")(S3Vectors.metadataOf("k", Document.fromString("x"))).isLeft
    )
  }

  test("a rendered filter becomes an SDK document with integral years") {
    val f = VectorFilters
      .render(
        VectorFilters.all(
          VectorFilters.researcher(VectorFixtures.A),
          VectorFilters.windowWithin(scholarchain.core.TimeWindow(2001, 2002))
        ),
        8
      )
      .toOption
      .get
    val d = S3Vectors.json(f)
    val parts = d.asMap().get("$and").asList().asScala
    assert(parts.size == 3)
    val start = parts(1).asMap().get(VectorMetadataSchema.WindowStart).asMap().get("$gte")
    assert(start.isNumber && start.asNumber().longValue() == 2001L)
    assert(
      parts(0)
        .asMap()
        .get("researcherIds")
        .asMap()
        .get("$in")
        .asList()
        .get(0)
        .asString() == VectorFixtures.A
    )
  }

  test(
    "throttling and server errors are transient; validation, access, and quota errors are permanent"
  ) {
    def status(b: software.amazon.awssdk.awscore.exception.AwsServiceException.Builder, code: Int) =
      b.statusCode(code).message("m").build()
    assert(
      S3Vectors.classify("PutVectors", status(TooManyRequestsException.builder(), 429)).transient
    )
    assert(!S3Vectors.classify("PutVectors", status(ValidationException.builder(), 400)).transient)
    assert(
      !S3Vectors.classify("PutVectors", status(AccessDeniedException.builder(), 403)).transient
    )
    assert(
      !S3Vectors
        .classify("PutVectors", status(ServiceQuotaExceededException.builder(), 402))
        .transient
    )
    assert(
      S3Vectors
        .classify("GetIndex", status(NotFoundException.builder(), 404))
        .isInstanceOf[StorageError.NotFound]
    )
    val io =
      SdkClientException.builder().message("reset").cause(new java.io.IOException("reset")).build()
    assert(S3Vectors.classify("QueryVectors", io).transient)
  }
}
