package migrer

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.*

class PeisClientTest {
    private val peis = PeisFake()
    private val client = PeisClient(peis.config)
    private val cutoff = Instant.parse("2025-08-15T12:00:00Z")

    @AfterEach
    fun close() = peis.close()

    @Test
    fun `henter alle sider med samme cutoff og stabil sortering`() {
        val messages = listOf(TestData.dp("1"), TestData.dp("2"), TestData.dp("3"))
        peis.messages(*messages.toTypedArray())
        val fetched = mutableListOf<models.DpUtbetaling>()

        assertEquals(3, client.fetchDpMessages(cutoff, pageSize = 2) { fetched.add(it) })

        assertEquals(messages, fetched)
        assertEquals(listOf("1", "2"), peis.requests.map { it.getValue("page") })
        peis.requests.forEach { query ->
            assertEquals("teamdagpenger.utbetaling.v1", query["topics"])
            assertEquals("timestamp", query["orderBy"])
            assertEquals("ASC", query["direction"])
            assertEquals("2", query["pageSize"])
            assertEquals(cutoff.toString(), query["tom"])
        }
        assertEquals(listOf<String?>("Bearer ${peis.token}", "Bearer ${peis.token}"), peis.authorizationHeaders)
        assertEquals(1, peis.tokenRequests.size)
        assertEquals(mapOf(
            "client_id" to peis.config.azure.clientId,
            "client_secret" to peis.config.azure.clientSecret,
            "scope" to peis.config.peisScope,
            "grant_type" to "client_credentials"
        ), peis.tokenRequests.single())
    }

    @Test
    fun `håndterer tomt topic uten flere forespørsler`() {
        assertEquals(0, client.fetchDpMessages(cutoff) { fail("Ingen meldinger forventet") })
        assertEquals(1, peis.requests.size)
    }

    @Test
    fun `hopper over tombstones men teller dem med i pagineringen`() {
        val message = TestData.dp()
        peis.response = { Page(listOf(Daos("deleted", null), Daos("existing", Json.encodeToString(message))), 2) }
        val fetched = mutableListOf<models.DpUtbetaling>()

        assertEquals(2, client.fetchDpMessages(cutoff, pageSize = 2) { fetched.add(it) })
        assertEquals(listOf(message), fetched)
    }

    @Test
    fun `avviser HTTP-feil fra peisschtappern`() {
        peis.status = 503

        val error = assertFailsWith<IllegalStateException> {
            client.fetchDpMessages(cutoff) { fail("Ingen meldinger forventet") }
        }

        assertEquals("Peisschtappern returned HTTP 503", error.message)
    }

    @Test
    fun `fake avviser forespørsler uten bearer-token`() {
        HttpClient.newHttpClient().use { http ->
            val request = HttpRequest.newBuilder()
                .uri(URI("${peis.config.peis}/api/messages?page=1"))
                .GET()
                .build()

            val response = http.send(request, HttpResponse.BodyHandlers.discarding())

            assertEquals(401, response.statusCode())
        }
    }

    @Test
    fun `avbryter før meldingshenting hvis Azure avviser klienten`() {
        peis.tokenStatus = 401

        val error = assertFailsWith<IllegalStateException> {
            client.fetchDpMessages(cutoff) { fail("Ingen meldinger forventet") }
        }

        assertEquals("Azure token provider returned HTTP 401", error.message)
        assertEquals(emptyList(), peis.requests)
    }

    @Test
    fun `avbryter hvis antall records endres mellom sider`() {
        peis.response = { query ->
            Page(listOf(Daos("key", null)), if (query["page"] == "1") 2 else 3)
        }

        assertFailsWith<IllegalStateException> { client.fetchMessages("topic", cutoff, pageSize = 1) {} }
        assertEquals(2, peis.requests.size)
    }

    @Test
    fun `avbryter ved tom side før alle records er hentet`() {
        peis.response = { Page(emptyList(), 1) }

        assertFailsWith<IllegalStateException> { client.fetchMessages("topic", cutoff) {} }
    }

    @Test
    fun `avbryter ved ufullstendig side før siste side`() {
        peis.response = { Page(listOf(Daos("key", null)), 3) }

        assertFailsWith<IllegalStateException> { client.fetchMessages("topic", cutoff, pageSize = 2) {} }
    }

    @Test
    fun `avviser flere records enn sidestørrelsen eller totalen`() {
        peis.response = { Page(listOf(Daos("1", null), Daos("2", null)), 2) }
        assertFailsWith<IllegalStateException> { client.fetchMessages("topic", cutoff, pageSize = 1) {} }

        peis.response = { Page(listOf(Daos("1", null), Daos("2", null)), 1) }
        assertFailsWith<IllegalStateException> { client.fetchMessages("topic", cutoff, pageSize = 2) {} }
    }

    @Test
    fun `avviser ugyldig sidetall og sidestørrelse før HTTP-kall`() {
        assertFailsWith<IllegalArgumentException> { client.fetchPage("topic", 0, cutoff) }
        assertFailsWith<IllegalArgumentException> { client.fetchPage("topic", 1, cutoff, pageSize = 0) }
        assertEquals(emptyList(), peis.requests)
    }
}
