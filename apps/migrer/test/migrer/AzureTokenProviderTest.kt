package migrer

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.http.HttpClient
import java.time.Instant
import kotlin.test.*

class AzureTokenProviderTest {
    private val peis = PeisFake()
    private val http = HttpClient.newHttpClient()
    private var now = Instant.parse("2025-08-15T12:00:00Z")
    private val azure = AzureTokenProvider(peis.config.azure, peis.config.peisScope, http) { now }

    @AfterEach
    fun close() {
        http.close()
        peis.close()
    }

    @Test
    fun `gjenbruker token og fornyer ett minutt før utløp`() {
        assertEquals(peis.token, azure.accessToken())
        now = now.plusSeconds(3539)
        assertEquals(peis.token, azure.accessToken())
        assertEquals(1, peis.tokenRequests.size)

        peis.token = "renewed-token"
        now = now.plusSeconds(1)

        assertEquals("renewed-token", azure.accessToken())
        assertEquals(2, peis.tokenRequests.size)
    }

    @Test
    fun `cacher ikke mislykkede tokenforespørsler`() {
        peis.tokenStatus = 503
        val error = assertFailsWith<IllegalStateException> { azure.accessToken() }
        assertEquals("Azure token provider returned HTTP 503", error.message)

        peis.tokenStatus = 200

        assertEquals(peis.token, azure.accessToken())
        assertEquals(2, peis.tokenRequests.size)
    }

    @Test
    fun `avviser tomme eller utløpte tokens`() {
        peis.token = ""
        assertFailsWith<IllegalStateException> { azure.accessToken() }

        peis.token = "token"
        peis.expiresIn = 0
        assertFailsWith<IllegalStateException> { azure.accessToken() }
    }
}
