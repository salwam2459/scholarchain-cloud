package scholarchain.storage.config

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite

class RowSourceSettingsSpec extends AnyFunSuite {
  private def parse(s: String) = ConfigFactory.parseString(s).resolve()

  test("the JSON Lines and key-scan bounds are read from configuration") {
    val c = parse(
      """scholarchain.storage-loader.jsonl { read-buffer-bytes = 65536, max-line-bytes = 1048576 }
        |scholarchain.storage-loader.item-key-scan { max-rows-per-table = 250000 }
        |""".stripMargin
    )
    assert(RowSourceSettings.jsonLines(c) == Right(JsonLinesSettings(65536, 1048576)))
    assert(RowSourceSettings.itemKeyScan(c) == Right(ItemKeyScanSettings(250000)))
  }

  test("loading fails closed: a missing key, the placeholder, a non-integer, or a value below 1") {
    val missing = RowSourceSettings.jsonLines(
      parse("scholarchain.storage-loader.jsonl { read-buffer-bytes = 10 }")
    )
    assert(missing.left.exists(_.exists(_.contains("jsonl.max-line-bytes"))))
    val unset = RowSourceSettings.jsonLines(
      parse(
        """scholarchain.storage-loader.jsonl { read-buffer-bytes = "__UNSET__", max-line-bytes = 0 }"""
      )
    )
    assert(
      unset.left.exists(e =>
        e.exists(_.contains("__UNSET__")) && e.exists(_.contains("must be >= 1"))
      )
    )
    val text = RowSourceSettings.itemKeyScan(
      parse("""scholarchain.storage-loader.item-key-scan { max-rows-per-table = "many" }""")
    )
    assert(text.left.exists(_.exists(_.contains("not an integer"))))
    assert(RowSourceSettings.itemKeyScan(parse("")).isLeft)
  }
}
