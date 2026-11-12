package scholarchain.rag.render

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.rag.RagTestSupport
import scholarchain.storage.ports.ExportRow

/**
 * Opt-in check over a whole real Spark run (not part of `sbt check`): set
 * SCHOLARCHAIN_RAG_REAL_RUN_DIR to a run directory holding `jsonl/`. Every semantic-summary row of
 * every window is rendered with labels from the same run's researchers, works, and venues tables;
 * the test fails on any refusal and prints, per index and per document type, the largest document,
 * the longest embedding input, and the filterable-metadata size (rule filter-ids-v1) under the
 * production bounds. Read-only; nothing is embedded or written.
 */
class RealRunRenderSpec extends AnyFunSuite {
  import RagTestSupport.*

  private def files(root: Path, table: String): Vector[Path] = {
    val dir = root.resolve("jsonl").resolve(table)
    Files
      .list(dir)
      .iterator
      .asScala
      .toVector
      .filter(_.getFileName.toString.startsWith("window="))
      .sorted
      .flatMap(w =>
        Files
          .list(w)
          .iterator
          .asScala
          .toVector
          .filter(_.getFileName.toString.endsWith(".json"))
          .sorted
      )
  }

  private def lines(p: Path): Iterator[String] =
    Files.lines(p, StandardCharsets.UTF_8).iterator.asScala.filter(_.nonEmpty)

  private def rows(root: Path, table: String, keep: Set[String]): Iterator[ExportRow] =
    files(root, table).iterator.flatMap(lines).map { l =>
      ExportRow(
        ujson.read(l).obj.iterator.collect { case (k, v) if keep.contains(k) => k -> cell(v) }.toMap
      )
    }

  /** The production bounds the bounded run uses (values in the Phase 8 step 5 report). */
  private val Production =
    """scholarchain.rag.rendering {
      |  max-document-bytes = 32768
      |  max-filter-ids = 8
      |  max-filter-ids-total = 16
      |  max-filterable-bytes = 2048
      |}
      |scholarchain.rag.embedding.max-input-chars = 2048
      |scholarchain.rag.context.max-text-bytes = 32768""".stripMargin

  final private case class Maxima(
      var docs: Long = 0,
      var docBytes: Int = 0,
      var inputChars: Int = 0,
      var inputBytes: Int = 0,
      var filterable: Int = 0,
      var filterIds: Int = 0,
      var atListCap: Long = 0
  )

  test("every semantic-summary row of a real run renders") {
    val dir = sys.env.get("SCHOLARCHAIN_RAG_REAL_RUN_DIR")
    assume(dir.isDefined, "SCHOLARCHAIN_RAG_REAL_RUN_DIR not set")
    val root = Paths.get(dir.get)
    val s = settings(Production)
    val labels = LabelIndex
      .build(
        rows(root, "researchers", Set("researcherId", "displayName", "window")),
        rows(root, "works", Set("workId", "title", "venueId", "window")),
        rows(root, "venues", Set("venueId", "name", "window")),
        maxEntries = 5000000
      )
      .fold(e => fail(e), identity)
    val renderer = new DocumentRenderer(s, labels)
    val counts = scala.collection.mutable.TreeMap.empty[String, Long]
    val byIndex = scala.collection.mutable.TreeMap.empty[String, Maxima]
    val byType = scala.collection.mutable.TreeMap.empty[String, Maxima]
    val refusals = Vector.newBuilder[String]
    var refusedCount = 0L
    var rowsSeen = 0L
    files(root, "semantic-summaries").foreach { f =>
      lines(f).foreach { l =>
        rowsSeen += 1
        val row = sourceRow(ujson.read(l))
        renderer.render(row) match {
          case Left(e) =>
            refusedCount += 1
            if (refusedCount <= 20)
              refusals += s"${row.documentType} ${row.subjectId} ${row.window}: $e"
          case Right(docs) =>
            val window =
              scholarchain.core.TimeWindow.parse(row.window).fold(e => fail(e), identity)
            docs.foreach { d =>
              val k = s"${d.template.index} ${d.template.id} window=${row.window}"
              counts(k) = counts.getOrElse(k, 0L) + 1
              val a = d.attributes
              val ids = a.researcherIds.size + a.communityIds.size + a.topicIds.size +
                a.institutionIds.size
              val filterable = FilterIds.filterableBytes(row.documentType, row.subjectId, window, a)
              val capped = Vector(a.researcherIds, a.communityIds, a.institutionIds)
                .exists(_.size == s.rendering.maxFilterIds)
              Vector(
                byIndex.getOrElseUpdate(d.template.index, Maxima()),
                byType.getOrElseUpdate(row.documentType, Maxima())
              ).foreach { m =>
                m.docs += 1
                m.docBytes = math.max(m.docBytes, d.text.getBytes(StandardCharsets.UTF_8).length)
                m.inputChars = math.max(
                  m.inputChars,
                  d.embeddingInput.codePointCount(0, d.embeddingInput.length)
                )
                m.inputBytes =
                  math.max(m.inputBytes, d.embeddingInput.getBytes(StandardCharsets.UTF_8).length)
                m.filterable = math.max(m.filterable, filterable)
                m.filterIds = math.max(m.filterIds, ids)
                if (capped) m.atListCap += 1
              }
            }
        }
      }
    }
    val refused = refusals.result()
    info(s"rows read: $rowsSeen; label entries: ${labels.size}")
    counts.foreach { case (k, n) => info(s"$k: $n") }
    def show(what: String, ms: scala.collection.Map[String, Maxima]): Unit =
      ms.foreach { case (k, m) =>
        info(
          s"$what $k: documents ${m.docs}; largest document ${m.docBytes} bytes; longest embedding input ${m.inputChars} characters / ${m.inputBytes} bytes; filterable metadata at most ${m.filterable} bytes with at most ${m.filterIds} filter IDs; ${m.atListCap} documents at the per-list cap"
        )
      }
    show("index", byIndex)
    show("type", byType)
    info(s"refused rows: $refusedCount")
    refused.foreach(r => info(r))
    assert(refusedCount == 0L)
    assert(byIndex.values.forall(_.docBytes <= s.rendering.maxDocumentBytes))
    assert(byIndex.values.forall(_.inputChars <= s.embedding.maxInputChars))
    assert(byIndex.values.forall(_.filterable <= s.rendering.maxFilterableBytes))
  }
}
