package scholarchain.storage.items

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.SourceType
import scholarchain.storage.fakes.{DynamoEnv, RecordFixtures}
import scholarchain.storage.ports._

class ConditionalItemWriterSpec extends AnyFunSuite {
  private val S = AttributeValue.S
  private val def0 = Tables.ArtifactRegistry
  private val prov =
    ItemProvenance(SourceType.ScholarChain, "rec-1", "snap-1", RecordFixtures.runId, "test", None)

  private def item(sk: String, payload: String): Item =
    Item(
      Map(
        "runId" -> S(RecordFixtures.runId),
        "artifactKey" -> S(sk),
        "payload" -> S(payload),
        Attr.SchemaVersion -> S(def0.itemSchemaVersion)
      ) ++ prov.attributes
    )

  private def create(env: DynamoEnv, i: Item) =
    env.writer.create(env.names.artifactRegistry, def0, i, i.attributes.keySet, _ => ())

  test("a conditional create stores the item with its content hash and provenance") {
    val env = new DynamoEnv
    val i = item("dynamodb#t1", "v1")
    val out = create(env, i)
    assert(out.isInstanceOf[ItemWriteOutcome.Created], out)
    val stored = env.store.item(env.names.artifactRegistry, RecordFixtures.runId, "dynamodb#t1").get
    assert(stored.string(Attr.ContentSha256).contains(ItemContent.hash(i, i.attributes.keySet)))
    assert(ItemProvenance.decode(stored) == Right(prov))
    assert(env.store.calls == Seq("PutItem"))
  }

  test("a duplicate identical write is Unchanged and writes nothing") {
    val env = new DynamoEnv
    val i = item("dynamodb#t1", "v1")
    create(env, i)
    val before = env.store.items(env.names.artifactRegistry)
    val out = create(env, i)
    assert(out.isInstanceOf[ItemWriteOutcome.Unchanged], out)
    assert(env.store.items(env.names.artifactRegistry) == before)
    // The second write was conditional (refused by the store), then read back and compared.
    assert(env.store.calls == Seq("PutItem", "PutItem", "GetItem"))
  }

  test("a conflicting write is a Conflict and the stored item is not overwritten") {
    val env = new DynamoEnv
    create(env, item("dynamodb#t1", "v1"))
    val out = create(env, item("dynamodb#t1", "v2"))
    out match {
      case c: ItemWriteOutcome.Conflict => assert(c.existingSha256.isDefined)
      case other                        => fail(s"expected Conflict, got $other")
    }
    val stored = env.store.item(env.names.artifactRegistry, RecordFixtures.runId, "dynamodb#t1").get
    assert(stored.string("payload").contains("v1"))
  }

  test("an item whose stored hash does not match its content is a Conflict, never Unchanged") {
    val env = new DynamoEnv
    val i = item("dynamodb#t1", "v1")
    create(env, i)
    val stored = env.store.item(env.names.artifactRegistry, RecordFixtures.runId, "dynamodb#t1").get
    env.store.seed(env.names.artifactRegistry, stored ++ Map("payload" -> S("tampered")))
    assert(create(env, i).isInstanceOf[ItemWriteOutcome.Conflict])
  }

  test("a put whose response was lost is retried and resolves to Unchanged") {
    val env = new DynamoEnv
    env.store.lostResponses = 1
    val out = create(env, item("dynamodb#t1", "v1"))
    assert(out.isInstanceOf[ItemWriteOutcome.Unchanged], out)
    assert(env.store.calls == Seq("PutItem", "PutItem", "GetItem"))
    assert(env.sleeper.delays == Seq(100L))
  }

  test("transient failures stop after the configured attempts and are a StoreFailure reject") {
    val env = new DynamoEnv
    (1 to 5).foreach(_ => env.store.failures.enqueue(StorageError.Transient("PutItem", "503")))
    val retries = scala.collection.mutable.Buffer.empty[Int]
    val i = item("dynamodb#t1", "v1")
    val out =
      env.writer.create(
        env.names.artifactRegistry,
        def0,
        i,
        i.attributes.keySet,
        a => retries += a.attempt
      )
    assert(out.asInstanceOf[ItemWriteOutcome.Rejected].reason == RejectReason.StoreFailure)
    assert(env.store.calls.count(_ == "PutItem") == env.settings.retry.maxAttempts)
    assert(retries == Seq(1, 2))
  }

  test(
    "items without provenance, with the wrong schema, oversized, or with long keys are refused unwritten"
  ) {
    val env = new DynamoEnv
    val noProv = Item(item("dynamodb#a", "v").attributes - Attr.Snapshot)
    val wrongSchema = item("dynamodb#b", "v") ++ Map(Attr.SchemaVersion -> S("other-v1"))
    val big = item("dynamodb#c", "x" * (env.limits.maxItemBytes + 1))
    val longKey = item("k" * (env.limits.maxSortKeyBytes + 1), "v")
    def reason(i: Item) = create(env, i).asInstanceOf[ItemWriteOutcome.Rejected].reason
    assert(reason(noProv) == RejectReason.InvalidMetadata)
    assert(reason(wrongSchema) == RejectReason.InvalidMetadata)
    assert(reason(big) == RejectReason.TooLarge)
    assert(reason(longKey) == RejectReason.InvalidKey)
    assert(env.store.calls.isEmpty)
  }

  test("a TTL attribute is refused on a table without TTL and required on the TTL table") {
    val env = new DynamoEnv
    val withTtl = item("dynamodb#t", "v") ++ Map(Attr.ExpiresAt -> AttributeValue.long(1L))
    assert(
      create(env, withTtl).asInstanceOf[ItemWriteOutcome.Rejected].reason ==
        RejectReason.InvalidMetadata
    )
    val session = Item(
      Map(
        "sessionId" -> S("s1"),
        "queryId" -> S("q1"),
        Attr.SchemaVersion -> S(Tables.QuerySession.itemSchemaVersion)
      ) ++ prov.attributes
    )
    val out = env.writer.create(
      env.names.querySession,
      Tables.QuerySession,
      session,
      session.attributes.keySet,
      _ => ()
    )
    assert(out.asInstanceOf[ItemWriteOutcome.Rejected].detail.contains("expiresAt"))
    assert(env.store.calls.isEmpty)
  }

  test(
    "an update applies only when its condition holds; a failed condition is Conflict or Unchanged"
  ) {
    val env = new DynamoEnv
    val i = item("dynamodb#t1", "v1")
    create(env, i)
    val key = ItemKey(def0.keys, RecordFixtures.runId, "dynamodb#t1")
    def attach(value: String) =
      env.writer.update(
        env.names.artifactRegistry,
        def0,
        key,
        Map("note" -> S(value)),
        Condition.AttributeNotExists("note"),
        value,
        _.string("note").contains(value),
        _ => ()
      )
    assert(attach("n1").isInstanceOf[ItemWriteOutcome.Updated])
    assert(attach("n1").isInstanceOf[ItemWriteOutcome.Unchanged])
    assert(attach("n2").isInstanceOf[ItemWriteOutcome.Conflict])
    assert(
      env.store
        .item(env.names.artifactRegistry, RecordFixtures.runId, "dynamodb#t1")
        .flatMap(_.string("note"))
        .contains("n1")
    )
    val missing = env.writer.update(
      env.names.artifactRegistry,
      def0,
      key.copy(sortValue = "dynamodb#none"),
      Map("note" -> S("x")),
      Condition.Equals(Attr.ContentSha256, S("sha256:" + "0" * 64)),
      "x",
      _ => false,
      _ => ()
    )
    assert(missing.asInstanceOf[ItemWriteOutcome.Rejected].reason == RejectReason.ItemMissing)
    val keyUpdate = env.writer.update(
      env.names.artifactRegistry,
      def0,
      key,
      Map(Attr.ContentSha256 -> S("x")),
      Condition.AttributeExists("runId"),
      "x",
      _ => false,
      _ => ()
    )
    assert(keyUpdate.asInstanceOf[ItemWriteOutcome.Rejected].reason == RejectReason.InvalidRecord)
  }
}

class ExpressionsSpec extends AnyFunSuite {
  private val S = AttributeValue.S

  test("conditions render with placeholders only, never with names or values in the text") {
    val r = Expressions.condition(
      Condition.And(
        Condition.Equals("version", AttributeValue.long(3)),
        Condition.AttributeNotExists("answer) OR (x")
      )
    )
    assert(r.expression == "(#c0 = :c1) AND (attribute_not_exists(#c2))")
    assert(r.names == Map("#c0" -> "version", "#c2" -> "answer) OR (x"))
    assert(r.values == Map(":c1" -> AttributeValue.N("3")))
  }

  test("updates and key conditions use their own placeholder prefixes") {
    val u = Expressions.update(Map("b" -> S("2"), "a" -> S("1")))
    assert(u.expression == "SET #u0 = :u0, #u1 = :u1")
    assert(u.names == Map("#u0" -> "a", "#u1" -> "b"))
    val k = Expressions.keyCondition(KeySchema("pk", "sk"), "p", Some("pre#"))
    assert(k.expression == "#k0 = :k0 AND begins_with(#k1, :k1)")
    assert(k.values == Map(":k0" -> S("p"), ":k1" -> S("pre#")))
    assert(Expressions.keyCondition(KeySchema("pk", "sk"), "p", None).expression == "#k0 = :k0")
  }

  test("condition evaluation treats a missing item as an item without attributes") {
    val stored = Some(Item(Map("version" -> AttributeValue.long(1), "a" -> S("x"))))
    assert(Condition.holds(Condition.AttributeNotExists("pk"), None))
    assert(!Condition.holds(Condition.AttributeExists("pk"), None))
    assert(!Condition.holds(Condition.Equals("version", AttributeValue.long(1)), None))
    assert(Condition.holds(Condition.Equals("version", AttributeValue.long(1)), stored))
    assert(!Condition.holds(Condition.Equals("version", AttributeValue.long(2)), stored))
    assert(!Condition.holds(Condition.Equals("version", S("1")), stored))
    assert(
      !Condition.holds(
        Condition.And(Condition.AttributeExists("a"), Condition.AttributeNotExists("version")),
        stored
      )
    )
  }
}
