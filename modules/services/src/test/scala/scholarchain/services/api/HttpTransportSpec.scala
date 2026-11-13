package scholarchain.services.api

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.api.ApiTestSupport.*

/** The JDK HTTP transport on a loopback ephemeral port: the same contracts over a real socket. */
class HttpTransportSpec extends AnyFunSuite {

  private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

  private def send(port: Int, body: String, headers: (String, String)*): HttpResponse[String] = {
    val b = HttpRequest
      .newBuilder(URI.create(s"http://127.0.0.1:$port/v1/query"))
      .timeout(Duration.ofSeconds(10))
      .POST(HttpRequest.BodyPublishers.ofString(body))
    headers.foreach { case (k, v) => b.header(k, v) }
    client.send(b.build(), HttpResponse.BodyHandlers.ofString())
  }

  test("a synchronous query, invalid JSON, a missing key, and an oversized body over HTTP") {
    withApi() { api =>
      val server = api.app.serve()
      try {
        val json = "Content-Type" -> "application/json"
        val key = "X-Api-Key" -> TestKey
        val ok = send(
          server.port,
          """{"question": "Who are the coauthors of \"Hub Researcher\"?"}""",
          json,
          key
        )
        assert(ok.statusCode == 200, ok.body)
        assert(ujson.read(ok.body)("answer")("claims").arr.nonEmpty)
        assert(ok.headers.firstValue("X-Trace-Id").isPresent)

        val bad = send(server.port, "{nope", json, key)
        assert(bad.statusCode == 400)
        val e = ujson.read(bad.body)("error")
        assert(e("code").str == "INVALID_JSON")
        assert(e("traceId").str == bad.headers.firstValue("X-Trace-Id").get)

        val unauth = send(server.port, "{}", json)
        assert(unauth.statusCode == 401)
        assert(unauth.headers.firstValue("WWW-Authenticate").get.contains("X-Api-Key"))

        val big = send(server.port, s"""{"question": "${"z" * 40000}"}""", json, key)
        assert(big.statusCode == 413)
        assert(ujson.read(big.body)("error")("code").str == "PAYLOAD_TOO_LARGE")
        assert(api.workflow.calls.get == 1)
      } finally server.close()
    }
  }
}
