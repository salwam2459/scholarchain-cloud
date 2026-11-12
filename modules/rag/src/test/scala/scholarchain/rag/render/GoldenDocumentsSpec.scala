package scholarchain.rag.render

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.rag.RagTestSupport

/**
 * Pins the exact output of every summary template version for one real row each. A change to a
 * template's output fails here, which is the signal to issue a new template ID (and, because
 * storage refuses different text under an existing vector key, a new index version).
 */
class GoldenDocumentsSpec extends AnyFunSuite {
  import RagTestSupport.*

  private val renderer = new DocumentRenderer(settings(), Fixture.labels)

  /** Golden files are LF text; a CRLF checkout must not change the comparison. */
  private def golden(name: String): String =
    resourceLines(s"scholarchain/rag/golden/$name")
      .map(_.stripSuffix("\r"))
      .mkString("", "\n", "\n")
  private def goldenInput(name: String): String = golden(name).stripSuffix("\n")

  private val picks = Vector(
    (
      "RESEARCHER_PROFILE",
      "researcher-identity:v1:a46a8bb4aee3ca099ae1d5fecedfbbcfb6e4c6637629f9cd97eaf61a44f97b16"
    ),
    (
      "COMMUNITY",
      "community:2020-2026:researcher-identity:v1:4af565546753c939fd865b031e9352181980e274e44363ae7080759601345634"
    ),
    ("COLLABORATION_PATH", "path-query:2020-2026:all-heaviest-edge"),
    ("WORK", "work:v1:dblp:journals/ijns/ShiraniVAAS23")
  )

  test("each summary template renders its golden document and embedding input byte for byte") {
    val docs = picks.map { case (k, s) => renderer.render(Fixture.row(k, s)).toOption.get.head } :+
      renderer
        .render(Fixture.institutionRows.find(_.subjectId.startsWith("institution:v1:0166")).get)
        .toOption
        .get
        .head
    assert(
      docs
        .map(_.template.id)
        .toSet == DocumentTemplate.values.map(_.id).toSet - DocumentTemplate.PaperAbstract.id
    )
    docs.foreach { d =>
      assert(d.text == golden(s"${d.template.id}.txt"), d.template.id)
      assert(
        d.embeddingInput == goldenInput(s"${d.template.id}.embedding-input.txt"),
        d.template.id
      )
    }
  }
}
