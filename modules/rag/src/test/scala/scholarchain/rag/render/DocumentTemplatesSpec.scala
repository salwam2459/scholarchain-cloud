package scholarchain.rag.render

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.Sha256
import scholarchain.rag.RagTestSupport
import scholarchain.storage.ports.CellValue
import scholarchain.storage.vectors.{VectorKeys, VectorMetadata, VectorMetadataSchema}

class DocumentTemplatesSpec extends AnyFunSuite {
  import RagTestSupport.*

  private val s = settings()
  private val renderer = new DocumentRenderer(s, Fixture.labels)
  private def renderOk(r: scholarchain.storage.ports.VectorSourceRow) =
    renderer.render(r).fold(e => fail(s"${r.documentType} ${r.subjectId}: $e"), identity)

  private val wanli =
    "researcher-identity:v1:97e3c2e33ecb466fd85c4dab9d0638e26510ad64194ccfc6ea766f8b5415d7dc"
  private val moulinesCommunity =
    "community:2020-2026:researcher-identity:v1:19eb8dc5987c15e9a77ae67090655f777a8297df99757972af402dce7baef330"
  private val heaviestPath = "path-query:2020-2026:all-heaviest-edge"
  private val bloom = "work:v1:dblp:conf/dac/LiuYWZYXJG25"

  test(
    "every real fixture row renders, with the template of its document type, and every institution row too"
  ) {
    val all = Fixture.rows
    val docs = all.map(r => r -> renderOk(r))
    docs.foreach { case (r, ds) =>
      assert(ds.size == 1, s"${r.subjectId}: summaries are not chunked")
      val d = ds.head
      assert(d.template.documentType == r.documentType)
      assert(d.template.index == r.index)
      assert(d.chunkId.isEmpty)
    }
    val byTemplate = docs.groupBy(_._2.head.template.id).map { case (t, v) => t -> v.size }
    assert(
      byTemplate == Map(
        "researcher-profile-text-v1" -> 50,
        "collaboration-community-text-v1" -> 20,
        "collaboration-path-text-v1" -> 8,
        "paper-title-venue-text-v1" -> 10,
        "institution-summary-text-v1" -> 15
      )
    )
  }

  test("rendering is deterministic: same inputs give byte-identical text and the same hash") {
    val again = new DocumentRenderer(settings(), Fixture.labels)
    Fixture.rows.foreach { r =>
      val a = renderOk(r).head
      val b = again.render(r).toOption.get.head
      assert(a.text == b.text)
      assert(a.textSha256 == b.textSha256)
      assert(a.textSha256 == Sha256.contentHash(a.text))
      assert(a.embeddingInput == b.embeddingInput)
    }
  }

  test("documents parse back to exactly what was rendered, and only canonical text parses") {
    Fixture.rows.foreach { r =>
      val d = renderOk(r).head
      assert(DocumentCodec.decode(d.text) == Right(d.document))
    }
    val text = renderOk(Fixture.row("RESEARCHER_PROFILE", wanli)).head.text
    assert(DocumentCodec.decode(text.replace("\n", "\r\n")).isLeft)
    assert(DocumentCodec.decode(text.dropRight(1)).isLeft)
    assert(
      DocumentCodec.decode(text.replace("{\"role\":", "{ \"role\":")).isLeft,
      "non-canonical JSON spacing"
    )
    assert(DocumentCodec.decode(text + "#end\n").isLeft)
  }

  test(
    "a researcher profile: name and representative work titles are semantic, every metric is a store fact with evidence"
  ) {
    val d = renderOk(Fixture.row("RESEARCHER_PROFILE", wanli)).head
    val lines = d.text.split("\n").toVector
    assert(
      lines.take(10) == Vector(
        "#scholarchain-document-v1",
        "template researcher-profile-text-v1",
        "index researcher-profile-v1",
        "document-type RESEARCHER_PROFILE",
        s"subject $wanli",
        "window 2020-2026",
        s"source-key ${Fixture.row("RESEARCHER_PROFILE", wanli).sourceKey}",
        "source-version spark-semantic-summary-v1",
        "chunk 1/1",
        DocumentCodec.SemanticMarker
      )
    )
    assert(
      d.document.semantic.head == SemanticLine("name", "Wanli Chang 0001", None, truncated = false)
    )
    assert(d.document.semantic.tail.forall(_.role == "representative-work"))
    assert(d.document.semantic.tail.forall(_.ref.exists(_.startsWith("work:v1:"))))
    val facts = d.document.facts.map(f => f.name -> f).toMap
    assert(facts("publicationCount").value == "21")
    assert(facts("publicationCount").origin == FactOrigin.MetricStore)
    assert(
      facts("publicationCount").evidence ==
        Vector(s"spark:researcher-collaboration-stats/2020-2026/$wanli#publicationCount")
    )
    assert(facts("componentId").origin == FactOrigin.GraphStore)
    assert(facts("resolutionStatus").origin == FactOrigin.SourceRecord)
    assert(facts.contains("coauthor[1].researcherId"))
    assert(!facts.contains("displayName"), "untrusted text is never a store fact")
    assert(d.document.facts.forall(_.evidence.nonEmpty))
    // Store facts quote exactly what Spark wrote.
    val sparkFacts = Fixture
      .json("RESEARCHER_PROFILE", wanli)("facts")
      .arr
      .toVector
      .filterNot(_("untrustedText").bool)
      .map(f => f("name").str -> f("value").str)
    assert(d.document.facts.map(f => f.name -> f.value) == sparkFacts)
  }

  test("the embedding input carries semantic lines only, never store facts") {
    val d = renderOk(Fixture.row("RESEARCHER_PROFILE", wanli)).head
    assert(d.embeddingInput.startsWith("Researcher profile\nname: Wanli Chang 0001\n"))
    assert(d.embeddingInput.split("\n").size == 1 + d.document.semantic.size)
    assert(!d.embeddingInput.contains("publicationCount"))
    assert(!d.embeddingInput.contains("researcher-identity:v1:"))
  }

  test(
    "two profiles that differ only in a metric value have different text but the same embedding input"
  ) {
    val original = Fixture.json("RESEARCHER_PROFILE", wanli)
    val changed = ujson.read(ujson.write(original)).obj
    changed("facts").arr.foreach { f =>
      if (f("name").str == "publicationCount") f("value") = "999"
    }
    val a = renderOk(sourceRow(original)).head
    val b = renderOk(sourceRow(changed)).head
    assert(a.textSha256 != b.textSha256)
    assert(a.embeddingInput == b.embeddingInput)
    assert(embedder().embed(a.embeddingInput) == embedder().embed(b.embeddingInput))
  }

  test(
    "a community document names its members from the label index and lists member IDs as filter attributes"
  ) {
    val d = renderOk(Fixture.row("COMMUNITY", moulinesCommunity)).head
    assert(
      d.document.semantic.head == SemanticLine(
        "representative-member",
        "Éric Moulines",
        Some(
          "researcher-identity:v1:19eb8dc5987c15e9a77ae67090655f777a8297df99757972af402dce7baef330"
        ),
        truncated = false
      )
    )
    assert(d.document.semantic.tail.map(_.role).distinct == Vector("member"))
    assert(d.document.semantic.map(_.value).contains("Thomas Lauvaux"))
    assert(d.attributes.communityIds == Vector(moulinesCommunity))
    assert(d.attributes.researcherIds.size == 5)
    assert(
      d.document.facts.find(_.name == "communitySize").map(_.origin).contains(FactOrigin.GraphStore)
    )
  }

  test(
    "a collaboration path document names source, target, steps, and works; status and hops stay store facts"
  ) {
    val d = renderOk(Fixture.row("COLLABORATION_PATH", heaviestPath)).head
    assert(
      d.document.semantic.take(2).map(l => l.role -> l.value) == Vector(
        "path-source" -> "Gonzalo Alarcón",
        "path-target" -> "Saeid Sanei"
      )
    )
    assert(d.document.semantic.drop(2).forall(_.role == "path-work"))
    val facts = d.document.facts.map(_.name)
    assert(
      facts.contains("status") && facts.contains("distance") && facts.contains("hop[0].edgeId")
    )
    assert(
      d.document.facts.find(_.name == "distance").map(_.origin).contains(FactOrigin.GraphStore)
    )
    assert(!d.embeddingInput.contains("FOUND"))
  }

  test(
    "a path whose endpoints have no label still renders, with its kind phrase as embedding input"
  ) {
    val row = Fixture.row("COLLABORATION_PATH", "path-query:2020-2026:w2010-hub1-lastid")
    val d = renderOk(row).head
    assert(d.embeddingInput.startsWith("Collaboration path"))
    val noLabels = new DocumentRenderer(s, LabelIndex.empty).render(row).toOption.get.head
    assert(noLabels.document.semantic.isEmpty)
    assert(noLabels.embeddingInput == "Collaboration path")
  }

  test("a work without an abstract is a title and venue document") {
    val d = renderOk(Fixture.row("WORK", bloom)).head
    assert(d.template == DocumentTemplate.PaperTitleVenue)
    assert(
      d.document.semantic.map(l => l.role -> l.value) == Vector(
        "title" -> "BLOOM: Bit-Slice Framework for DNN Acceleration with Mixed-Precision.",
        "venue" -> "DAC"
      )
    )
    assert(d.attributes.sources == Vector("DBLP", "SCHOLARCHAIN"))
    assert(d.attributes.researcherIds.nonEmpty)
  }

  test("an institution summary is institution level only: no topic IDs") {
    Fixture.institutionRows.foreach { r =>
      val d = renderOk(r).head
      assert(d.document.semantic.map(_.role) == Vector("institution"))
      assert(d.attributes.institutionIds == Vector(r.subjectId))
      assert(d.attributes.topicIds.isEmpty)
      assert(d.attributes.sources.contains("SCHOLARCHAIN"))
    }
    val cmu = Fixture.institutionRows.find(_.subjectId.startsWith("institution:v1:0166")).get
    assert(renderOk(cmu).head.attributes.sources == Vector("OPENALEX", "SCHOLARCHAIN"))
  }

  test(
    "filter attributes fit storage's vector-metadata-v1 schema and every row has a distinct vector key"
  ) {
    val limits = vectorSettings()
    val keys = Fixture.rows.map { r =>
      val d = renderOk(r).head
      val m = VectorMetadataSchema.encode(
        VectorMetadata(
          r.documentType,
          r.subjectId,
          scholarchain.core.TimeWindow(2020, 2026),
          d.attributes.researcherIds,
          d.attributes.communityIds,
          d.attributes.topicIds,
          d.attributes.institutionIds,
          d.attributes.sources,
          "semantic-context/x/sha256-0.txt",
          d.textSha256,
          s.embedding.modelVersion,
          Fixture.RunId,
          Fixture.Snapshot,
          r.sourceKey,
          r.sourceVersion,
          d.chunkId
        )
      )
      assert(
        VectorMetadataSchema.decode(m, limits).isRight,
        s"${r.subjectId}: ${VectorMetadataSchema.decode(m, limits)}"
      )
      assert(
        VectorMetadataSchema
          .budgetProblems(m, VectorMetadataSchema.NonFilterableKeys, limits)
          .isEmpty
      )
      VectorKeys
        .of(r.index, r.documentType, r.subjectId, r.window, r.sourceKey, d.chunkId)
        .toOption
        .get
    }
    assert(keys.distinct.size == keys.size)
  }

  test(
    "rows are refused, never repaired: wrong index, malformed facts, unknown evidence table, oversized documents"
  ) {
    val profile = Fixture.row("RESEARCHER_PROFILE", wanli)
    assert(
      renderer
        .render(profile.copy(index = "collaboration-path-v1"))
        .left
        .toOption
        .get
        .contains("belongs to researcher-profile-v1")
    )
    assert(
      renderer
        .render(profile.copy(documentType = "TOPIC"))
        .left
        .toOption
        .get
        .contains("no template")
    )
    assert(renderer.render(profile.copy(window = "2020 - 2026")).isLeft)
    assert(
      renderer
        .render(profile.copy(subjectId = "not an id"))
        .left
        .toOption
        .get
        .contains("not one token")
    )
    assert(
      renderer
        .render(profile.copy(subjectId = "community:x"))
        .left
        .toOption
        .get
        .contains("researcher profile subject")
    )
    assert(
      renderer.render(profile.copy(content = CellValue.Null)).left.toOption.get.contains("null")
    )

    val noEvidence = Fixture.json("RESEARCHER_PROFILE", wanli)
    noEvidence("facts").arr(3)("evidence") = ujson.Arr()
    assert(renderer.render(sourceRow(noEvidence)).left.toOption.get.contains("has no evidence"))

    val unknownTable = Fixture.json("RESEARCHER_PROFILE", wanli)
    unknownTable("facts").arr(3)("evidence")(0)("table") = "vector-similarity"
    assert(
      renderer.render(sourceRow(unknownTable)).left.toOption.get.contains("no fact-origin rule")
    )

    val noName = Fixture.json("RESEARCHER_PROFILE", wanli)
    noName("facts") = ujson.Arr.from(noName("facts").arr.filterNot(_("name").str == "displayName"))
    assert(
      renderer.render(sourceRow(noName)).left.toOption.get.contains("required fact displayName")
    )

    val small = new DocumentRenderer(
      settings("scholarchain.rag.rendering.max-document-bytes = 1000"),
      Fixture.labels
    )
    assert(
      small.render(profile).left.toOption.get.contains("above rendering.max-document-bytes 1000")
    )
  }

  test("label lines and filter ID lists are bounded by configuration") {
    val tight = new DocumentRenderer(
      settings("scholarchain.rag.rendering { max-label-lines = 1, max-filter-ids = 2 }"),
      Fixture.labels
    )
    val d = tight.render(Fixture.row("COMMUNITY", moulinesCommunity)).toOption.get.head
    assert(d.document.semantic.map(_.role) == Vector("representative-member", "member"))
    assert(d.attributes.researcherIds.size == 2)
  }
}
