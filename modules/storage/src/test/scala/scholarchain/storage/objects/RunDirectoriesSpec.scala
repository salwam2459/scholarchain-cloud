package scholarchain.storage.objects

import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.fakes.{InMemoryObjectStore, TestSupport}
import scholarchain.storage.ports.{ObjectLocation, StorageError}
import scholarchain.storage.retry.RetryPolicy

class RunDirectoriesSpec extends AnyFunSuite {

  test("a local run directory reads files by relative path and refuses escapes") {
    val root = Files.createTempDirectory("sc-run")
    try {
      Files.createDirectories(root.resolve("_reports"))
      Files.write(root.resolve("_reports/run-manifest.json"), TestSupport.utf8("{}"))
      val dir = new LocalRunDirectory(root)
      val src = dir.source("_reports/run-manifest.json").toOption.flatten.get
      assert(
        src.length == 2 && src.openStream().readAllBytes().sameElements(TestSupport.utf8("{}"))
      )
      assert(dir.source("_reports/absent.json") == Right(None))
      Vector("../x", "/etc/passwd", "a\\b", "a//b", "./a").foreach(p =>
        assert(dir.source(p).isLeft, p)
      )
    } finally {
      Files.deleteIfExists(root.resolve("_reports/run-manifest.json"))
      Files.deleteIfExists(root.resolve("_reports"))
      Files.deleteIfExists(root)
    }
  }

  test("an object-store run directory reads under its prefix and retries transient errors") {
    val store = new InMemoryObjectStore
    store.seed(
      ObjectLocation("spark-out", "runs/r1/_reports/x.json"),
      TestSupport.utf8("abc"),
      Map.empty
    )
    store.failNext("HeadObject", StorageError.Transient("HeadObject", "503"))
    store.failNext("GetObject", StorageError.Transient("GetObject", "503"))
    val dir = new ObjectStoreRunDirectory(
      store,
      "spark-out",
      "runs/r1",
      TestSupport.retrier(RetryPolicy(3, 1, 2)),
      _ => ()
    )
    val src = dir.source("_reports/x.json").toOption.flatten.get
    assert(src.length == 3)
    assert(new String(src.openStream().readAllBytes(), "UTF-8") == "abc")
    assert(dir.source("_reports/none.json") == Right(None))
    assert(dir.source("../other/x").isLeft)
  }
}
