package quay.data.sync

import com.powersync.connectors.PowerSyncCredentials
import com.powersync.db.crud.CrudEntry
import com.powersync.db.crud.CrudRow
import com.powersync.db.crud.CrudTransaction
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import quay.api.QuayApiClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class QuayUploadConnectorTest {
    private val testCreds: suspend () -> PowerSyncCredentials = {
        PowerSyncCredentials(endpoint = "https://sync.example.test", token = "jwt")
    }

    @Test
    fun `uploadTransaction preserves typed JSON values sends deterministic opId and completes on 204`() = runTest {
        val capturedBodies = mutableListOf<String>()
        val engine = MockEngine { request ->
            capturedBodies.add((request.body as TextContent).text)
            respond(
                content = "",
                status = HttpStatusCode.NoContent,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = QuayApiClient(
            baseUrl = "https://quay.example.test",
            tokenProvider = { "quay_secret" },
            engine = engine,
        )
        val connector = QuayUploadConnector(client, testCreds, queueId = "queue-pixel")

        var completedCount = 0
        val rowJson = """
            {
              "op": "PUT",
              "type": "progress",
              "id": "1c09add6-dcf9-5a63-b3e6-8c0132d1c478",
              "data": {
                "title_id": "01950000-0000-7000-8000-000000000001",
                "episode_id": null,
                "position_seconds": 305.5,
                "duration_seconds": 8160.0,
                "watched": 0,
                "updated_at": "2026-12-13T04:00:00Z"
              }
            }
        """.trimIndent()
        val entry = CrudEntry.fromRow(CrudRow(id = "1", data = rowJson, txId = 1))
        val tx = CrudTransaction(
            transactionId = 1,
            crud = listOf(entry),
            complete = { completedCount++ },
        )

        connector.uploadTransaction(tx)
        // Re-uploading the same entry (for example after a dropped response or restart)
        // must produce the identical opId.
        val restartedConnector = QuayUploadConnector(client, testCreds, queueId = "queue-pixel")
        restartedConnector.uploadTransaction(tx)
        assertEquals(2, completedCount)

        val firstOp = Json.parseToJsonElement(capturedBodies[0]).jsonObject
            .getValue("operations").jsonArray.single().jsonObject
        val secondOp = Json.parseToJsonElement(capturedBodies[1]).jsonObject
            .getValue("operations").jsonArray.single().jsonObject

        assertEquals("PUT", firstOp.getValue("op").jsonPrimitive.content)
        assertEquals("progress", firstOp.getValue("table").jsonPrimitive.content)
        val opId = firstOp.getValue("opId").jsonPrimitive.content
        assertEquals(36, opId.length)
        assertEquals(opId, secondOp.getValue("opId").jsonPrimitive.content)

        val data = firstOp.getValue("data").jsonObject
        assertFalse(data.getValue("position_seconds").jsonPrimitive.isString)
        assertEquals("305.5", data.getValue("position_seconds").jsonPrimitive.content)
        assertFalse(data.getValue("watched").jsonPrimitive.isString)
        assertEquals("0", data.getValue("watched").jsonPrimitive.content)
        assertEquals(JsonNull, data.getValue("episode_id"))

        // A distinct clientId produces a distinct opId.
        val nextEntry = CrudEntry.fromRow(CrudRow(id = "2", data = rowJson, txId = 2))
        connector.uploadTransaction(CrudTransaction(transactionId = 2, crud = listOf(nextEntry), complete = {}))
        val thirdOp = Json.parseToJsonElement(capturedBodies[2]).jsonObject
            .getValue("operations").jsonArray.single().jsonObject
        assertNotEquals(opId, thirdOp.getValue("opId").jsonPrimitive.content)
        client.close()
    }

    @Test
    fun `terminal 422 reports rejection and completes transaction without wedging queue`() = runTest {
        val engine = MockEngine {
            respond(
                content = """{"title":"Unprocessable Entity","status":422}""",
                status = HttpStatusCode.UnprocessableEntity,
                headers = headersOf(HttpHeaders.ContentType, "application/problem+json"),
            )
        }
        val client = QuayApiClient("https://quay.example.test", { "quay_secret" }, engine)
        var rejectedStatus: Int? = null
        val connector = QuayUploadConnector(
            apiClient = client,
            syncEndpointProvider = testCreds,
            queueId = "queue-422",
            onRejectedTransaction = { _, status -> rejectedStatus = status },
        )

        var completedCount = 0
        val putJson =
            """{"op":"PUT","type":"progress","id":"1c09add6-dcf9-5a63-b3e6-8c0132d1c478",""" +
                """"data":{"title_id":"01950000-0000-7000-8000-000000000001","position_seconds":10,"watched":0}}"""
        val entry = CrudEntry.fromRow(
            CrudRow(
                id = "2",
                data = putJson,
                txId = 2,
            ),
        )
        val tx = CrudTransaction(
            transactionId = 2,
            crud = listOf(entry),
            complete = { completedCount++ },
        )

        connector.uploadTransaction(tx)
        assertEquals(422, rejectedStatus)
        assertEquals(1, completedCount)
        client.close()
    }

    @Test
    fun `disallowed PATCH and DELETE operations reject transaction upfront with 422 and zero HTTP requests`() =
        runTest {
            var httpCalls = 0
            val engine = MockEngine {
                httpCalls++
                respond("", HttpStatusCode.NoContent)
            }
            val client = QuayApiClient("https://quay.example.test", { "quay_secret" }, engine)
            val rejectedStatuses = mutableListOf<Int>()
            val connector = QuayUploadConnector(
                apiClient = client,
                syncEndpointProvider = testCreds,
                queueId = "queue-disallowed",
                onRejectedTransaction = { _, status -> rejectedStatuses.add(status) },
            )

            var completedCount = 0
            val disallowedRows = listOf(
                CrudRow(
                    id = "8",
                    data = """{"op":"PATCH","type":"progress","id":"1c09add6-dcf9-5a63-b3e6-8c0132d1c478",""" +
                        """"data":{"position_seconds":10}}""",
                    txId = 8,
                ),
                CrudRow(
                    id = "9",
                    data = """{"op":"DELETE","type":"progress","id":"1c09add6-dcf9-5a63-b3e6-8c0132d1c478"}""",
                    txId = 9,
                ),
            )
            for (row in disallowedRows) {
                connector.uploadTransaction(
                    CrudTransaction(
                        transactionId = row.txId,
                        crud = listOf(CrudEntry.fromRow(row)),
                        complete = { completedCount++ },
                    ),
                )
            }

            assertEquals(0, httpCalls)
            assertEquals(
                listOf(
                    QuayUploadConnector.HTTP_UNPROCESSABLE_ENTITY,
                    QuayUploadConnector.HTTP_UNPROCESSABLE_ENTITY,
                ),
                rejectedStatuses,
            )
            assertEquals(2, completedCount)
            client.close()
        }

    @Test
    fun `transient 503 and 401 throw without completing transaction`() = runTest {
        for (status in listOf(HttpStatusCode.ServiceUnavailable, HttpStatusCode.Unauthorized)) {
            val engine = MockEngine {
                respond(
                    content = """{"title":"Retry","status":${status.value}}""",
                    status = status,
                    headers = headersOf(HttpHeaders.ContentType, "application/problem+json"),
                )
            }
            val client = QuayApiClient("https://quay.example.test", { "quay_secret" }, engine)
            val connector = QuayUploadConnector(client, testCreds, queueId = "queue-retry")

            var completed = false
            val putJson =
                """{"op":"PUT","type":"progress","id":"1c09add6-dcf9-5a63-b3e6-8c0132d1c478",""" +
                    """"data":{"title_id":"01950000-0000-7000-8000-000000000001","position_seconds":42,"watched":0}}"""
            val entry = CrudEntry.fromRow(
                CrudRow(
                    id = "3",
                    data = putJson,
                    txId = 3,
                ),
            )
            val tx = CrudTransaction(
                transactionId = 3,
                crud = listOf(entry),
                complete = { completed = true },
            )

            val thrown = assertFailsWith<SyncUploadRetryException> {
                connector.uploadTransaction(tx)
            }
            assertEquals(status.value, thrown.statusCode)
            assertFalse(completed)
            client.close()
        }
    }

    @Test
    fun `empty transaction completes without HTTP call and oversized transaction rejects atomically before sending`() =
        runTest {
            val batchSizes = mutableListOf<Int>()
            val engine = MockEngine { request ->
                val body = (request.body as TextContent).text
                val ops = Json.parseToJsonElement(body).jsonObject.getValue("operations").jsonArray
                batchSizes.add(ops.size)
                respond("", HttpStatusCode.NoContent)
            }
            val client = QuayApiClient("https://quay.example.test", { "quay_secret" }, engine)
            val rejectedStatuses = mutableListOf<Int>()
            val connector = QuayUploadConnector(
                apiClient = client,
                syncEndpointProvider = testCreds,
                queueId = "queue-cap",
                onRejectedTransaction = { _, status -> rejectedStatuses.add(status) },
            )

            var emptyCompleted = false
            connector.uploadTransaction(
                CrudTransaction(transactionId = 4, crud = emptyList(), complete = { emptyCompleted = true }),
            )
            assertTrue(emptyCompleted)
            assertEquals(emptyList(), batchSizes)

            var maxAllowedCompleted = false
            val maxOps = List(QuayUploadConnector.MAX_OPERATIONS_PER_TRANSACTION) { idx ->
                val rowId = "01950000-0000-7000-8000-${idx.toString().padStart(12, '0')}"
                CrudEntry.fromRow(
                    CrudRow(
                        id = (idx + 1).toString(),
                        data = """{"op":"PUT","type":"progress","id":"$rowId","data":{"position_seconds":$idx}}""",
                        txId = 5,
                    ),
                )
            }
            connector.uploadTransaction(
                CrudTransaction(transactionId = 5, crud = maxOps, complete = { maxAllowedCompleted = true }),
            )
            assertTrue(maxAllowedCompleted)
            assertEquals(listOf(1000), batchSizes)
            assertEquals(emptyList(), rejectedStatuses)

            var oversizedCompleted = false
            val oversizedOps = List(1005) { idx ->
                val rowId = "01950000-0000-7000-8000-${idx.toString().padStart(12, '0')}"
                CrudEntry.fromRow(
                    CrudRow(
                        id = (idx + 1).toString(),
                        data = """{"op":"PUT","type":"progress","id":"$rowId","data":{"position_seconds":$idx}}""",
                        txId = 6,
                    ),
                )
            }
            connector.uploadTransaction(
                CrudTransaction(transactionId = 6, crud = oversizedOps, complete = { oversizedCompleted = true }),
            )
            assertTrue(oversizedCompleted)
            assertEquals(listOf(1000), batchSizes)
            assertEquals(listOf(QuayUploadConnector.HTTP_CONTENT_TOO_LARGE), rejectedStatuses)
            client.close()
        }

    @Test
    fun `blank queueId is rejected at construction`() {
        val client = QuayApiClient("https://quay.example.test", { "quay_secret" }, MockEngine { respond("") })
        assertFailsWith<IllegalArgumentException> {
            QuayUploadConnector(apiClient = client, syncEndpointProvider = testCreds, queueId = "   ")
        }
        client.close()
    }
}
