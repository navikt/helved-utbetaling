package peisschtappern

import kotlinx.coroutines.test.runTest
import org.http4k.core.Method
import org.http4k.core.Request
import org.http4k.core.Status as HttpStatus
import libs.jdbc.concurrency.transaction
import libs.jdbc.truncate
import libs.kafka.*
import libs.xml.XMLMapper
import models.*
import no.trygdeetaten.skjema.oppdrag.Oppdrag
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Disabled
import java.time.Instant
import java.util.UUID
import kotlin.test.*

private var offset: Long = 1
    get() = field++

class ApiTest {
    @AfterEach
    fun resetProducers() {
        TestRuntime.kafka.getProducer(Channel.Oppdrag.topic).clear()
        TestRuntime.kafka.getProducer(Channel.Utbetalinger.topic).clear()
        TestRuntime.kafka.getProducer(Channel.DpIntern.topic).clear()
        TestRuntime.kafka.getProducer(Channel.TsIntern.topic).clear()
        TestRuntime.kafka.getProducer(Channel.Status.topic).clear()
        TestRuntime.jdbc.truncate("peisschtappern.oppdrag")
        TestRuntime.jdbc.truncate("peisschtappern.utbetalinger")
        TestRuntime.jdbc.truncate("peisschtappern.pending_utbetalinger")
        TestRuntime.jdbc.truncate("peisschtappern.simuleringer")
        TestRuntime.jdbc.truncate("peisschtappern.aap")
        TestRuntime.jdbc.truncate("peisschtappern.aapintern")
        TestRuntime.jdbc.truncate("peisschtappern.dpintern")
        TestRuntime.jdbc.truncate("peisschtappern.tsintern")
        TestRuntime.jdbc.truncate("peisschtappern.avstemming")
    }

    @Test
    fun `lists topics registered in peisschtappern`() = runTest(TestRuntime.context) {
        val topics = TestRuntime.httpClient(
            Request(Method.GET, "/api/topics")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<List<String>>()

        assertEquals(Channel.all().sortedBy(Channel::revision).map { it.topic.name }, topics)
    }

    @Test
    fun `can query for key`() = runTest(TestRuntime.context) {
        save(Channel.Aap, "testkey", offset = offset)
        save(Channel.Utbetalinger, "testkey", offset = offset)
        save(Channel.Simuleringer, offset = offset)

        val result = TestRuntime.httpClient(
            Request(Method.GET, "/api/messages?key=testkey")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<Page>()

        assertEquals(2, result.total)
        assertTrue(result.items.map { it.topic_name }.containsAll(listOf(Topics.utbetalinger.name, Topics.aap.name)))
    }

    @Test
    fun `get a single message`() = runTest(TestRuntime.context) {
        val offset = offset
        val key = UUID.randomUUID().toString()
        save(Channel.Dp, key = key, offset = offset)

        val result = TestRuntime.httpClient(
            Request(Method.GET, "/api/messages/${Channel.Dp.topic.name}/0/$offset")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<Daos>()

        assertEquals(key, result.key)
    }

    @Test
    fun `can query for topics`() = runTest(TestRuntime.context) {
        save(Channel.AapIntern, offset = offset)
        save(Channel.Utbetalinger, offset = offset)
        save(Channel.Simuleringer, offset = offset)

        val result = TestRuntime.httpClient(
            Request(Method.GET, "/api/messages?topics=helved.utbetalinger-aap.v1,helved.simuleringer.v1")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<Page>()

        assertTrue(
            result.items
                .map { it.topic_name }
                .all { listOf(Topics.aapIntern.name, Topics.simuleringer.name).contains(it) }
        )
    }

    @Test
    fun `can query for value, include`() = runTest(TestRuntime.context) {
        val sakId = "BFH123DN"
        save(Channel.Aap, value = "{\"sakId\":\"$sakId\"}", offset = offset)
        save(Channel.Utbetalinger, offset = offset)
        save(Channel.Simuleringer, offset = offset)

        val result = TestRuntime.httpClient(
            Request(Method.GET, "/api/messages?value=$sakId")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<Page>()

        assertEquals(1, result.total)
        assertTrue(result.items.first().value!!.contains(sakId))
    }

    @Test
    fun `can query for value, exclude`() = runTest(TestRuntime.context) {
        val a = "BFH123DN"
        val b = "LKAMSCDQ"
        val c = "pCPCNQWn"
        val key = UUID.randomUUID().toString()
        save(Channel.Aap, value = "{\"sakId\":\"$a\"}", key = key, offset = offset)
        save(Channel.Aap, value = "{\"sakId\":\"$b\"}", key = key, offset = offset)
        save(Channel.Oppdrag, value = TestData.oppdragXml(c), key = key, offset = offset)

        val result = TestRuntime.httpClient(
            Request(Method.GET, "/api/messages?key=${key}&topics=${Channel.Aap.topic.name},${Channel.Oppdrag.topic.name}&value=!$c")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<Page>()

        assertEquals(2, result.total)
        assertTrue(result.items.none { it.value?.contains(c) ?: false })
    }

    @Test
    fun `can query for multiple values`() = runTest(TestRuntime.context) {
        val sakId = "AB12345"
        val behandlingId = "BC23456"
        save(Channel.Aap, value = "{\"sakId\":\"$sakId\"}", offset = offset)
        save(Channel.Aap, value = "{\"behandlingId\":\"$behandlingId\"}", offset = offset)
        save(Channel.Utbetalinger, offset = offset)
        save(Channel.Simuleringer, offset = offset)

        val result = TestRuntime.httpClient(
            Request(Method.GET, "/api/messages?value=$sakId,$behandlingId")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<Page>()

        assertEquals(2, result.total)
        assertNotNull(result.items.find { it.value!!.contains(sakId) })
        assertNotNull(result.items.find { it.value!!.contains(behandlingId) })
    }

    @Test
    fun `can query for fom, tom and value`() = runTest(TestRuntime.context) {
        val result =
            TestRuntime.httpClient(
                Request(Method.GET, "/api/messages?fom=2025-05-21T10:48:29.336Z&tom=2025-05-28T10:48:29.336Z&value=4NiJMF4")
                    .bearerAuth(TestRuntime.azure.generateToken())
                    .acceptJson()
            )

        assertEquals(HttpStatus.OK, result.status)
    }

    @Test
    fun `can query for fom-tom`() = runTest(TestRuntime.context) {
        val before = Instant.now().minusSeconds(10L)
        val now = Instant.now()
        val later = Instant.now().plusSeconds(10L)
        val key = UUID.randomUUID().toString()

        save(Channel.Aap, key = key, timestamp = before.toEpochMilli(), offset = offset)
        save(Channel.Utbetalinger, key = key, timestamp = now.toEpochMilli(), offset = offset)
        save(Channel.Simuleringer, key = key, timestamp = later.toEpochMilli(), offset = offset)

        val fom = now.minusSeconds(5L).toString()
        val tom = now.plusSeconds(5L).toString()

        val result = TestRuntime.httpClient(
            Request(Method.GET, "/api/messages?fom=$fom&tom=$tom&key=$key")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<Page>()

        assertEquals(1, result.total)
        assertEquals(Topics.utbetalinger.name, result.items.first().topic_name)
    }
    @Test
    fun `can query messages for fom-tom`() = runTest(TestRuntime.context) {
        save(Channel.Aap, offset = offset)
        save(Channel.Aap, offset = offset)
        save(Channel.Aap, offset = offset)
        save(Channel.Aap, offset = offset)
        save(Channel.Aap, offset = offset)

        val now = Instant.now()
        val fom = now.minusSeconds(5L).toString()
        val tom = now.plusSeconds(5L).toString()

        val result = TestRuntime.httpClient(
            Request(Method.GET, "/api/messages/aap.utbetaling.v1?fom=$fom&tom=$tom")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<List<Daos>>()

        assertEquals(5, result.size)
    }

    @Test
    fun `test kvittering endpoint overwrites oppdrag with manual kvittering`() = runTest(TestRuntime.context) {
        val offset = offset
        val xmlMapper = XMLMapper<Oppdrag>()
        val initialOppdrag = xmlMapper.readValue(TestData.oppdragXml())

        val key = "202503271001"
        val oppdragProducer = TestRuntime.kafka.getProducer(Topic("helved.oppdrag.v1", xml<Oppdrag>()))
        oppdragProducer.send(key, initialOppdrag)
        save(Channel.Oppdrag, key = key, value = TestData.oppdragXml(), offset = offset)

        val kvitteringRequest = KvitteringRequest(
            key = key,
            offset = "$offset",
            partition = "0",
            alvorlighetsgrad = "00",
            beskrMelding = "Test",
            kodeMelding = "Test",
            reason = "en grunn"
        )

        TestRuntime.httpClient(
            Request(Method.POST, "/manuell-kvittering")
                .bearerAuth(TestRuntime.azure.generateToken())
                .json(kvitteringRequest)
        ).let {
            assertEquals(HttpStatus.OK, it.status)
        }

        assertEquals(2, oppdragProducer.history().size)

        val updatedMessage = oppdragProducer.history().last().second

        assertNotNull(updatedMessage.mmel)
        assertEquals("00", updatedMessage.mmel.alvorlighetsgrad)
        assertEquals("Test", updatedMessage.mmel.beskrMelding)
        assertEquals("Test", updatedMessage.mmel.kodeMelding)
    }

    @Test
    fun `get timers`() = runTest(TestRuntime.context) {
        TestRuntime.httpClient(
            Request(Method.GET, "/api/brann")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<List<TimerDao>>()
    }

    @Test
    fun `get hendelser for sak`() = runTest(TestRuntime.context) {
        val fagsystem = "AAP"
        val sakId = "acoqwucbqwodijc"
        val value = """{"sakId":"$sakId","fagsystem":"$fagsystem"}"""
        val key = UUID.randomUUID().toString()
        save(Channel.AapIntern, key = key, value = value, offset = offset)
        save(Channel.Utbetalinger, value = value, offset = offset)
        save(Channel.Simuleringer, value = TestData.simuleringXml(sakId, fagsystem), offset = offset)
        save(Channel.Oppdrag, key = key, value = TestData.oppdragXml(sakId, fagsystem = fagsystem), offset = offset)
        save(Channel.Status, key = key, value = value, offset = offset)

        val daos = TestRuntime.httpClient(
            Request(Method.GET, "/api/saker/$sakId/$fagsystem")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<List<Daos>>()

        assertEquals(5, daos.size)
    }

    @Test
    fun `tomme statuser kobles til sak`() = runTest(TestRuntime.context) {
        val fagsystem = "AAP"
        val sakId = "lkvlinweoc"
        val tomStatus = """
            {
              "status": "OK",
              "detaljer": null,
              "error": null,
              "simulering": false
            }
        """.trimIndent()
        val key = UUID.randomUUID().toString()
        save(Channel.Status, key = key, value = tomStatus, offset = offset)
        save(Channel.Aap, key = key, value = """{"sakId":"$sakId"}""", offset = offset)

        val daos = TestRuntime.httpClient(
            Request(Method.GET, "/api/saker/$sakId/$fagsystem")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<List<Daos>>()

        assertEquals(2, daos.size)
    }

    @Test
    fun `pending til utbetaling sends json to kafka`() = runTest(TestRuntime.context) {
        val offset = offset
        val jsonPayload = """
            {"dryrun":false,"originalKey":"213ae04f-d3cd-433b-9a71-992905d5043c","fagsystem":"TILLEGGSSTØNADER","uid":"dda57903-7349-4cb2-9d3e-0012e2b28590","action":"DELETE","førsteUtbetalingPåSak":false,"sakId":"200001343","behandlingId":"2259","lastPeriodeId":"200001343#0","personident":"15510060730","vedtakstidspunkt":"2026-01-05T12:59:33.235","stønad":"LÆREMIDLER_AAP","beslutterId":"VL","saksbehandlerId":"VL","periodetype":"UKEDAG","avvent":null,"perioder":[{"fom":"2025-10-15","tom":"2025-10-15","beløp":2703,"betalendeEnhet":null,"vedtakssats":null}]}
        """.trimIndent()
        val key = "213ae04f-d3cd-433b-9a71-992905d5043c"

        save(Channel.PendingUtbetalinger, key = key, value = jsonPayload, offset = offset)

        val requestBody = MessageRequest(
            Channel.PendingUtbetalinger.topic.name,
            "0",
            "$offset",
            "some reason"
        )

        TestRuntime.httpClient(
            Request(Method.POST, "/pending-til-utbetaling")
                .bearerAuth(TestRuntime.azure.generateToken())
                .json(requestBody)
        ).apply {
            assertEquals(HttpStatus.OK, status)
        }

        val producer = TestRuntime.kafka.getProducer(Topic("helved.utbetalinger.v1", json<Utbetaling>()))
        assertEquals(1, producer.history().size)

        val (recordKey, _) = producer.history().last()

        assertEquals(key, recordKey)
    }

    @Test
    fun `endre utbetaling sends validated json to kafka with manuell endring headers`() = runTest(TestRuntime.context) {
        val key = "213ae04f-d3cd-433b-9a71-992905d5043c"
        val jsonPayload = """
            {"dryrun":false,"originalKey":"213ae04f-d3cd-433b-9a71-992905d5043c","fagsystem":"TILLEGGSSTØNADER","uid":"dda57903-7349-4cb2-9d3e-0012e2b28590","action":"DELETE","førsteUtbetalingPåSak":false,"sakId":"200001343","behandlingId":"2259","lastPeriodeId":"200001343#0","sistePeriode":{"fom":"2025-10-15","tom":"2025-10-15","beløp":2703,"betalendeEnhet":null,"vedtakssats":null},"personident":"15510060730","vedtakstidspunkt":"2026-01-05T12:59:33.235","stønad":"LÆREMIDLER_AAP","beslutterId":"VL","saksbehandlerId":"VL","periodetype":"UKEDAG","avvent":null,"perioder":[{"fom":"2025-10-15","tom":"2025-10-15","beløp":2703,"betalendeEnhet":null,"vedtakssats":null}]}
        """.trimIndent()

        val requestBody = EndreUtbetalingRequest(
            key = key,
            value = jsonPayload,
            reason = "satt inn manglende sistePeriode",
        )

        TestRuntime.httpClient(
            Request(Method.POST, "/endre-utbetaling")
                .bearerAuth(TestRuntime.azure.generateToken())
                .json(requestBody)
        ).apply {
            assertEquals(HttpStatus.OK, status)
        }

        val producer = TestRuntime.kafka.getProducer(Topic("helved.utbetalinger.v1", json<Utbetaling>()))
        assertEquals(1, producer.history().size)

        val (recordKey, value, headers) = producer.historyWithHeaders().last()
        assertEquals(key, recordKey)
        assertNotNull(value.sistePeriode)
        assertEquals("true", headers["manuelt-endret"])
        assertEquals("ENDRING", headers["endret-type"])
        assertNotNull(headers["endret-av"])
        assertNotNull(headers["endret-tidspunkt"])
        assertEquals("satt inn manglende sistePeriode", headers["endret-aarsak"])
    }

    @Test
    fun `endre utbetaling rejects invalid json`() = runTest(TestRuntime.context) {
        val requestBody = EndreUtbetalingRequest(
            key = "some-key",
            value = "{not valid json",
            reason = "en grunn",
        )

        TestRuntime.httpClient(
            Request(Method.POST, "/endre-utbetaling")
                .bearerAuth(TestRuntime.azure.generateToken())
                .json(requestBody)
        ).apply {
            assertEquals(HttpStatus.BAD_REQUEST, status)
        }

        val producer = TestRuntime.kafka.getProducer(Topic("helved.utbetalinger.v1", json<Utbetaling>()))
        assertEquals(0, producer.history().size)
    }

    @Test
    fun `resend oppdrag`() = runTest(TestRuntime.context) {
        val offset = offset
        save(Channel.Oppdrag, value = TestData.oppdragXml(), offset = offset)
        val request = MessageRequest(Channel.Oppdrag.topic.name, "0", "$offset", "some reason")

        TestRuntime.httpClient(
            Request(Method.POST, "/api/resend")
                .bearerAuth(TestRuntime.azure.generateToken())
                .json(request)
        ).apply {
            assertEquals(HttpStatus.OK, status)
        }

        val producer = TestRuntime.kafka.getProducer(Channel.Oppdrag.topic)
        assertEquals(1, producer.history().size)
    }

    @Test
    fun `resend dagpenger`() = runTest(TestRuntime.context) {
        val offset = offset
        val utbetaling =
            """{"sakId": "AZvF9zVMdJyupoNo8ec8vg==","behandlingId": "AZvVuTf0d+KNOpkkQ05i7w==","ident": "27427413301","vedtakstidspunktet": "2026-01-19T11:12:26.301381","utbetalinger": []}"""
        save(Channel.DpIntern, value = utbetaling, offset = offset)

        val request = MessageRequest(Channel.DpIntern.topic.name, "0", "$offset", "some reason")

        TestRuntime.httpClient(
            Request(Method.POST, "/api/resend")
                .bearerAuth(TestRuntime.azure.generateToken())
                .json(request)
        ).apply {
            assertEquals(HttpStatus.OK, status)
        }

        val producer = TestRuntime.kafka.getProducer(Channel.DpIntern.topic)
        assertEquals(1, producer.history().size)
    }

    @Test
    fun `resend ts`() = runTest(TestRuntime.context) {
        val offset = offset
        val utbetaling =
            """{"sakId": "200001399","behandlingId": "2349","personident": "18528506875","vedtakstidspunkt": "2026-01-19T13:03:41.50704551","periodetype": "UKEDAG","saksbehandler": null,"beslutter": null,"utbetalinger": [{"id":"f59abb5e-dc4b-42bb-8a02-92c766778bcf","stønad": "DAGLIG_REISE_AAP","perioder":[{"fom":"2026-01-05","tom": "2026-01-05","beløp": 1450,"betalendeEnhet": null}],"brukFagområdeTillst": false}]}""".trimIndent()
        save(Channel.TsIntern, value = utbetaling, offset = offset)

        val request = MessageRequest(Channel.TsIntern.topic.name, "0", "$offset", "some reason")

        TestRuntime.httpClient(
            Request(Method.POST, "/api/resend")
                .bearerAuth(TestRuntime.azure.generateToken())
                .json(request)
        ).apply {
            assertEquals(HttpStatus.OK, status)
        }

        val producer = TestRuntime.kafka.getProducer(Channel.TsIntern.topic)
        assertEquals(1, producer.history().size)
    }

    @Test
    fun `fetch paginated messages`() = runTest(TestRuntime.context) {
        val offset = offset
        val key = UUID.randomUUID().toString()
        save(Channel.Aap, key = key, offset = offset)
        save(Channel.Utbetalinger, key = key, offset = offset)
        save(Channel.Simuleringer, key = key, offset = offset)
        save(Channel.Oppdrag, key = key, offset = offset, value = TestData.oppdragXml(alvorlighetsgrad = "00"))

        val pageSize = 2

        val firstPage = TestRuntime.httpClient(
            Request(Method.GET, "/api/messages?page=1&pageSize=$pageSize&key=$key")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<Page>()

        assertEquals(2, firstPage.items.size)
        assertEquals(4, firstPage.total)

        val secondPage = TestRuntime.httpClient(
            Request(Method.GET, "/api/messages?page=2&pageSize=$pageSize&key=$key")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<Page>()

        assertEquals(2, secondPage.items.size)
        assertEquals(4, secondPage.total)

        firstPage.items.forEach { a ->
            assertTrue(secondPage.items.none { b -> a.topic_name == b.topic_name })
        }
    }

    @Test
    fun `fetch sorted paginated messages`() = runTest(TestRuntime.context) {
        val key = UUID.randomUUID().toString()
        save(Channel.Aap, key = key, offset = 1)
        save(Channel.Utbetalinger, key = key, offset = 56)
        save(Channel.Simuleringer, key = key, offset = 34)
        save(Channel.Oppdrag, key = key, offset = 999, value = TestData.oppdragXml(alvorlighetsgrad = "00"))

        val pageSize = 2

        val firstPage = TestRuntime.httpClient(
            Request(Method.GET, "/api/messages?page=1&pageSize=$pageSize&key=$key&orderBy=offset&direction=ASC")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<Page>()

        assertEquals(1, firstPage.items.first().offset)
        assertEquals(34, firstPage.items.last().offset)

        assertEquals(2, firstPage.items.size)
        assertEquals(4, firstPage.total)

        val secondPage = TestRuntime.httpClient(
            Request(Method.GET, "/api/messages?page=2&pageSize=$pageSize&key=$key&orderBy=offset&direction=ASC")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<Page>()

        assertEquals(56, secondPage.items.first().offset)
        assertEquals(999, secondPage.items.last().offset)

        assertEquals(2, secondPage.items.size)
        assertEquals(4, secondPage.total)

        firstPage.items.forEach { a ->
            assertTrue(secondPage.items.none { b -> a.topic_name == b.topic_name })
        }
    }

    @Test
    fun `fetch messages with status`() = runTest(TestRuntime.context) {
        val offset = offset
        val key = UUID.randomUUID().toString()
        save(Channel.Aap, key = key, offset = offset)
        save(Channel.Utbetalinger, key = key, offset = offset)
        save(Channel.Simuleringer, key = key, offset = offset)
        save(Channel.Oppdrag, key = key, offset = offset, value = TestData.oppdragXml(alvorlighetsgrad = "00"))

        val result = TestRuntime.httpClient(
            Request(Method.GET, "/api/messages?page=1&key=$key&status=OK")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<Page>()

        assertEquals(1, result.total)
    }

    @Test
    fun `fetch messages with fagsystem`() = runTest(TestRuntime.context) {
        val offset = offset
        val key = UUID.randomUUID().toString()
        save(Channel.Ts, key = key, offset = offset)
        save(Channel.Utbetalinger, key = key, offset = offset, value = """{"sakId":"123","fagsystem":"TILLST"}""")
        save(
            Channel.Oppdrag,
            key = key,
            offset = offset,
            value = TestData.oppdragXml(alvorlighetsgrad = "00", fagsystem = "TILLEGGSSTØNADER")
        )

        TestRuntime.httpClient(
            Request(Method.GET, "/api/messages?page=1&key=$key&fagsystem=TILLSTDR")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        )
            .bodyAs<Page>()
            .also {
                assertEquals(3, it.total)
            }

        TestRuntime.httpClient(
            Request(Method.GET, "/api/messages?page=1&key=$key&fagsystem=AAP")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        )
            .bodyAs<Page>()
            .also {
                assertEquals(0, it.total)
            }
    }

    @Disabled("Denne er flaky, burde sikkert skrives om")
    @Test
    fun `fetch avstemminger between fom and tom`() = runTest(TestRuntime.context) {
        val before = Instant.now().minusSeconds(60L)
        val now = Instant.now()
        val later = Instant.now().plusSeconds(60L)

        save(Channel.Avstemming, key = "old", timestamp = before.toEpochMilli(), offset = offset)
        save(Channel.Avstemming, key = "match", timestamp = now.toEpochMilli(), offset = offset)
        save(Channel.Avstemming, key = "future", timestamp = later.toEpochMilli(), offset = offset)

        val fom = now.minusSeconds(5L)
        val tom = now.plusSeconds(5L)

        val result = TestRuntime.httpClient(
            Request(Method.GET, "/api/avstemminger?fom=$fom&tom=$tom")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<List<Daos>>()

        assertEquals(1, result.size)
        assertEquals("match", result.first().key)
    }

    @Test
    fun `fetch dryrun for sak`() = runTest(TestRuntime.context) {
        val sakId = "kjsadnbcqiojwck"
        val key = UUID.randomUUID().toString()
        save(Channel.Dp, key = key, value = """{"sakId":"$sakId"}""", offset = offset)
        save(Channel.DryrunDp, key = key, offset = offset)

        val daos = TestRuntime.httpClient(
            Request(Method.GET, "/api/saker/$sakId/DP")
                .bearerAuth(TestRuntime.azure.generateToken())
                .acceptJson()
        ).bodyAs<List<Daos>>()

        assertEquals(2, daos.size)
    }

    @Test
    fun `send ok-status with TILLEGGSSTØNADER fagsystem header`() = runTest(TestRuntime.context) {
        val key = UUID.randomUUID().toString()
        val request = OkStatusRequest(key = key, reason = "testingtesting", fagsystem = "TILLEGGSSTØNADER")

        TestRuntime.httpClient(
            Request(Method.POST, "/ok-status")
                .bearerAuth(TestRuntime.azure.generateToken())
                .json(request)
        ).apply {
            assertEquals(HttpStatus.OK, status)
        }

        val producer = TestRuntime.kafka.getProducer(Channel.Status.topic)
        val history = producer.historyWithHeaders()
        assertEquals(1, history.size)
        val (recordKey, _, headers) = history.last()
        assertEquals(key, recordKey)
        assertEquals("TILLEGGSSTØNADER", headers["fagsystem"])
        assertEquals("true", headers["manuelt-endret"])
        assertEquals("STATUS_OK", headers["endret-type"])
        assertNotNull(headers["endret-av"])
        assertNotNull(headers["endret-tidspunkt"])
        assertEquals("testingtesting", headers["endret-aarsak"])
    }

    private suspend fun save(
        channel: Channel,
        key: String = UUID.randomUUID().toString(),
        value: String = """{ "sakId": "123" }""",
        timestamp: Long = Instant.now().toEpochMilli(),
        commitHash: String = "test",
        offset: Long,
        headers: List<Header> = emptyList(),
    ) {
        val dao = Daos(
            topic_name = channel.topic.name,
            version = "v1",
            key = key,
            value = value,
            partition = 0,
            offset = offset,
            timestamp_ms = timestamp,
            stream_time_ms = timestamp,
            system_time_ms = timestamp,
            trace_id = null,
            commit = commitHash,
            headers = headers,
        )

        transaction {
            dao.insert(channel.table)
        }
    }
}
