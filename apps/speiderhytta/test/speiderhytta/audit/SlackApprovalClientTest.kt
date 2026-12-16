package speiderhytta.audit

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.http4k.core.Response
import org.http4k.core.Status
import speiderhytta.SlackConfig
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackApprovalClientTest {
    private val config = SlackConfig(URI("https://hooks.slack.com/services/test-secret").toURL())

    @Test
    fun `sender task-lenke til webhook og krever Slack-bekreftelse`() = runTest {
        val client = SlackApprovalClient(config) { request ->
            assertEquals(config.host.toString(), request.uri.toString())
            assertEquals("application/json", request.header("Content-Type"))
            val payload = Json.parseToJsonElement(request.bodyString()).jsonObject
            assertTrue(payload.getValue("text").jsonPrimitive.content.contains("https://github.com/navikt/team-helved/issues/42"))
            assertEquals("team-helved-kontroll", payload.getValue("channel").jsonPrimitive.content)
            Response(Status.OK).body("ok")
        }
        client.send(TaskReference("navikt/team-helved", 42))
        listOf(Response(Status.TOO_MANY_REQUESTS), Response(Status.OK).body("invalid_payload")).forEach { response ->
            assertFailsWith<IllegalStateException> {
                SlackApprovalClient(config) { response }.send(TaskReference("navikt/team-helved", 42))
            }
        }
    }

    @Test
    fun `bevarer cancellation ved shutdown`() = runTest {
        val client = SlackApprovalClient(config) { throw CancellationException("Shutdown") }

        assertFailsWith<CancellationException> { client.send(TaskReference("navikt/team-helved", 42)) }
    }

    @Test
    fun `transportfeil eksponerer ikke webhook-hemmelighet`() = runTest {
        val client = SlackApprovalClient(config) { error("Failed ${config.host}") }
        val error = assertFailsWith<IllegalStateException> { client.send(TaskReference("navikt/team-helved", 42)) }
        assertFalse(error.stackTraceToString().contains("test-secret"))
    }
}
