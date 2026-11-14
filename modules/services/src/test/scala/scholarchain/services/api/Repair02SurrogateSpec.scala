package scholarchain.services.api

import java.nio.charset.StandardCharsets
import java.util.Base64

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.api.ApiTestSupport.*
import scholarchain.services.api.graph.NeighborCursor
import scholarchain.services.api.http.{ApiRequest, ApiResponse}
import scholarchain.services.api.query.{QueryCommand, QueryRequestParser}

/**
 * Phase 11 repair loop, round 2, finding D-SURR-1. A string field holding an unpaired UTF-16
 * surrogate has no UTF-8 form. It is refused with 400 INVALID_REQUEST naming the field, and no
 * fingerprint, key, or digest is computed with an encoding that replaces surrogates by `?`.
 */
class Repair02SurrogateSpec extends AnyFunSuite {

  private val Json = "Content-Type" -> "application/json"

  /** The start of a JSON unicode escape (backslash u), kept out of Scala literal processing. */
  private val U = "" + 0x5c.toChar + "u"

  private def error(r: ApiResponse): ujson.Value = json(r)("error")

  private def fields(r: ApiResponse): Vector[String] =
    error(r)("details").arr.toVector.map(_("field").str)

  test("D-SURR-1: a lone surrogate JSON escape in the question is 400 INVALID_REQUEST, never run") {
    withApi() { api =>
      Vector("\\ud800", "\\udfff", "Ada \\ud83d", "\\ude00 Ada", "\\udbff\\udbff").foreach { q =>
        val r = api.post(s"""{"question": "$q"}""")
        assert(r.status == 400, r.body)
        assert(error(r)("code").str == "INVALID_REQUEST", r.body)
        assert(fields(r) == Vector("$.question"), r.body)
        assert(error(r)("traceId").str.matches("[0-9a-f]{32}"))
      }
      assert(api.workflow.calls.get == 0, "no lone-surrogate question reaches the workflow")
      // a well-formed surrogate pair (an emoji) is ordinary text and still runs
      assert(api.post("""{"question": "Who coauthored with Ada 😀?"}""").status == 200)
      assert(
        api.post(s"""{"question": "Who coauthored with Ada ${U}d83d${U}de00?"}""").status == 200
      )
      assert(api.workflow.calls.get == 2)
    }
  }

  test("D-SURR-1: a lone surrogate in sessionId or mode is 400 INVALID_REQUEST naming that field") {
    withApi() { api =>
      val s = api.post(s"""{"question": "q?", "sessionId": "s-${U}d800"}""")
      assert(s.status == 400 && error(s)("code").str == "INVALID_REQUEST", s.body)
      assert(fields(s) == Vector("$.sessionId"), s.body)
      assert(error(s)("details")(0)("issue").str.contains("surrogate"), s.body)
      val m = api.post(s"""{"question": "q?", "mode": "SYNC${U}dc00"}""")
      assert(m.status == 400 && fields(m) == Vector("$.mode"), m.body)
      assert(error(m)("details")(0)("issue").str.contains("surrogate"), m.body)
      assert(api.workflow.calls.get == 0)
    }
  }

  test("D-SURR-1: an unknown field name with a lone surrogate is refused and echoed printable") {
    withApi() { api =>
      val r = api.post(s"""{"question": "q?", "x${U}d800": 1}""")
      assert(r.status == 400 && error(r)("code").str == "INVALID_REQUEST", r.body)
      assert(fields(r) == Vector("$.x" + 0xfffd.toChar), r.body)
      assert(Utf16.isWellFormed(r.body))
    }
  }

  test(
    "D-SURR-1: one Idempotency-Key with two different lone-surrogate questions is never a replay"
  ) {
    withApi() { api =>
      // JSON escapes: both are refused before any job or key binding exists
      val keyed = Seq(Json, "Idempotency-Key" -> "idem-surrogate")
      val a = api.post(s"""{"question": "${U}d800", "mode": "ASYNC"}""", keyed)
      val b = api.post(s"""{"question": "${U}dbff", "mode": "ASYNC"}""", keyed)
      assert(a.status == 400 && b.status == 400, s"${a.body} / ${b.body}")
      assert(b.header("Idempotent-Replayed").isEmpty)
      // raw lone surrogates in the body string: the bytes are not UTF-8, so 400 INVALID_JSON
      // (before the fix both became "?" and the second request replayed the first one's job)
      val raw = Seq(Json, "Idempotency-Key" -> "idem-raw")
      val c = api.post("{\"question\": \"\ud800\", \"mode\": \"ASYNC\"}", raw)
      val d = api.post("{\"question\": \"\udbff\", \"mode\": \"ASYNC\"}", raw)
      assert(c.status == 400 && error(c)("code").str == "INVALID_JSON", c.body)
      assert(d.status == 400 && d.header("Idempotent-Replayed").isEmpty, d.body)
      assert(api.workflow.calls.get == 0)
      // the key is still free: a valid request under it is a fresh 202, not a replay
      val e = api.post("""{"question": "q?", "mode": "ASYNC"}""", keyed)
      assert(e.status == 202 && e.header("Idempotent-Replayed").isEmpty, e.body)
    }
  }

  test("D-SURR-1: the in-process request body keeps a lone surrogate as non-UTF-8 bytes") {
    val req = ApiRequest("POST", "/v1/query", Seq(Json), "\ud800")
    assert(req.body.toVector == Vector(0xed, 0xa0, 0x80).map(_.toByte))
    assert(ApiRequest("POST", "/v1/query", Seq(Json), "\udbff").body.toVector != req.body.toVector)
    assert(Utf16.strictDecode(req.body).isLeft)
    val ok = ApiRequest("POST", "/v1/query", Seq(Json), "é😀")
    assert(ok.body.sameElements("é😀".getBytes(StandardCharsets.UTF_8)))
  }

  test("D-SURR-1: the fingerprint is lossless and refuses text with no UTF-8 form") {
    val (settings, _) = loadSettings()
    val parser = new QueryRequestParser(settings.query, settings.ids)
    val cmd = parser
      .parse("""{"question": "Ada 😀?"}""".getBytes(StandardCharsets.UTF_8))
      .fold(e => fail(e.toString), identity)
    // same as the core content hash for well-formed text (existing bindings keep matching)
    assert(cmd.fingerprint.matches("sha256:[0-9a-f]{64}"))
    val a = cmd.copy(question = "\ud800")
    val b = cmd.copy(question = "\udbff")
    // a command built around the parser cannot be fingerprinted by substitution
    assertThrows[IllegalStateException](a.fingerprint)
    assertThrows[IllegalStateException](b.fingerprint)
    assert(cmd.copy(question = "?").fingerprint != cmd.fingerprint)
    assert(
      QueryCommand("x", cmd.mode, None, 1L).fingerprint != QueryCommand(
        "y",
        cmd.mode,
        None,
        1L
      ).fingerprint
    )
  }

  test("D-SURR-1: Utf16 finds unpaired surrogates and encodes strictly") {
    assert(Utf16.unpairedSurrogateAt("abc") == -1)
    assert(Utf16.unpairedSurrogateAt("a😀b") == -1)
    assert(Utf16.unpairedSurrogateAt("a\ud800") == 1)
    assert(Utf16.unpairedSurrogateAt("\ude00a") == 0)
    assert(Utf16.unpairedSurrogateAt("\ud83d😀") == 0)
    assert(Utf16.strictUtf8("\ud800").isLeft && Utf16.strictUtf8("\udbff").isLeft)
    assert(Utf16.strictUtf8("é").toOption.get.sameElements("é".getBytes(StandardCharsets.UTF_8)))
    assert(!Utf16.losslessBytes("\ud800").sameElements(Utf16.losslessBytes("\udbff")))
    assert(!Utf16.losslessBytes("\ud800").sameElements(Utf16.losslessBytes("?")))
  }

  test("D-SURR-1: API-key digests do not collide for lone surrogates; a malformed key is refused") {
    assert(!ApiKey.sha256("k\ud800").sameElements(ApiKey.sha256("k\udbff")))
    assert(!ApiKey.sha256("k\ud800").sameElements(ApiKey.sha256("k?")))
    val malformed = ApiSettings.fromConfig(
      com.typesafe.config.ConfigFactory.parseString(configText("")).resolve(),
      Map(KeyEnvVar -> (TestKey + "\ud800"))
    )
    val errors = malformed.swap.toOption.getOrElse(fail("a malformed API key was accepted"))
    assert(errors.exists(_.contains("unpaired UTF-16 surrogate")))
    assert(!errors.exists(_.contains(TestKey)), "the key value is never shown")
  }

  test("D-SURR-1: a graph cursor that is not strict UTF-8 or holds a lone surrogate is refused") {
    val enc = Base64.getUrlEncoder.withoutPadding()
    val binding = "sha256:" + "0" * 64
    val good = NeighborCursor.encode(binding, "pos-1")
    assert(NeighborCursor.decode(good, binding, 4096) == Right("pos-1"))
    // invalid UTF-8 inside the storage position: before, it was decoded as U+FFFD and accepted
    val prefix = s"""{"v":1,"b":"$binding","s":"pos""".getBytes(StandardCharsets.UTF_8)
    val bad =
      enc.encodeToString(prefix ++ Array(0xff.toByte) ++ "\"}".getBytes(StandardCharsets.UTF_8))
    assert(NeighborCursor.decode(bad, binding, 4096).isLeft)
    val surrogate = enc.encodeToString(
      s"""{"v":1,"b":"$binding","s":"pos${U}d800"}""".getBytes(StandardCharsets.UTF_8)
    )
    assert(NeighborCursor.decode(surrogate, binding, 4096).isLeft)
  }
}
