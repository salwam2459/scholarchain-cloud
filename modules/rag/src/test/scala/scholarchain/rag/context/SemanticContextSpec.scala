package scholarchain.rag.context

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.rag.RagTestSupport
import scholarchain.rag.retrieval.SemanticRetriever
import scholarchain.storage.ports.{TextReference, VectorHit}

class SemanticContextSpec extends AnyFunSuite {
  import RagTestSupport.*

  private val s = settings()
  private val index = {
    val i = new InMemoryVectorIndex()
    assert(ingest(i, provider(s), Fixture.rows).isEmpty)
    i
  }
  private val retriever = new SemanticRetriever(embedder(s), s.embedding, index)
  private def hits(idx: String, q: String, k: Int = 3) =
    retriever.search(idx, q, k, None).fold(e => fail(e), identity).map(h => idx -> h)
  private def builder(reader: TextReader = index) =
    new SemanticContextBuilder(s.context, s.embedding.modelVersion, reader)

  test(
    "items carry checked identity, the text pointer, untrusted semantic lines, and marked store facts"
  ) {
    val ctx = builder().build("q-1", hits("researcher-profile-v1", "Wanli Chang"))
    assert(ctx.dropped.isEmpty)
    val top = ctx.items.head
    assert(top.contextId == "S1" && top.rank == 1)
    assert(
      top.subjectId == "researcher-identity:v1:97e3c2e33ecb466fd85c4dab9d0638e26510ad64194ccfc6ea766f8b5415d7dc"
    )
    assert(top.window == "2020-2026")
    assert(top.templateId == "researcher-profile-text-v1")
    assert(top.semantic.head.value == "Wanli Chang 0001")
    assert(
      top.storeFacts.find(_.name == "publicationCount").map(f => (f.value, f.origin.wire)) ==
        Some(("21", "METRIC_STORE"))
    )
    val json = SemanticContext.toJson(ctx)
    assert(json("schemaVersion").str == "semantic-context-v1")
    assert(json("policy").str == "semantic-context-policy-v1")
    val item = json("items")(0)
    assert(item("retrieval")("use").str == "RANKING_ONLY")
    assert(item("semantic").arr.forall(_("trust").str == "UNTRUSTED_SOURCE_TEXT"))
    assert(
      item("storeFacts").arr.forall(f =>
        f("use").str == "CITE_EVIDENCE_AFTER_STORE_VERIFICATION" && f("evidence").arr.nonEmpty
      )
    )
    // The text pointer leads back to the exact text that was embedded.
    val ref = top.text
    val bytes = index.read(ref, Long.MaxValue).toOption.flatten.get
    assert("sha256:" + scholarchain.core.Sha256.hex(bytes) == ref.sha256)
  }

  test("the rendered context is deterministic") {
    val a = SemanticContext.render(
      builder().build("q-1", hits("collaboration-community-v1", "Natsue Yoshimura"))
    )
    val b = SemanticContext.render(
      builder().build("q-1", hits("collaboration-community-v1", "Natsue Yoshimura"))
    )
    assert(a == b)
  }

  test("hits failing an integrity check are dropped with a reason and never reach the agent") {
    val good = hits("paper-abstract-v1", "bit-slice DNN acceleration", 1).head
    val (idx, h) = good
    def one(hit: VectorHit, reader: TextReader = index) =
      builder(reader).build("q", Vector(idx -> hit))

    val otherModel = one(
      h.copy(modelVersion = "embedding-model-v1|bedrock|m|dim=512|normalized|embedding-input-v1")
    )
    assert(
      otherModel.items.isEmpty && otherModel.dropped.head.reason == DropReason.ModelVersionMismatch
    )

    val missing = one(h.copy(text = TextReference(h.text.bucket, "nope.txt", h.text.sha256)))
    assert(missing.dropped.head.reason == DropReason.TextUnavailable)

    val wrongHash = one(h.copy(text = h.text.copy(sha256 = "sha256:" + "0" * 64)))
    assert(wrongHash.dropped.head.reason == DropReason.TextHashMismatch)

    val tampered = new TextReader {
      def read(ref: TextReference, maxBytes: Long) =
        Right(Some("not a document\n".getBytes(StandardCharsets.UTF_8)))
    }
    val malformed = one(
      h.copy(text = h.text.copy(sha256 = scholarchain.core.Sha256.contentHash("not a document\n"))),
      tampered
    )
    assert(malformed.dropped.head.reason == DropReason.MalformedDocument)

    val swapped = one(h.copy(subjectId = "work:v1:dblp:conf/dac/Other99"))
    assert(swapped.dropped.head.reason == DropReason.IdentityMismatch)

    val wrongIndex = builder().build("q", Vector("researcher-profile-v1" -> h))
    assert(wrongIndex.dropped.head.reason == DropReason.IdentityMismatch)
  }

  test("context size is bounded: items, semantic lines, and store facts per item") {
    val tight = new SemanticContextBuilder(
      s.context.copy(maxItems = 2, maxSemanticLinesPerItem = 1, maxStoreFactsPerItem = 3),
      s.embedding.modelVersion,
      index
    )
    val ctx = tight.build("q", hits("researcher-profile-v1", "Wanli Chang", 4))
    assert(ctx.items.size == 2)
    assert(ctx.dropped.map(_.reason).distinct == Vector(DropReason.OverItemBound))
    assert(ctx.items.forall(i => i.semantic.size <= 1 && i.storeFacts.size <= 3 && i.truncated))
  }

  /** The repository root: the nearest ancestor of the working directory holding `prompts/`. */
  private def repoRoot: Path = {
    var p = Paths.get("").toAbsolutePath
    while (p != null && !Files.isDirectory(p.resolve("prompts/schemas"))) p = p.getParent
    assert(p != null, "prompts/schemas not found above the working directory")
    p
  }

  test(
    "the emitted JSON matches the versioned schema in prompts/schemas: required keys and constants"
  ) {
    val schema = ujson.read(
      Files.readString(repoRoot.resolve("prompts/schemas/semantic-context-v1.schema.json"))
    )
    val json = SemanticContext.toJson(
      builder().build("q-1", hits("collaboration-path-v1", "Gonzalo Alarcón Saeid Sanei"))
    )
    def keys(o: ujson.Value) = o.obj.keySet.toSet
    def required(at: ujson.Value) = at("required").arr.map(_.str).toSet
    def allowed(at: ujson.Value) = at("properties").obj.keySet.toSet
    assert(required(schema).subsetOf(keys(json)) && keys(json).subsetOf(allowed(schema)))
    assert(json("schemaVersion").str == schema("properties")("schemaVersion")("const").str)
    val itemSchema = schema("$defs")("item")
    json("items").arr.foreach { i =>
      assert(
        required(itemSchema).subsetOf(keys(i)) && keys(i).subsetOf(allowed(itemSchema)),
        keys(i)
      )
      assert(
        itemSchema("properties")("templateId")("enum").arr.map(_.str).contains(i("templateId").str)
      )
      val sem = itemSchema("properties")("semantic")("items")
      i("semantic").arr.foreach(l =>
        assert(required(sem).subsetOf(keys(l)) && keys(l).subsetOf(allowed(sem)))
      )
      val sf = itemSchema("properties")("storeFacts")("items")
      i("storeFacts").arr.foreach { f =>
        assert(required(sf).subsetOf(keys(f)) && keys(f).subsetOf(allowed(sf)))
        assert(sf("properties")("origin")("enum").arr.map(_.str).contains(f("origin").str))
        val pattern = sf("properties")("evidence")("items")("pattern").str.r
        f("evidence").arr.foreach(e => assert(pattern.findFirstIn(e.str).contains(e.str), e.str))
      }
    }
    val reasons = schema("$defs")("dropped")("properties")("reason")("enum").arr.map(_.str).toSet
    assert(
      reasons == Set(
        DropReason.ModelVersionMismatch,
        DropReason.TextUnavailable,
        DropReason.TextHashMismatch,
        DropReason.MalformedDocument,
        DropReason.IdentityMismatch,
        DropReason.OverItemBound
      ).map(_.wire)
    )
    val templates = itemSchema("properties")("templateId")("enum").arr.map(_.str).toSet
    assert(templates == scholarchain.rag.render.DocumentTemplate.values.map(_.id).toSet)
  }
}
