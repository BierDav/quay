package quay.api

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class QuayApiClientTest {
    @Test
    fun `public probe omits bearer token while protected endpoint attaches it`() = runTest {
        val capturedAuth = mutableMapOf<String, String?>()
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            capturedAuth[path] = request.headers[HttpHeaders.Authorization]
            when (path) {
                "/livez" -> respond(
                    content = """{"status":"ok"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )

                "/v1/me" -> respond(
                    content = """
                        {"id":"01950000-0000-7000-8000-000000000001","username":"alice","displayName":"Alice"}
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )

                else -> respond(
                    content = """{"title":"Not Found","status":404}""",
                    status = HttpStatusCode.NotFound,
                    headers = headersOf(HttpHeaders.ContentType, "application/problem+json"),
                )
            }
        }

        val client = QuayApiClient(
            baseUrl = "https://quay.example.test",
            tokenProvider = { "quay_test_secret" },
            engine = engine,
        )

        val livez = client.system.getLivez()
        assertEquals(200, livez.status)
        assertEquals("ok", livez.body().status)
        assertNull(capturedAuth["/livez"])

        val me = client.auth.getMe()
        assertEquals(200, me.status)
        assertEquals("alice", me.body().username)
        assertEquals("Bearer quay_test_secret", capturedAuth["/v1/me"])
        client.close()
    }

    @Test
    fun `parses RFC 9457 ProblemDetails and returns null on invalid payloads`() {
        val parsed = QuayApiClient.parseProblemDetails(
            """{"title":"Unprocessable Entity","status":422,"detail":"movie progress must not specify episode_id"}""",
        )
        assertEquals(422, parsed?.status)
        assertEquals("Unprocessable Entity", parsed?.title)
        assertEquals("movie progress must not specify episode_id", parsed?.detail)
        assertNull(QuayApiClient.parseProblemDetails("not-json"))
    }
}
