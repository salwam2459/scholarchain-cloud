package scholarchain.rag.render

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{ChunkId, Sha256}
import scholarchain.rag.{ChunkingSettings, RagTestSupport}
import scholarchain.core.SourceType

class ChunkingSpec extends AnyFunSuite {
  import RagTestSupport.*

  private val policy = ChunkingSettings(60, 1, 10, Vector(SourceType.OpenAlex))
  private def len(s: String) = s.codePointCount(0, s.length)

  test(
    "sentences are packed greedily up to max-chunk-chars, with the configured sentence overlap"
  ) {
    val text = "One two three. Four five six! Seven eight nine? Ten eleven twelve. Thirteen."
    val chunks = Chunking.split(text, policy.copy(maxChunkChars = 32)).toOption.get
    // "Four five six!" (14) carries over because it fits with the next sentence (32 <= 32);
    // "Seven eight nine?" (17) does not fit with "Ten eleven twelve." (18), so no overlap there.
    assert(
      chunks == Vector(
        "One two three. Four five six!",
        "Four five six! Seven eight nine?",
        "Ten eleven twelve. Thirteen."
      )
    )
    assert(chunks.forall(c => len(c) <= 32))
    val noOverlap =
      Chunking.split(text, policy.copy(maxChunkChars = 32, overlapSentences = 0)).toOption.get
    assert(noOverlap.mkString(" ") == text)
  }

  test("a sentence longer than the bound is cut at a space, or at the bound when it has none") {
    val long = ("word " * 40).trim + "."
    val chunks =
      Chunking.split(long, policy.copy(maxChunkChars = 50, overlapSentences = 0)).toOption.get
    assert(chunks.forall(c => len(c) <= 50))
    assert(chunks.mkString(" ") == long)
    val noSpace = "x" * 130
    assert(
      Chunking.split(noSpace, policy.copy(maxChunkChars = 50)).toOption.get.map(len) == Vector(
        50,
        50,
        30
      )
    )
  }

  test("splitting is deterministic and more than max-chunks-per-document is refused") {
    val text = (1 to 30).map(i => s"Sentence number $i is here.").mkString(" ")
    val roomy = policy.copy(maxChunksPerDocument = 100)
    assert(Chunking.split(text, roomy).isRight)
    assert(Chunking.split(text, roomy) == Chunking.split(text, roomy))
    assert(
      Chunking
        .split(text, policy.copy(maxChunksPerDocument = 2))
        .left
        .toOption
        .get
        .contains("above max-chunks-per-document 2")
    )
    assert(Chunking.split("   ", policy).isLeft)
  }

  private val bloom = "work:v1:dblp:conf/dac/LiuYWZYXJG25"
  private def workWithAbstract(text: String, source: String) = {
    val j = Fixture.json("WORK", bloom)
    j("facts").arr.append(
      fact("abstract", text, untrusted = true, "works", "2020-2026", bloom, "abstract")
    )
    j("facts").arr.append(
      fact(
        "abstractSource",
        source,
        untrusted = false,
        "works",
        "2020-2026",
        bloom,
        "abstractSource"
      )
    )
    sourceRow(j)
  }
  private val abstractText =
    (1 to 12)
      .map(i => s"This abstract sentence $i describes bit-slice acceleration of networks.")
      .mkString(" ")

  test(
    "a permitted abstract becomes chunk documents with core chunk IDs, title and venue in each"
  ) {
    val s = settings()
    val docs = new DocumentRenderer(s, Fixture.labels)
      .render(workWithAbstract(abstractText, "OPENALEX"))
      .toOption
      .get
    assert(docs.size > 1 && docs.size <= s.chunking.maxChunksPerDocument)
    docs.zipWithIndex.foreach { case (d, i) =>
      assert(d.template == DocumentTemplate.PaperAbstract)
      assert(d.document.header.chunkOrdinal == i && d.document.header.chunkCount == docs.size)
      val part = d.document.semantic.find(_.role == "abstract").get.value
      assert(len(part) <= s.chunking.maxChunkChars)
      assert(d.document.semantic.map(_.role).take(2) == Vector("title", "venue"))
      assert(
        d.chunkId == ChunkId
          .of(bloom, "spark-semantic-summary-v1", "WORK", i, Sha256.contentHash(part))
          .toOption
      )
    }
    assert(docs.flatMap(_.chunkId).distinct.size == docs.size)
    val again = new DocumentRenderer(settings(), Fixture.labels)
      .render(workWithAbstract(abstractText, "OPENALEX"))
      .toOption
      .get
    assert(again.map(_.text) == docs.map(_.text))
  }

  test("an abstract from a source that is not permitted is not rendered at all") {
    val docs = new DocumentRenderer(settings(), Fixture.labels)
      .render(workWithAbstract(abstractText, "CROSSREF"))
      .toOption
      .get
    assert(docs.size == 1)
    assert(docs.head.template == DocumentTemplate.PaperTitleVenue)
    assert(!docs.head.text.contains("This abstract sentence"))
    val none = new DocumentRenderer(
      settings("scholarchain.rag.chunking.permitted-abstract-sources = []"),
      Fixture.labels
    ).render(workWithAbstract(abstractText, "OPENALEX")).toOption.get
    assert(none.map(_.template) == Vector(DocumentTemplate.PaperTitleVenue))
  }

  test("an abstract that needs too many chunks refuses the row instead of truncating") {
    val tight = new DocumentRenderer(
      settings("scholarchain.rag.chunking.max-chunks-per-document = 2"),
      Fixture.labels
    )
    assert(
      tight
        .render(workWithAbstract(abstractText, "OPENALEX"))
        .left
        .toOption
        .get
        .contains("max-chunks-per-document")
    )
  }
}
