package peisschtappern

import kotlinx.coroutines.test.runTest
import org.http4k.core.Method
import org.http4k.core.Request
import org.http4k.core.Status as HttpStatus
import libs.jdbc.concurrency.transaction
import libs.jdbc.truncate
import libs.kotlinx.KotlinxJson
import models.*
import org.junit.jupiter.api.AfterEach
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DobbeltutbetalingApiTest {
    private var offset: Long = 1
        get() = field++

    @AfterEach
    fun cleanup() {
        TestRuntime.jdbc.truncate("peisschtappern", "status", "oppdrag", "kjent_dobbeltutbetaling")
    }

    @Test
    fun `GET dobbeltutbetalinger returnerer suspects`() = runTest(TestRuntime.context) {
        saveStatus(key = "k1", offset = offset, linjer = listOf(linje()))
        saveStatus(key = "k2", offset = offset, linjer = listOf(linje()))

        val result = TestRuntime.httpClient(
            Request(Method.GET, "/api/brann/dobbeltutbetalinger")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<List<Suspect>>()

        assertEquals(1, result.size)
        assertEquals(2, result.single().kilder.size)
        assertEquals("beh-1", result.single().behandlingId)
    }

    @Test
    fun `GET dobbeltutbetalinger filtrerer ut slukkede`() = runTest(TestRuntime.context) {
        saveStatus(key = "k1", offset = offset, linjer = listOf(linje()))
        saveStatus(key = "k2", offset = offset, linjer = listOf(linje()))

        transaction {
            KjentDobbeltutbetaling(
                behandlingId = "beh-1",
                klassekode = "DAGP",
                fom = LocalDate.of(2026, 1, 1),
                tom = LocalDate.of(2026, 1, 31),
                sakId = "sak-1",
                fagsystem = "AAP",
            ).slukk()
        }

        val result = TestRuntime.httpClient(
            Request(Method.GET, "/api/brann/dobbeltutbetalinger")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<List<Suspect>>()

        assertTrue(result.isEmpty())
    }

    @Test
    fun `POST dobbeltutbetalinger lagrer håndtert`() = runTest(TestRuntime.context) {
        val response = TestRuntime.httpClient(
            Request(Method.POST, "/api/brann/dobbeltutbetalinger")
                .bearerAuth(TestRuntime.azure.generateToken())
                .query("sakId", "sak-1")
                .query("fagsystem", "AAP")
                .query("behandlingId", "beh-1")
                .query("klassekode", "DAGP")
                .query("fom", "2026-01-01")
                .query("tom", "2026-01-31")
        )

        assertEquals(HttpStatus.OK, response.status)

        val kjente = transaction { KjentDobbeltutbetaling.findAll() }
        assertEquals(1, kjente.size)
        with(kjente.single()) {
            assertEquals("sak-1", sakId)
            assertEquals("AAP", fagsystem)
            assertEquals("beh-1", behandlingId)
            assertEquals("DAGP", klassekode)
            assertEquals(LocalDate.of(2026, 1, 1), fom)
            assertEquals(LocalDate.of(2026, 1, 31), tom)
            assertTrue(håndtertAt != null)
        }
    }

    @Test
    fun `POST dobbeltutbetalinger er idempotent`() = runTest(TestRuntime.context) {
        repeat(3) {
            val response = TestRuntime.httpClient(
                Request(Method.POST, "/api/brann/dobbeltutbetalinger")
                    .bearerAuth(TestRuntime.azure.generateToken())
                    .query("sakId", "sak-1")
                    .query("fagsystem", "AAP")
                    .query("behandlingId", "beh-1")
                    .query("klassekode", "DAGP")
                    .query("fom", "2026-01-01")
                    .query("tom", "2026-01-31")
            )
            assertEquals(HttpStatus.OK, response.status)
        }

        val kjente = transaction { KjentDobbeltutbetaling.findAll() }
        assertEquals(1, kjente.size)
        assertTrue(kjente.single().håndtertAt != null)
    }

    @Test
    fun `GET dobbeltutbetalinger filtrerer ut håndterte`() = runTest(TestRuntime.context) {
        saveStatus(key = "k1", offset = offset, linjer = listOf(linje()))
        saveStatus(key = "k2", offset = offset, linjer = listOf(linje()))

        val response = TestRuntime.httpClient(
            Request(Method.POST, "/api/brann/dobbeltutbetalinger")
                .bearerAuth(TestRuntime.azure.generateToken())
                .query("sakId", "sak-1")
                .query("fagsystem", "AAP")
                .query("behandlingId", "beh-1")
                .query("klassekode", "DAGP")
                .query("fom", "2026-01-01")
                .query("tom", "2026-01-31")
        )
        assertEquals(HttpStatus.OK, response.status)

        val uslukkede = TestRuntime.httpClient(
            Request(Method.GET, "/api/brann/dobbeltutbetalinger")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<List<Suspect>>()

        assertTrue(uslukkede.isEmpty())
    }

    @Test
    fun `håndtering fjerner dobbeltutbetalingen fra uhåndterte`() = runTest(TestRuntime.context) {
        saveStatus(key = "k1", offset = offset, linjer = listOf(linje()))
        saveStatus(key = "k2", offset = offset, linjer = listOf(linje()))

        val response = TestRuntime.httpClient(
            Request(Method.POST, "/api/brann/dobbeltutbetalinger")
                .bearerAuth(TestRuntime.azure.generateToken())
                .query("sakId", "sak-1")
                .query("fagsystem", "AAP")
                .query("behandlingId", "beh-1")
                .query("klassekode", "DAGP")
                .query("fom", "2026-01-01")
                .query("tom", "2026-01-31")
        )
        assertEquals(HttpStatus.OK, response.status)

        val now = Instant.now().toEpochMilli()
        val uhåndterte = transaction {
            DobbeltutbetalingService.finnUhåndterte(now - 60_000, now + 60_000)
        }
        assertTrue(uhåndterte.isEmpty())
    }

    @Test
    fun `POST dobbeltutbetalinger slukk er idempotent`() = runTest(TestRuntime.context) {
        repeat(3) {
            val response = TestRuntime.httpClient(
                Request(Method.POST, "/api/brann/dobbeltutbetalinger/slukk")
                    .bearerAuth(TestRuntime.azure.generateToken())
                    .query("sakId", "sak-1")
                    .query("fagsystem", "AAP")
                    .query("behandlingId", "beh-1")
                    .query("klassekode", "DAGP")
                    .query("fom", "2026-01-01")
                    .query("tom", "2026-01-31")
            )
            assertEquals(HttpStatus.OK, response.status)
        }

        val kjente = transaction { KjentDobbeltutbetaling.findAll() }
        assertEquals(1, kjente.size)
        assertTrue(kjente.single().slukketAt != null)
    }

    @Test
    fun `slukking skjuler brannen men ikke dobbeltutbetalingen i dashboardet`() = runTest(TestRuntime.context) {
        saveStatus(key = "k1", offset = offset, linjer = listOf(linje()))
        saveStatus(key = "k2", offset = offset, linjer = listOf(linje()))

        val response = TestRuntime.httpClient(
            Request(Method.POST, "/api/brann/dobbeltutbetalinger/slukk")
                .bearerAuth(TestRuntime.azure.generateToken())
                .query("sakId", "sak-1")
                .query("fagsystem", "AAP")
                .query("behandlingId", "beh-1")
                .query("klassekode", "DAGP")
                .query("fom", "2026-01-01")
                .query("tom", "2026-01-31")
        )

        assertEquals(HttpStatus.OK, response.status)
        val kjente = transaction { KjentDobbeltutbetaling.findAll() }
        assertTrue(kjente.single().slukketAt != null)

        val uvarslede = TestRuntime.httpClient(
            Request(Method.GET, "/api/brann/dobbeltutbetalinger")
                .bearerAuth(TestRuntime.azure.generateToken())
        ).bodyAs<List<Suspect>>()
        assertTrue(uvarslede.isEmpty())

        val now = Instant.now().toEpochMilli()
        val uhåndterte = transaction {
            DobbeltutbetalingService.finnUhåndterte(now - 60_000, now + 60_000)
        }
        assertEquals(1, uhåndterte.size)
    }

    @Test
    fun `historisk slukking uten saksinformasjon skjuler samme dobbeltutbetaling i alle saker`() = runTest(TestRuntime.context) {
        saveStatus(key = "k1", offset = offset, linjer = listOf(linje()))
        saveStatus(key = "k2", offset = offset, linjer = listOf(linje()))

        transaction {
            KjentDobbeltutbetaling(
                behandlingId = "beh-1",
                klassekode = "DAGP",
                fom = LocalDate.of(2026, 1, 1),
                tom = LocalDate.of(2026, 1, 31),
                sakId = "",
                fagsystem = "",
            ).slukk()
        }

        val result = TestRuntime.httpClient(
            Request(Method.GET, "/api/brann/dobbeltutbetalinger")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<List<Suspect>>()

        assertTrue(result.isEmpty())
    }

    @Test
    fun `håndtering og slukking krever sakId og fagsystem`() = runTest(TestRuntime.context) {
        for (path in listOf("/api/brann/dobbeltutbetalinger", "/api/brann/dobbeltutbetalinger/slukk")) {
            val request = Request(Method.POST, path)
                .bearerAuth(TestRuntime.azure.generateToken())
                .query("behandlingId", "beh-1")
                .query("klassekode", "DAGP")
                .query("fom", "2026-01-01")
                .query("tom", "2026-01-31")

            assertEquals(HttpStatus.BAD_REQUEST, TestRuntime.httpClient(request.query("fagsystem", "AAP")).status)
            assertEquals(HttpStatus.BAD_REQUEST, TestRuntime.httpClient(request.query("sakId", "sak-1")).status)
        }
        assertTrue(transaction { KjentDobbeltutbetaling.findAll() }.isEmpty())
    }

    @Test
    fun `GET dobbeltutbetalinger grupperer ikke oppdrag uten sakId`() = runTest(TestRuntime.context) {
        saveStatus(key = "k1", offset = offset, sakId = "", linjer = listOf(linje()))
        saveStatus(key = "k2", offset = offset, sakId = "", linjer = listOf(linje()))
        saveStatus(key = "k3", offset = offset, linjer = listOf(linje()))
        saveStatus(key = "k4", offset = offset, linjer = listOf(linje()))

        val result = TestRuntime.httpClient(
            Request(Method.GET, "/api/brann/dobbeltutbetalinger")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<List<Suspect>>()

        val suspect = result.single()
        assertEquals("sak-1", suspect.sakId)
        assertEquals(setOf("k3", "k4"), suspect.kilder.values.map { it.key }.toSet())
    }

    @Test
    fun `GET dobbeltutbetalinger henter sakId fra oppdrag og skiller ulike saker med lik behandlingId`() = runTest(TestRuntime.context) {
        saveStatus(key = "k1", offset = offset, sakId = "sak-1", linjer = listOf(linje(behandlingId = "1")))
        saveStatus(key = "k2", offset = offset, sakId = "sak-2", linjer = listOf(linje(behandlingId = "1")))

        val result = TestRuntime.httpClient(
            Request(Method.GET, "/api/brann/dobbeltutbetalinger")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<List<Suspect>>()

        assertTrue(result.isEmpty())
    }

    @Test
    fun `GET dobbeltutbetalinger returnerer sakId fra oppdrag ved duplikat i samme sak`() = runTest(TestRuntime.context) {
        saveStatus(key = "k1", offset = offset, sakId = "sak-1", linjer = listOf(linje(behandlingId = "1")))
        saveStatus(key = "k2", offset = offset, sakId = "sak-1", linjer = listOf(linje(behandlingId = "1")))

        val result = TestRuntime.httpClient(
            Request(Method.GET, "/api/brann/dobbeltutbetalinger")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<List<Suspect>>()

        assertEquals(1, result.size)
        assertEquals("sak-1", result.single().sakId)
        assertEquals("AAP", result.single().fagsystem)
    }

    @Test
    fun `slukking med sakId skjuler kun den aktuelle saken`() = runTest(TestRuntime.context) {
        saveStatus(key = "k1", offset = offset, sakId = "sak-1", linjer = listOf(linje(behandlingId = "1")))
        saveStatus(key = "k2", offset = offset, sakId = "sak-1", linjer = listOf(linje(behandlingId = "1")))
        saveStatus(key = "k3", offset = offset, sakId = "sak-2", linjer = listOf(linje(behandlingId = "1")))
        saveStatus(key = "k4", offset = offset, sakId = "sak-2", linjer = listOf(linje(behandlingId = "1")))

        val response = TestRuntime.httpClient(
            Request(Method.POST, "/api/brann/dobbeltutbetalinger/slukk")
                .bearerAuth(TestRuntime.azure.generateToken())
                .query("sakId", "sak-1")
                .query("fagsystem", "AAP")
                .query("behandlingId", "1")
                .query("klassekode", "DAGP")
                .query("fom", "2026-01-01")
                .query("tom", "2026-01-31")
        )
        assertEquals(HttpStatus.OK, response.status)

        val result = TestRuntime.httpClient(
            Request(Method.GET, "/api/brann/dobbeltutbetalinger")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<List<Suspect>>()

        assertEquals(1, result.size)
        assertEquals("sak-2", result.single().sakId)
    }

    private suspend fun saveOppdrag(
        key: String,
        offset: Long,
        sakId: String,
        fagområde: String = "AAP",
    ) {
        val now = Instant.now().toEpochMilli()
        val xml = """
            <ns2:oppdrag xmlns:ns2="http://www.trygdeetaten.no/skjema/oppdrag">
                <oppdrag-110>
                    <kodeFagomraade>$fagområde</kodeFagomraade>
                    <fagsystemId>$sakId</fagsystemId>
                </oppdrag-110>
            </ns2:oppdrag>
        """.trimIndent()
        val dao = Daos(
            version = "v1",
            topic_name = Topics.oppdrag.name,
            key = key,
            value = xml,
            partition = 0,
            offset = offset,
            timestamp_ms = now,
            stream_time_ms = now,
            system_time_ms = now,
            trace_id = null,
        )
        transaction {
            dao.insert(Channel.Oppdrag.table)
        }
    }

    private suspend fun saveStatus(
        key: String = UUID.randomUUID().toString(),
        offset: Long = 1,
        sakId: String? = "sak-1",
        linjer: List<DetaljerLinje> = emptyList(),
    ) {
        if (sakId != null) {
            saveOppdrag(key = key, offset = this.offset, sakId = sakId)
        }
        val now = Instant.now().toEpochMilli()
        val statusReply = StatusReply(
            status = Status.OK,
            detaljer = Detaljer(ytelse = Fagsystem.AAP, linjer = linjer),
        )
        val dao = Daos(
            version = "v1",
            topic_name = Topics.status.name,
            key = key,
            value = KotlinxJson.encodeToString(statusReply),
            partition = 0,
            offset = offset,
            timestamp_ms = now,
            stream_time_ms = now,
            system_time_ms = now,
            trace_id = null,
        )
        transaction {
            dao.insert(Channel.Status.table)
        }
    }

    private fun linje(
        behandlingId: String = "beh-1",
        klassekode: String = "DAGP",
        fom: LocalDate = LocalDate.of(2026, 1, 1),
        tom: LocalDate = LocalDate.of(2026, 1, 31),
        beløp: UInt = 5000u,
    ) = DetaljerLinje(
        behandlingId = behandlingId,
        fom = fom,
        tom = tom,
        beløp = beløp,
        vedtakssats = null,
        klassekode = klassekode,
    )
}
