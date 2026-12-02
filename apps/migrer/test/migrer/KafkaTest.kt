package migrer

import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import libs.kafka.Names
import libs.kafka.StreamsMock
import models.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class KafkaTest {
    private val peis = PeisFake()
    private val service = Service(PeisClient(peis.config))
    private val kafka = StreamsMock()
    private val prometheus = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)

    @BeforeEach
    fun setup() {
        Names.clear()
        peis.messages(TestData.dp())
        service.loadUids()
        kafka.connect(createTopology(kafka, service), peis.config.kafka, prometheus)
    }

    @AfterEach
    fun close() {
        kafka.close()
        prometheus.close()
        peis.close()
        Names.clear()
    }

    @Test
    fun `bytter UID og key men bevarer betalingsdata og skriver DELETE på gammel key`() {
        val original = TestData.utbetaling()
        val newUid = newDpUId("123", TestData.MELDEPERIODE, StønadTypeDagpenger.DAGPENGER)
        val topic = kafka.testTopic(Topics.utbetalinger)

        topic.produce(original.uid.toString(), original)

        topic.assertThat()
            .hasTotal(2)
            .has(newUid.toString(), original.copy(uid = newUid))
            .has(original.uid.toString(), original.copy(action = Action.DELETE))
            .hasHeader(newUid.toString(), MIGRATED to original.uid.toString(), index = 0)
            .hasHeader(original.uid.toString(), MIGRATED to original.uid.toString(), index = 1)
        assertEquals(1, service.snapshot().recordsProcessed)
    }

    @Test
    fun `bevarer DELETE på migrert betaling`() {
        val original = TestData.utbetaling().copy(action = Action.DELETE)
        val newUid = newDpUId("123", TestData.MELDEPERIODE, StønadTypeDagpenger.DAGPENGER)
        val topic = kafka.testTopic(Topics.utbetalinger)

        topic.produce(original.uid.toString(), original)

        topic.assertThat()
            .hasTotal(2)
            .has(newUid.toString(), original.copy(uid = newUid))
            .has(original.uid.toString(), original)
    }

    @Test
    fun `ignorerer migrerte records og syntetiske DELETE ved replay`() {
        val original = TestData.utbetaling()
        val newUid = newDpUId("123", TestData.MELDEPERIODE, StønadTypeDagpenger.DAGPENGER)
        val topic = kafka.testTopic(Topics.utbetalinger)
        val headers = mapOf(MIGRATED to original.uid.toString())

        topic.produce(newUid.toString(), headers) { original.copy(uid = newUid) }
        topic.produce(original.uid.toString(), headers) { original.copy(action = Action.DELETE) }

        topic.assertThat().isEmpty()
        assertEquals(0, service.snapshot().recordsProcessed)
    }

    @Test
    fun `ignorerer andre fagsystemer og tombstones`() {
        val original = TestData.utbetaling().copy(fagsystem = Fagsystem.AAP)
        val topic = kafka.testTopic(Topics.utbetalinger)

        topic.produce(original.uid.toString(), original)
        topic.tombstone(original.uid.toString())

        topic.assertThat().isEmpty()
        assertEquals(0, service.snapshot().recordsProcessed)
    }

    @Test
    fun `skriver ingenting når mapping mangler`() {
        val original = TestData.utbetaling("missing")
        val topic = kafka.testTopic(Topics.utbetalinger)

        topic.produce(original.uid.toString(), original)

        topic.assertThat().isEmpty()
        assertEquals(listOf(original.uid.toString()), service.snapshot().missingMappingOldUids)
    }

    @Test
    fun `skriver ingenting for saker med UID-kollisjon`() {
        peis.messages(TestData.dp("Aa"), TestData.dp("BB"))
        service.loadUids()
        val original = TestData.utbetaling("Aa")
        val topic = kafka.testTopic(Topics.utbetalinger)

        topic.produce(original.uid.toString(), original)

        topic.assertThat().isEmpty()
        assertEquals(listOf(original.uid.toString()), service.snapshot().skippedOldUids)
    }
}
