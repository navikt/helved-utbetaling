package abetal

import abetal.aap.Aap
import abetal.aap.asBytes
import abetal.aap.meldekort
import models.*
import org.junit.jupiter.api.Test
import java.util.*
import kotlin.test.assertEquals

internal class SakSperreTest : ConsumerTestBase() {

    @Test
    fun `avviser ny utbetaling på sak med utbetaling under behandling`() {
        val sid = SakId("$nextInt")
        val tid1 = UUID.randomUUID().toString()
        val tid2 = UUID.randomUUID().toString()
        val uid1 = UtbetalingId(UUID.randomUUID())
        val uid2 = UtbetalingId(UUID.randomUUID())

        send(sid, tid1) { meldekort(uid1.id, 2.jun, 13.jun, 100u, 100u) }
        assertSendt(tid1, uid1)

        send(sid, tid2) {
            meldekort(uid1.id, 2.jun, 13.jun, 100u, 100u)
            meldekort(uid2.id, 16.jun, 27.jun, 100u, 100u)
        }

        TestRuntime.topics.status.assertThat()
            .hasTotal(1)
            .with(tid2) {
                assertEquals(Status.FEILET, it.status)
                assertEquals(409, it.error?.statusCode)
                assertEquals(DocumentedErrors.Async.Utbetaling.UTBETALING_UNDER_BEHANDLING.msg, it.error?.msg)
            }
        TestRuntime.topics.oppdrag.assertThat().isEmpty()
        TestRuntime.topics.pendingUtbetalinger.assertThat().isEmpty()
    }

    @Test
    fun `slipper gjennom ny utbetaling etter status OK`() {
        val sid = SakId("$nextInt")
        val tid1 = UUID.randomUUID().toString()
        val tid2 = UUID.randomUUID().toString()
        val uid1 = UtbetalingId(UUID.randomUUID())
        val uid2 = UtbetalingId(UUID.randomUUID())

        send(sid, tid1) { meldekort(uid1.id, 2.jun, 13.jun, 100u, 100u) }
        val oppdrag1 = assertSendt(tid1, uid1)
        kvitterOk(tid1, oppdrag1, listOf(uid1))
        TestRuntime.topics.utbetalinger.assertThat().has(uid1.toString())
        TestRuntime.topics.saker.produce(SakKey(sid, Fagsystem.AAP), setOf(uid1))

        send(sid, tid2) {
            meldekort(uid1.id, 2.jun, 13.jun, 100u, 100u)
            meldekort(uid2.id, 16.jun, 27.jun, 100u, 100u)
        }

        val oppdrag2 = assertSendt(tid2, uid2)
        assertEquals("ENDR", oppdrag2.oppdrag110.kodeEndring)
    }

    @Test
    fun `slipper gjennom ny utbetaling etter status FEILET`() {
        val sid = SakId("$nextInt")
        val tid1 = UUID.randomUUID().toString()
        val tid2 = UUID.randomUUID().toString()
        val uid1 = UtbetalingId(UUID.randomUUID())

        send(sid, tid1) { meldekort(uid1.id, 2.jun, 13.jun, 100u, 100u) }
        assertSendt(tid1, uid1)
        TestRuntime.topics.status.produce(tid1) { StatusReply(Status.FEILET, error = ApiError(400, "avvist av oppdrag")) }

        send(sid, tid2) { meldekort(uid1.id, 2.jun, 13.jun, 100u, 100u) }

        val oppdrag2 = assertSendt(tid2, uid1)
        assertEquals("NY", oppdrag2.oppdrag110.kodeEndring)
    }

    @Test
    fun `HOS_OPPDRAG etter OK sperrer ikke saken på nytt`() {
        val sid = SakId("$nextInt")
        val tid1 = UUID.randomUUID().toString()
        val tid2 = UUID.randomUUID().toString()
        val uid1 = UtbetalingId(UUID.randomUUID())
        val uid2 = UtbetalingId(UUID.randomUUID())

        send(sid, tid1) { meldekort(uid1.id, 2.jun, 13.jun, 100u, 100u) }
        val oppdrag1 = assertSendt(tid1, uid1)
        kvitterOk(tid1, oppdrag1, listOf(uid1))
        TestRuntime.topics.status.produce(tid1) { StatusReply(Status.HOS_OPPDRAG) }
        TestRuntime.topics.utbetalinger.assertThat().has(uid1.toString())
        TestRuntime.topics.saker.produce(SakKey(sid, Fagsystem.AAP), setOf(uid1))

        send(sid, tid2) {
            meldekort(uid1.id, 2.jun, 13.jun, 100u, 100u)
            meldekort(uid2.id, 16.jun, 27.jun, 100u, 100u)
        }

        assertSendt(tid2, uid2)
    }

    @Test
    fun `sperrer ikke andre saker`() {
        val tid1 = UUID.randomUUID().toString()
        val tid2 = UUID.randomUUID().toString()
        val uid1 = UtbetalingId(UUID.randomUUID())
        val uid2 = UtbetalingId(UUID.randomUUID())

        send(SakId("$nextInt"), tid1) { meldekort(uid1.id, 2.jun, 13.jun, 100u, 100u) }
        assertSendt(tid1, uid1)

        send(SakId("$nextInt"), tid2) { meldekort(uid2.id, 2.jun, 13.jun, 100u, 100u) }
        assertSendt(tid2, uid2)
    }

    @Test
    fun `ignorerer duplikat av utbetaling under behandling`() {
        val sid = SakId("$nextInt")
        val tid = UUID.randomUUID().toString()
        val uid = UtbetalingId(UUID.randomUUID())

        send(sid, tid) { meldekort(uid.id, 2.jun, 13.jun, 100u, 100u) }
        assertSendt(tid, uid)

        send(sid, tid) { meldekort(uid.id, 2.jun, 13.jun, 100u, 100u) }

        TestRuntime.topics.status.assertThat().isEmpty()
        TestRuntime.topics.oppdrag.assertThat().isEmpty()
        TestRuntime.topics.pendingUtbetalinger.assertThat().isEmpty()
    }

    @Test
    fun `sperrer ikke simulering`() {
        val sid = SakId("$nextInt")
        val tid1 = UUID.randomUUID().toString()
        val tid2 = UUID.randomUUID().toString()
        val uid1 = UtbetalingId(UUID.randomUUID())

        send(sid, tid1) { meldekort(uid1.id, 2.jun, 13.jun, 100u, 100u) }
        assertSendt(tid1, uid1)

        send(sid, tid2, dryrun = true) { meldekort(uid1.id, 2.jun, 13.jun, 200u, 200u) }

        TestRuntime.topics.simulering.assertThat().hasTotal(1)
        TestRuntime.topics.status.assertThat().isEmpty()
    }

    private fun send(
        sid: SakId,
        tid: String,
        dryrun: Boolean = false,
        meldekort: MutableList<AapUtbetalingsdag>.() -> Unit,
    ) {
        TestRuntime.topics.aap.produce(tid) {
            Aap.utbetaling(sid.id, dryrun = dryrun, utbetalinger = meldekort).asBytes()
        }
    }

    private fun assertSendt(tid: String, uid: UtbetalingId): no.trygdeetaten.skjema.oppdrag.Oppdrag {
        TestRuntime.topics.status.assertThat().has(tid).with(tid) { assertEquals(Status.MOTTATT, it.status) }
        TestRuntime.topics.pendingUtbetalinger.assertThat().has(uid.toString())
        return TestRuntime.topics.oppdrag.assertThat().has(tid).get(tid)
    }
}
