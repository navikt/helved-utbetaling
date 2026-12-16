package speiderhytta.audit

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import libs.jdbc.concurrency.transaction
import org.http4k.core.Response
import org.http4k.core.Status
import speiderhytta.SlackConfig
import speiderhytta.TestRuntime
import java.net.URI
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TaskApprovalServiceTest {
    @AfterTest fun reset() = TestRuntime.reset()

    @Test
    fun `prøver Slack-feil på nytt fra varig kø uten ny commit`() = runTest(TestRuntime.context) {
        val task = TaskReference("navikt/team-helved", 42)
        transaction { AuditTaskApproval.enqueue(task) }
        var response = Response(Status.SERVICE_UNAVAILABLE)
        var requests = 0
        val slack = SlackApprovalClient(SlackConfig(URI("http://localhost/slack").toURL())) {
            requests++
            response
        }
        val failed = TaskApprovalService(slack, TestRuntime.context)

        assertFailsWith<IllegalStateException> { failed.sendPending() }
        assertNull(transaction { AuditTaskApproval.query("SELECT * FROM audit_task_approval") }.single().sentAt)
        response = Response(Status.OK).body("ok")
        val restarted = TaskApprovalService(slack, TestRuntime.context)
        restarted.sendPending()
        restarted.sendPending()

        assertEquals(2, requests)
        assertNotNull(transaction { AuditTaskApproval.query("SELECT * FROM audit_task_approval") }.single().sentAt)
    }

    @Test
    fun `avbrutt utsending lar tasken stå usendt i køen`() = runTest(TestRuntime.context) {
        val task = TaskReference("navikt/team-helved", 42)
        transaction { AuditTaskApproval.enqueue(task) }
        val approvals = TaskApprovalService(TaskApprovalClient { throw CancellationException("Shutdown") }, TestRuntime.context)

        assertFailsWith<CancellationException> { approvals.sendPending() }

        assertNull(transaction { AuditTaskApproval.query("SELECT * FROM audit_task_approval") }.single().sentAt)
    }

    @Test
    fun `parallelle tjenester sender ikke samme task`() = runTest(TestRuntime.context) {
        val task = TaskReference("navikt/team-helved", 42)
        transaction { AuditTaskApproval.enqueue(task) }
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val sent = mutableListOf<TaskReference>()
        val first = TaskApprovalService(TaskApprovalClient {
            sent.add(it)
            started.complete(Unit)
            release.await()
        }, TestRuntime.context)
        val second = TaskApprovalService(TaskApprovalClient { sent.add(it) }, TestRuntime.context)

        val job = launch { first.sendPending() }
        started.await()
        second.sendPending()
        assertEquals(listOf(task), sent)
        assertNull(transaction { AuditTaskApproval.query("SELECT * FROM audit_task_approval") }.single().sentAt)
        release.complete(Unit)
        job.join()

        assertEquals(listOf(task), sent)
        assertNotNull(transaction { AuditTaskApproval.query("SELECT * FROM audit_task_approval") }.single().sentAt)
    }

    @Test
    fun `samme tasknummer i ulike repos får hvert sitt varsel`() = runTest(TestRuntime.context) {
        val task = TaskReference("navikt/team-helved", 42)
        val other = TaskReference("navikt/other", 42)
        transaction { AuditTaskApproval.enqueue(task); AuditTaskApproval.enqueue(other) }
        val sent = mutableListOf<TaskReference>()

        TaskApprovalService(TaskApprovalClient { sent.add(it) }, TestRuntime.context).sendPending()

        assertEquals(setOf(task, other), sent.toSet())
        assertEquals(2, sent.size)
    }
}
