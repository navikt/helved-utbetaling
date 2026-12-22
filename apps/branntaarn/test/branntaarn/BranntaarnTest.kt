package branntaarn

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BranntaarnTest {
    @Test
    fun `ikke varseltid på helligdag`() {
        assertFalse(LocalDateTime.of(2026, 5, 17, 12, 0).erVarseltid())
    }

    @Test
    fun `ikke varseltid før kl 6`() {
        assertFalse(LocalDateTime.of(2026, 4, 22, 5, 59).erVarseltid())
    }

    @Test
    fun `ikke varseltid etter kl 21`() {
        assertFalse(LocalDateTime.of(2026, 4, 22, 22, 0).erVarseltid())
    }

    @Test
    fun `varseltid i arbeidstid`() {
        assertTrue(LocalDateTime.of(2026, 4, 22, 12, 0).erVarseltid())
    }

    @Test
    fun `dobbeltutbetaling slack-melding viser sakId, fagsystem og knapp til peisen`() {
        val config = Config(
            azure = AzureConfig(clientId = "id", clientSecret = "secret", tokenEndpoint = URI("http://localhost").toURL()),
            peisschtappern = PeisschtappernConfig(scope = "scope", host = URI("http://peisschtappern").toURL()),
            peisen = PeisenConfig(host = URI("https://peisen.example.com").toURL()),
            slack = SlackConfig(host = URI("http://slack").toURL()),
            nais = NaisConfig(cluster = "prod-gcp"),
        )
        val suspect = Dobbeltutbetaling(
            behandlingId = "beh-1",
            klassekode = "DAGP",
            fom = LocalDate.of(2026, 1, 1),
            tom = LocalDate.of(2026, 1, 31),
            beløp = 5000u,
            kilder = mapOf(
                "k1::0::1" to Dobbeltutbetaling.Kilde("k1", 0, 1, 1000L),
                "k2::0::2" to Dobbeltutbetaling.Kilde("k2", 0, 2, 2000L),
            ),
            sakId = "sak-123",
            fagsystem = "VALP",
        )

        val json = jsonDobbeltutbetalinger(listOf(suspect), config)
        val section = Json.parseToJsonElement(json).jsonObject.getValue("blocks").jsonArray
            .map { it.jsonObject }
            .single { "accessory" in it }
        val button = section.getValue("accessory").jsonObject
        val text = section.getValue("text").jsonObject.getValue("text").jsonPrimitive.content

        assertTrue(text.contains("*sak-123* — VALP"))
        assertFalse(text.contains("https://"))
        assertEquals("button", button.getValue("type").jsonPrimitive.content)
        assertEquals("peisen :wood:", button.getValue("text").jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals("https://peisen.example.com/sak?sakId=sak-123&fagsystem=VALP", button.getValue("url").jsonPrimitive.content)
        assertEquals("button-action-4", button.getValue("action_id").jsonPrimitive.content)
        assertFalse(json.contains("beh-1"))
        assertFalse(json.contains("DAGP"))
    }
}
