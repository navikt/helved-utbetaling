package migrer

import models.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.*

class ServiceTest {
    private val peis = PeisFake()
    private val service = Service(PeisClient(peis.config))

    @AfterEach
    fun close() = peis.close()

    @Test
    fun `laster unike mappinger fra gjentatte meldinger og dager`() {
        val dp = TestData.dp(dager = listOf(TestData.dag(), TestData.dag()))
        peis.messages(dp, dp)

        service.loadUids()

        val old = oldDpUId(dp.sakId, TestData.MELDEPERIODE, StønadTypeDagpenger.DAGPENGER)
        assertEquals(listOf(old.toString()), service.snapshot().eligibleOldUids)
        assertEquals(0, service.snapshot().conflictingOldUids)
        assertEquals(0, service.snapshot().recordsProcessed)
        assertEquals(
            newDpUId(dp.sakId, TestData.MELDEPERIODE, StønadTypeDagpenger.DAGPENGER),
            service.getNewUId(TestData.utbetaling(dp.sakId))
        )
        assertEquals(listOf(old.toString()), service.snapshot().preparedOldUids)
        assertEquals(emptyList(), service.snapshot().remainingOldUids)
    }

    @Test
    fun `skiller dagpenger og ferietillegg og ignorerer nullbeløp`() {
        peis.messages(TestData.dp(dager = listOf(
            TestData.dag(),
            TestData.dag(type = Utbetalingstype.DagpengerFerietillegg),
            TestData.dag(meldeperiode = "ubetalt", beløp = 0u)
        )))

        service.loadUids()

        val dagpenger = TestData.utbetaling()
        val ferie = TestData.utbetaling(dag = TestData.dag(type = Utbetalingstype.DagpengerFerietillegg))
        val newDagpenger = service.getNewUId(dagpenger)
        val newFerie = service.getNewUId(ferie)
        assertEquals(2, service.snapshot().eligibleOldUids.size)
        assertEquals(newDpUId("123", TestData.MELDEPERIODE, StønadTypeDagpenger.DAGPENGER), newDagpenger)
        assertEquals(newDpUId("123", TestData.MELDEPERIODE, StønadTypeDagpenger.DAGPENGERFERIE), newFerie)
        assertNotEquals(newDagpenger, newFerie)
    }

    @Test
    fun `blokkerer hele saken på begge sider av en gammel UID-kollisjon`() {
        // Aa and BB have identical Java String hashes, also when surrounded by identical text.
        val first = TestData.utbetaling("Aa")
        val second = TestData.utbetaling("BB")
        assertEquals(first.uid, second.uid)
        assertNotEquals(
            newDpUId("Aa", TestData.MELDEPERIODE, StønadTypeDagpenger.DAGPENGER),
            newDpUId("BB", TestData.MELDEPERIODE, StønadTypeDagpenger.DAGPENGER)
        )
        val anotherPeriod = TestData.dag(meldeperiode = "2025-08-15/2025-08-28")
        peis.messages(
            TestData.dp("Aa", listOf(TestData.dag(), anotherPeriod)),
            TestData.dp("BB"),
            TestData.dp("unaffected")
        )

        service.loadUids()

        assertEquals(1, service.snapshot().conflictingOldUids)
        assertEquals(2, service.snapshot().blockedSaker)
        assertEquals(1, service.snapshot().eligibleOldUids.size)
        assertNull(service.getNewUId(first))
        assertNull(service.getNewUId(second))
        assertNull(service.getNewUId(TestData.utbetaling("Aa", anotherPeriod)))
        assertNotNull(service.getNewUId(TestData.utbetaling("unaffected")))
        assertEquals(2, service.snapshot().skippedOldUids.size)
    }

    @Test
    fun `registrerer manglende mapping en gang per UID uten å markere den som klargjort`() {
        service.loadUids()
        val missing = TestData.utbetaling()

        repeat(2) { assertNull(service.getNewUId(missing)) }

        val summary = service.snapshot()
        assertEquals(2, summary.recordsProcessed)
        assertEquals(listOf(missing.uid.toString()), summary.missingMappingOldUids)
        assertEquals(listOf(missing.uid.toString()), summary.encounteredOldUids)
        assertEquals(emptyList(), summary.preparedOldUids)
    }

    @Test
    fun `beholder mappinger som ikke er møtt i oppsummeringen`() {
        peis.messages(TestData.dp("123"), TestData.dp("456"))
        service.loadUids()

        service.getNewUId(TestData.utbetaling("123"))

        assertEquals(listOf(TestData.utbetaling("456").uid.toString()), service.snapshot().remainingOldUids)
    }
}
