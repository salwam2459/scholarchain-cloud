package scholarchain.storage.objects

import java.io.{InputStream, IOException}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.fakes.{InMemoryObjectStore, RecordingSleeper, TestSupport}
import scholarchain.storage.ports._
import scholarchain.storage.retry.RetryAttempt

class VersionedObjectWriterSpec extends AnyFunSuite {
  import TestSupport._

  private val settings = TestSupport.settings()
  private val loc =
    ObjectLocation("test-curated-bucket", "scholarchain/test/graph/x/part-0.parquet")

  final private class Fixture {
    val store = new InMemoryObjectStore
    val sleeper = new RecordingSleeper
    val retries = scala.collection.mutable.Buffer.empty[RetryAttempt]
    val writer =
      new VersionedObjectWriter(store, TestSupport.retrier(settings.retry, sleeper), settings.s3)
    def write(
        body: Array[Byte],
        expected: Option[String] = None,
        length: Option[Long] = None,
        at: ObjectLocation = loc
    ) =
      writer.write(at, ObjectSource.bytes(body), expected, length, provenance, retries += _)
  }

  private val small = utf8("small parquet bytes")
  private val large = utf8(
    "x" * 70 + "y" * 30
  ) // 100 bytes: above single-put-max-bytes (64), 7 parts of 16

  test("a new object is stored with a conditional create and provenance metadata") {
    val f = new Fixture
    assert(
      f.write(small, Some(sha(small)), Some(small.length.toLong)) == WriteOutcome.Stored(
        loc,
        sha(small),
        small.length.toLong
      )
    )
    val meta = ObjectMetadata.decode(f.store.objects(loc).metadata).toOption.get
    assert(
      meta.sha256 == sha(
        small
      ) && meta.contentLength == small.length && meta.provenance == provenance
    )
    assert(f.store.bodyOf(loc).get.sameElements(small))
  }

  test("reloading the same content is a no-op: no write call, outcome Unchanged") {
    val f = new Fixture
    f.write(small, Some(sha(small)))
    val putsBefore = f.store.count("PutObject")
    assert(
      f.write(small, Some(sha(small))) == WriteOutcome.Unchanged(
        loc,
        sha(small),
        small.length.toLong
      )
    )
    assert(f.write(small, None) == WriteOutcome.Unchanged(loc, sha(small), small.length.toLong))
    assert(f.store.count("PutObject") == putsBefore)
    assert(f.store.count("CreateMultipartUpload") == 0)
  }

  test("different content under an existing versioned key is rejected and the original is kept") {
    val f = new Fixture
    f.write(small, Some(sha(small)))
    val other = utf8("different bytes")
    f.write(other, Some(sha(other))) match {
      case WriteOutcome.Rejected(`loc`, RejectReason.KeyConflict, detail) =>
        assert(detail.contains(sha(small)))
      case o => fail(s"unexpected $o")
    }
    f.write(other, None) match {
      case WriteOutcome.Rejected(_, RejectReason.KeyConflict, _) => succeed
      case o                                                     => fail(s"unexpected $o")
    }
    assert(f.store.bodyOf(loc).get.sameElements(small))
  }

  test("an existing object without ScholarChain metadata is a conflict, never overwritten") {
    val f = new Fixture
    f.store.seed(loc, small, Map("owner" -> "someone-else"))
    f.write(small, Some(sha(small))) match {
      case WriteOutcome.Rejected(_, RejectReason.KeyConflict, d) =>
        assert(d.contains("without valid ScholarChain metadata"))
      case o => fail(s"unexpected $o")
    }
    assert(f.store.objects(loc).metadata == Map("owner" -> "someone-else"))
  }

  test("content that does not hash to the declared hash is rejected and nothing is written") {
    val f = new Fixture
    val declared = sha(utf8("what spark wrote"))
    f.write(small, Some(declared)) match {
      case WriteOutcome.Rejected(_, RejectReason.HashMismatch, d) => assert(d.contains(declared))
      case o                                                      => fail(s"unexpected $o")
    }
    assert(f.store.objects.isEmpty)
    assert(f.store.count("PutObject") == 0)
  }

  test("a declared length that differs from the source is rejected") {
    val f = new Fixture
    assert(
      f.write(small, Some(sha(small)), Some(small.length + 1L)).isInstanceOf[WriteOutcome.Rejected]
    )
    assert(f.store.objects.isEmpty)
  }

  test("a source that yields more bytes than its declared length is rejected") {
    val f = new Fixture
    val lying = new ObjectSource {
      def length: Long = 4
      def openStream(): InputStream = new java.io.ByteArrayInputStream(small)
    }
    f.writer.write(loc, lying, None, None, provenance, _ => ()) match {
      case WriteOutcome.Rejected(_, RejectReason.LengthMismatch, _) => succeed
      case o                                                        => fail(s"unexpected $o")
    }
    assert(f.store.objects.isEmpty)
  }

  test("a store-side checksum failure (BadDigest) is a hash mismatch, not a retry") {
    val f = new Fixture
    f.store.failNext("PutObject", StorageError.Integrity("PutObject", "BadDigest"))
    f.write(small, Some(sha(small))) match {
      case WriteOutcome.Rejected(_, RejectReason.HashMismatch, _) => succeed
      case o                                                      => fail(s"unexpected $o")
    }
    assert(f.store.count("PutObject") == 1)
  }

  test("transient PUT failures are retried with backoff and then succeed") {
    val f = new Fixture
    f.store.failNext("PutObject", StorageError.Transient("PutObject", "503 SlowDown"), times = 2)
    assert(f.write(small, Some(sha(small))).isInstanceOf[WriteOutcome.Stored])
    assert(f.store.count("PutObject") == 3)
    assert(f.retries.map(r => (r.operation, r.attempt)) == Seq(("PutObject", 1), ("PutObject", 2)))
    assert(f.sleeper.delays == Seq(100L, 200L))
  }

  test("persistent transient failures stop at max-attempts and are reported as a store failure") {
    val f = new Fixture
    f.store.failNext("PutObject", StorageError.Transient("PutObject", "500"), times = 10)
    f.write(small, Some(sha(small))) match {
      case WriteOutcome.Rejected(_, RejectReason.StoreFailure, d) =>
        assert(d.contains("gave up after 3 attempts"))
      case o => fail(s"unexpected $o")
    }
    assert(f.store.count("PutObject") == settings.retry.maxAttempts)
  }

  test("a lost PUT response (retry sees 412) resolves to Unchanged by hash comparison") {
    // Simulate a concurrent writer that stored identical content between HEAD and PUT.
    val racing = new InMemoryObjectStore {
      override def head(location: ObjectLocation) = {
        val r = super.head(location)
        if (!objects.contains(location))
          seed(
            location,
            small,
            ObjectMetadata.encode(StoredMetadata(sha(small), small.length.toLong, provenance))
          )
        r
      }
    }
    val w = new VersionedObjectWriter(racing, TestSupport.retrier(settings.retry), settings.s3)
    assert(
      w.write(loc, ObjectSource.bytes(small), Some(sha(small)), None, provenance, _ => ()) ==
        WriteOutcome.Unchanged(loc, sha(small), small.length.toLong)
    )
  }

  test("a race with different content after HEAD is a conflict (412 then compare)") {
    val racing = new InMemoryObjectStore {
      override def head(location: ObjectLocation) = {
        val r = super.head(location)
        val other = utf8("other")
        if (!objects.contains(location))
          seed(
            location,
            other,
            ObjectMetadata.encode(StoredMetadata(sha(other), other.length.toLong, provenance))
          )
        r
      }
    }
    val w = new VersionedObjectWriter(racing, TestSupport.retrier(settings.retry), settings.s3)
    w.write(loc, ObjectSource.bytes(small), Some(sha(small)), None, provenance, _ => ()) match {
      case WriteOutcome.Rejected(_, RejectReason.KeyConflict, _) => succeed
      case o                                                     => fail(s"unexpected $o")
    }
  }

  test(
    "objects above single-put-max-bytes use multipart with part-size parts and verify the total hash"
  ) {
    val f = new Fixture
    assert(f.write(large, Some(sha(large))) == WriteOutcome.Stored(loc, sha(large), 100L))
    assert(f.store.count("PutObject") == 0)
    assert(f.store.count("UploadPart") == 7)
    assert(f.store.bodyOf(loc).get.sameElements(large))
    assert(ObjectMetadata.decode(f.store.objects(loc).metadata).toOption.get.sha256 == sha(large))
    // Reload: no new upload.
    assert(f.write(large, Some(sha(large))).isInstanceOf[WriteOutcome.Unchanged])
    assert(f.store.count("CreateMultipartUpload") == 1)
  }

  test(
    "a multipart body whose total hash differs from the declared hash is aborted, never completed"
  ) {
    val f = new Fixture
    f.write(large, Some(sha(small))) match {
      case WriteOutcome.Rejected(_, RejectReason.HashMismatch, _) => succeed
      case o                                                      => fail(s"unexpected $o")
    }
    assert(f.store.count("CompleteMultipartUpload") == 0)
    assert(f.store.aborted.size == 1 && f.store.uploads.isEmpty && f.store.objects.isEmpty)
  }

  test("a multipart part that fails permanently aborts the upload") {
    val f = new Fixture
    f.store.failNext("UploadPart", StorageError.Permanent("UploadPart", "403"))
    f.write(large, Some(sha(large))) match {
      case WriteOutcome.Rejected(_, RejectReason.StoreFailure, _) => succeed
      case o                                                      => fail(s"unexpected $o")
    }
    assert(f.store.aborted.size == 1 && f.store.objects.isEmpty)
  }

  test("a source read failure during multipart aborts the upload") {
    val f = new Fixture
    val broken = new ObjectSource {
      def length: Long = 100
      def openStream(): InputStream = new InputStream {
        private var n = 0
        def read(): Int = { n += 1; if (n > 20) throw new IOException("disk gone") else 'x'.toInt }
      }
    }
    f.writer.write(loc, broken, Some(sha(large)), None, provenance, _ => ()) match {
      case WriteOutcome.Rejected(_, RejectReason.SourceUnreadable, d) =>
        assert(d.contains("disk gone"))
      case o => fail(s"unexpected $o")
    }
    assert(f.store.aborted.size == 1 && f.store.objects.isEmpty)
  }

  test(
    "objects above max-object-bytes, oversized keys, and bad metadata are rejected before any call"
  ) {
    val f = new Fixture
    val huge = new ObjectSource {
      def length: Long = settings.s3.maxObjectBytes + 1
      def openStream(): InputStream = throw new IOException("must not be read")
    }
    assert(
      f.writer
        .write(loc, huge, None, None, provenance, _ => ())
        .asInstanceOf[WriteOutcome.Rejected]
        .reason == RejectReason.TooLarge
    )
    val longKey = loc.copy(key = "k" * (settings.s3.maxKeyBytes + 1))
    assert(
      f.write(small, at = longKey)
        .asInstanceOf[WriteOutcome.Rejected]
        .reason == RejectReason.InvalidKey
    )
    val badProv = provenance.copy(sourceRef = "café")
    assert(
      f.writer
        .write(loc, ObjectSource.bytes(small), None, None, badProv, _ => ())
        .asInstanceOf[WriteOutcome.Rejected]
        .reason ==
        RejectReason.InvalidMetadata
    )
    assert(f.store.calls.isEmpty)
  }
}
