package speiderhytta.audit

import kotlinx.coroutines.withContext
import libs.jdbc.Dao
import libs.jdbc.concurrency.CoroutineDatasource
import libs.jdbc.concurrency.transaction
import java.sql.ResultSet
import java.time.Instant

fun interface TaskApprovalClient {
    suspend fun send(task: TaskReference)
}

class TaskApprovalService(
    private val client: TaskApprovalClient,
    private val jdbcCtx: CoroutineDatasource
) {
    // Kalles i samme transaksjon som task-snapshotet, slik at varselet ikke kan gå tapt mellom lagringene.
    suspend fun enqueue(task: TaskReference, labels: List<String>) {
        if ("fireøyne" in labels) {
            AuditTaskApproval.enqueue(task)
        }
    }

    suspend fun sendPending() {
        while (true) {
            if (!sendNext()) return
        }
    }

    private suspend fun sendNext(): Boolean = withContext(jdbcCtx) {
        transaction {
            val pending = AuditTaskApproval.lockPending() ?: return@transaction false
            // Raden forblir låst mens vi venter på svar fra Slack, slik at parallelle kjøringer ikke sender samme varsel.
            client.send(TaskReference(pending.taskRepository, pending.taskNumber))
            pending.markSent()
            true
        }
    }
}

data class AuditTaskApproval(
    val taskRepository: String,
    val taskNumber: Long,
    val sentAt: Instant?
) {
    companion object : Dao<AuditTaskApproval> {
        override val table = "audit_task_approval"

        override fun from(rs: ResultSet) = AuditTaskApproval(
            rs.getString("task_repository"),
            rs.getLong("task_number"),
            rs.getTimestamp("sent_at")?.toInstant()
        )

        suspend fun enqueue(task: TaskReference) = update(
            "INSERT INTO $table (task_repository, task_number) VALUES (?, ?) ON CONFLICT DO NOTHING"
        ) { stmt ->
            stmt.setString(1, task.repository)
            stmt.setLong(2, task.number)
        }

        suspend fun lockPending(): AuditTaskApproval? = query(
            "SELECT * FROM $table WHERE sent_at IS NULL ORDER BY queued_at, task_repository, task_number LIMIT 1 FOR UPDATE SKIP LOCKED"
        ).singleOrNull()
    }

    suspend fun markSent() = update(
        "UPDATE $table SET sent_at = NOW() WHERE task_repository = ? AND task_number = ?"
    ) { stmt ->
        stmt.setString(1, taskRepository)
        stmt.setLong(2, taskNumber)
    }
}
