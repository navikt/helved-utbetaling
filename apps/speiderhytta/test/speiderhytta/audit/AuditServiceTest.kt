package speiderhytta.audit

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.encodeToJsonElement
import libs.jdbc.concurrency.transaction
import org.http4k.core.Status
import speiderhytta.CodeRepoConfig
import speiderhytta.TestRuntime
import speiderhytta.github.CommitAuthor
import speiderhytta.github.CommitDetail
import speiderhytta.github.CommitVerification
import speiderhytta.github.CapturedCommit
import speiderhytta.github.CapturedWorkflowRun
import speiderhytta.github.CapturedWorkflowJobs
import speiderhytta.github.CapturedControl
import speiderhytta.github.FetchStatus
import speiderhytta.github.GithubCommit
import speiderhytta.github.GithubHttpException
import speiderhytta.github.GithubUser
import speiderhytta.github.GithubTask
import speiderhytta.github.GithubLabel
import speiderhytta.github.WorkflowJob
import speiderhytta.github.WorkflowJobsPage
import speiderhytta.github.WorkflowRun
import speiderhytta.github.WorkflowRunsPage
import speiderhytta.github.WorkflowSource
import speiderhytta.github.WorkflowStep
import java.time.Instant
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AuditServiceTest {
    @AfterTest fun reset() = TestRuntime.reset()

    @Test
    fun `sender approval en gang per task på tvers av commits og omstart`() = runTest(TestRuntime.context) {
        val fetcher = FakeAuditFetcher(Instant.now()).apply {
            taskValue = GithubTask(42, "Task", "open", listOf(GithubLabel("fireøyne")))
        }
        val sent = mutableListOf<TaskReference>()
        val approvals = TaskApprovalService(TaskApprovalClient { sent.add(it) }, TestRuntime.context)
        val service = AuditService(
            fetcher, emptyList(), TestRuntime.context, "navikt/team-helved", taskApprovals = approvals
        )

        service.ingestCommits("navikt/helved-utbetaling", Instant.EPOCH)
        approvals.sendPending()
        fetcher.sha = "next-approval-commit"
        service.ingestCommits("navikt/helved-utbetaling", Instant.EPOCH)
        TaskApprovalService(TaskApprovalClient { sent.add(it) }, TestRuntime.context).sendPending()

        assertEquals(listOf(TaskReference("navikt/team-helved", 42)), sent)
        assertNotNull(transaction { AuditTaskApproval.query("SELECT * FROM audit_task_approval") }.single().sentAt)
    }

    @Test
    fun `sender ikke approval uten label men oppdager label på neste commit`() = runTest(TestRuntime.context) {
        val fetcher = FakeAuditFetcher(Instant.now())
        val sent = mutableListOf<TaskReference>()
        val approvals = TaskApprovalService(TaskApprovalClient { sent.add(it) }, TestRuntime.context)
        val service = AuditService(
            fetcher, emptyList(), TestRuntime.context, "navikt/team-helved", taskApprovals = approvals
        )

        service.ingestCommits("navikt/helved-utbetaling", Instant.EPOCH)
        approvals.sendPending()
        assertTrue(sent.isEmpty())
        fetcher.taskValue = GithubTask(42, "Task", "open", listOf(GithubLabel("fireøyne")))
        fetcher.sha = "labelled-commit"
        service.ingestCommits("navikt/helved-utbetaling", Instant.EPOCH)
        approvals.sendPending()

        assertEquals(1, sent.size)
    }

    @Test
    fun `køer approval når task oppdages via workflow`() = runTest(TestRuntime.context) {
        val fetcher = FakeAuditFetcher(Instant.now()).apply {
            taskValue = GithubTask(42, "Task", "open", listOf(GithubLabel("fireøyne")))
        }
        val sent = mutableListOf<TaskReference>()
        val approvals = TaskApprovalService(TaskApprovalClient { sent.add(it) }, TestRuntime.context)
        val service = AuditService(
            fetcher, emptyList(), TestRuntime.context, "navikt/team-helved", taskApprovals = approvals
        )

        service.ingestWorkflow("navikt/helved-utbetaling", "utsjekk", "utsjekk.yml", Instant.EPOCH)
        approvals.sendPending()
        service.ingestCommits("navikt/helved-utbetaling", Instant.EPOCH)
        approvals.sendPending()

        assertEquals(listOf(TaskReference("navikt/team-helved", 42)), sent)
    }

    @Test
    fun `snapshot og approval-kø rulles tilbake sammen ved lagringsfeil`() = runTest(TestRuntime.context) {
        val fetcher = FakeAuditFetcher(Instant.now()).apply {
            taskValue = GithubTask(42, "Task", "open", listOf(GithubLabel("fireøyne")))
        }
        val sent = mutableListOf<TaskReference>()
        val approvals = TaskApprovalService(TaskApprovalClient { sent.add(it) }, TestRuntime.context)
        val service = AuditService(
            fetcher, emptyList(), TestRuntime.context, "navikt/team-helved", taskApprovals = approvals
        )
        transaction {
            AuditTaskApproval.update("ALTER TABLE audit_task_approval ADD CONSTRAINT fail_enqueue CHECK (task_number <> 42)") {}
        }
        try {
            assertFailsWith<java.sql.SQLException> {
                service.ingestCommits("navikt/helved-utbetaling", Instant.EPOCH)
            }
            assertTrue(transaction { AuditTaskSnapshot.query("SELECT * FROM audit_task_snapshot") }.isEmpty())
            assertTrue(transaction { AuditTaskApproval.query("SELECT * FROM audit_task_approval") }.isEmpty())
        } finally {
            transaction { AuditTaskApproval.update("ALTER TABLE audit_task_approval DROP CONSTRAINT fail_enqueue") {} }
        }

        service.ingestCommits("navikt/helved-utbetaling", Instant.EPOCH)
        approvals.sendPending()
        assertEquals(listOf(TaskReference("navikt/team-helved", 42)), sent)
    }

    @Test
    fun `V4 setter bare manglende task-numre til BAU og oppretter body-kolonnen`() {
        TestRuntime.jdbc.connection.use { connection ->
            connection.autoCommit = false
            try {
                connection.createStatement().use { statement ->
                    statement.execute("CREATE SCHEMA task_migration_test")
                    statement.execute("SET LOCAL search_path TO task_migration_test")
                    statement.execute(
                        "CREATE TABLE audit_commit (id BIGINT PRIMARY KEY, task_repository TEXT, task_number BIGINT)"
                    )
                    statement.execute(
                        """
                        INSERT INTO audit_commit VALUES
                            (1, NULL, NULL),
                            (2, 'navikt/team-helved', 42),
                            (3, 'navikt/other', NULL)
                        """.trimIndent()
                    )
                    statement.execute(File("migrations/V4__audit_task_snapshot.sql").readText())
                    statement.executeQuery("SELECT * FROM audit_commit ORDER BY id").use { rows ->
                        listOf(511L, 42L, 511L).forEach { number ->
                            assertTrue(rows.next())
                            assertEquals("navikt/team-helved", rows.getString("task_repository"))
                            assertEquals(number, rows.getLong("task_number"))
                        }
                        assertEquals(false, rows.next())
                    }
                    statement.execute(
                        """
                        INSERT INTO audit_task_snapshot
                            (commit_id, task_repository, task_number, fetch_status, title, state, labels, captured_at, body)
                        VALUES (1, 'navikt/team-helved', 511, 'PRESENT', 'BAU', 'open', '[]', NOW(), 'Formålet')
                        """.trimIndent()
                    )
                    statement.executeQuery("SELECT body FROM audit_task_snapshot").use { rows ->
                        assertTrue(rows.next())
                        assertEquals("Formålet", rows.getString("body"))
                    }
                }
            } finally {
                connection.rollback()
            }
        }
    }

    @Test
    fun `bevarer task-snapshot per commit og henter ikke på nytt ved overlapp`() = runTest(TestRuntime.context) {
        val fetchedAt = Instant.parse("2026-11-18T12:00:00Z")
        val fetcher = FakeAuditFetcher(fetchedAt)
        var observedAt = fetchedAt
        val service = AuditService(fetcher, emptyList(), TestRuntime.context, "navikt/team-helved", now = { observedAt })

        service.ingestCommits("navikt/helved-utbetaling", Instant.EPOCH)
        fetcher.taskValue = GithubTask(42, "Ny tittel", "closed", listOf(GithubLabel("ferdig")))
        observedAt = fetchedAt.plusSeconds(60)
        service.ingestCommits("navikt/helved-utbetaling", Instant.EPOCH)
        assertEquals(1, fetcher.taskCalls)

        fetcher.sha = "next-commit"
        service.ingestCommits("navikt/helved-utbetaling", Instant.EPOCH)

        val snapshots = transaction { AuditTaskSnapshot.query("SELECT * FROM audit_task_snapshot ORDER BY captured_at") }
        assertEquals(listOf("Task", "Ny tittel"), snapshots.map { it.title })
        assertEquals(listOf("Opprinnelig formål", null), snapshots.map { it.body })
        assertEquals(listOf("open", "closed"), snapshots.map { it.state })
        assertEquals(listOf(listOf("backend"), listOf("ferdig")), snapshots.map { it.labels })
        assertEquals(listOf(fetchedAt, observedAt), snapshots.map { it.capturedAt })
        assertEquals(2, fetcher.taskCalls)
    }

    @Test
    fun `prøver task-henting på nytt etter feil men bevarer not found`() = runTest(TestRuntime.context) {
        val now = Instant.parse("2026-11-18T12:00:00Z")
        val fetcher = FakeAuditFetcher(now).apply { failTask = true }
        val comments = TaskCommentClientFake()
        val service = AuditService(
            fetcher, emptyList(), TestRuntime.context, "navikt/team-helved",
            TaskCommentProjector(comments, TestRuntime.context)
        )

        assertFailsWith<IllegalStateException> { service.ingestCommits("navikt/helved-utbetaling", Instant.EPOCH) }
        assertEquals(emptyList(), transaction { AuditTaskSnapshot.query("SELECT * FROM audit_task_snapshot") })
        fetcher.failTask = false
        fetcher.taskValue = null
        service.ingestCommits("navikt/helved-utbetaling", Instant.EPOCH)
        service.ingestCommits("navikt/helved-utbetaling", Instant.EPOCH)

        val snapshot = transaction { AuditTaskSnapshot.query("SELECT * FROM audit_task_snapshot") }.single()
        assertEquals("NOT_FOUND", snapshot.fetchStatus)
        assertEquals(null, snapshot.title)
        assertEquals(null, snapshot.body)
        assertEquals(2, fetcher.taskCalls)
        assertEquals(emptyList(), comments.created)
    }

    @Test
    fun `lagrer task-snapshot når commit oppdages via workflow`() = runTest(TestRuntime.context) {
        val now = Instant.parse("2026-11-18T12:00:00Z")
        val fetcher = FakeAuditFetcher(now)
        val service = AuditService(fetcher, emptyList(), TestRuntime.context, "navikt/team-helved")

        service.ingestWorkflow("navikt/helved-utbetaling", "utsjekk", "utsjekk.yml", Instant.EPOCH)

        val snapshot = transaction { AuditTaskSnapshot.query("SELECT * FROM audit_task_snapshot") }.single()
        assertEquals(42L, snapshot.taskNumber)
        assertEquals("Task", snapshot.title)
        assertEquals(1, fetcher.taskCalls)
    }

    @Test
    fun `lagrer commit med task-kobling og komplett workflow-run`() = runTest(TestRuntime.context) {
        val now = Instant.parse("2026-09-21T12:00:00Z")
        val service = AuditService(
            fetcher = FakeAuditFetcher(now),
            codeRepos = listOf(CodeRepoConfig("navikt/helved-utbetaling", mapOf("utsjekk" to "utsjekk.yml"))),
            jdbcCtx = TestRuntime.context,
            taskRepository = "navikt/team-helved",
        )

        assertEquals(now.plusSeconds(1), service.ingestCommits("navikt/helved-utbetaling", now.minusSeconds(3600)))
        service.ingestWorkflow("navikt/helved-utbetaling", "utsjekk", "utsjekk.yml", now.minusSeconds(3600))

        val commit = transaction { AuditCommit.find("navikt/helved-utbetaling", "abc123") }
        assertNotNull(commit)
        assertEquals("navikt/team-helved", commit.taskRepository)
        assertEquals(42L, commit.taskNumber)
        assertEquals(true, commit.signatureVerified)
        assertEquals("bot", commit.committerLogin)
        assertEquals(now.plusSeconds(1), commit.committedAt)
        val snapshot = transaction { AuditTaskSnapshot.forCommit(assertNotNull(commit.id)) }
        assertEquals("Task", assertNotNull(snapshot).title)

        val run = transaction { AuditWorkflowExecution.find("navikt/helved-utbetaling", 99) }
        assertNotNull(run)
        assertEquals(2, run.runAttempt)
        assertEquals("dev", run.actorLogin)
        val jobs = transaction { AuditWorkflowJob.query("SELECT * FROM audit_workflow_job") }
        assertEquals(listOf("deploy-prod", "test"), jobs.map { it.name }.sorted())
        val steps = transaction { AuditWorkflowStep.query("SELECT * FROM audit_workflow_step") }
        assertEquals(listOf("deploy", "gradle test"), steps.map { it.name }.sorted())
        val definitions = transaction { AuditWorkflowSource.query("SELECT * FROM audit_workflow_source") }
        assertEquals(2, definitions.size)
        assertEquals(setOf("name: utsjekk"), definitions.map { it.content }.toSet())
        val linkedCommits = transaction { AuditWorkflowExecutionCommit.forExecution(run.id!!) }
        assertEquals(1, linkedCommits.size)
        assertEquals(listOf(snapshot), transaction { report("navikt/helved-utbetaling", 99) }?.tasks)
    }

    @Test
    fun `lagrer bare kontrollendringer`() = runTest(TestRuntime.context) {
        val now = Instant.parse("2026-09-21T12:00:00Z")
        val fetcher = FakeAuditFetcher(now)
        val service = AuditService(
            fetcher = fetcher,
            codeRepos = listOf(
                CodeRepoConfig("navikt/helved-utbetaling", emptyMap()),
                CodeRepoConfig("navikt/helved-utbetaling", emptyMap()),
            ),
            jdbcCtx = TestRuntime.context,
            taskRepository = "navikt/team-helved",
        )

        service.snapshotControls()
        fetcher.protection = JsonObject(
            linkedMapOf(
                "required_reviews" to JsonPrimitive(1),
                "enforce_admins" to JsonPrimitive(true),
            ),
        )
        service.snapshotControls()
        fetcher.protection = JsonObject(
            linkedMapOf(
                "enforce_admins" to JsonPrimitive(true),
                "required_reviews" to JsonPrimitive(1),
            ),
        )
        service.snapshotControls()
        fetcher.protectionStatus = FetchStatus.FORBIDDEN
        service.snapshotControls()

        val rows = transaction {
            AuditControlSnapshot.query(
                "SELECT * FROM audit_control_snapshot WHERE control_type = 'branch_protection' ORDER BY captured_at",
            )
        }
        assertEquals(3, rows.size)
        assertTrue(rows.first().payloadSha256 != rows.last().payloadSha256)
        assertEquals(FetchStatus.FORBIDDEN, rows.last().fetchStatus)
        assertEquals(4, fetcher.branchProtectionCalls)
        assertEquals(4, fetcher.rulesetCalls)
    }

    @Test
    fun `kobler commit-range mellom etterfølgende prod-deployer`() = runTest(TestRuntime.context) {
        val fetcher = DeploymentRangeAuditFetcher()
        val service = AuditService(
            fetcher = fetcher,
            codeRepos = listOf(CodeRepoConfig("navikt/helved-utbetaling", mapOf("utsjekk" to "utsjekk.yml"))),
            jdbcCtx = TestRuntime.context,
            taskRepository = "navikt/team-helved",
        )

        service.ingestWorkflow("navikt/helved-utbetaling", "utsjekk", "utsjekk.yml", Instant.EPOCH)
        fetcher.currentRun = 2
        service.ingestWorkflow("navikt/helved-utbetaling", "utsjekk", "utsjekk.yml", Instant.EPOCH)

        val first = transaction { AuditWorkflowExecution.find("navikt/helved-utbetaling", 1) }
        val second = transaction { AuditWorkflowExecution.find("navikt/helved-utbetaling", 2) }
        assertNotNull(first)
        assertNotNull(second)
        assertEquals(listOf("aaa"), transaction { AuditWorkflowExecutionCommit.commitsForExecution(first.id!!) }.map { it.sha })
        assertEquals(listOf("bbb", "ccc"), transaction { AuditWorkflowExecutionCommit.commitsForExecution(second.id!!) }.map { it.sha })
        assertEquals(listOf("aaa" to "ccc"), fetcher.comparisons)
        val snapshots = transaction { AuditTaskSnapshot.query("SELECT * FROM audit_task_snapshot") }
        assertEquals(3, snapshots.size)
        assertTrue(snapshots.all { it.taskRepository == "navikt/team-helved" && it.taskNumber == 511L })
    }

    @Test
    fun `historikkbrudd lagrer head og bruker den som neste deploy-baseline`() = runTest(TestRuntime.context) {
        val fetcher = DeploymentRangeAuditFetcher()
        val service = AuditService(
            fetcher = fetcher,
            codeRepos = emptyList(),
            jdbcCtx = TestRuntime.context,
            taskRepository = "navikt/team-helved",
        )
        service.ingestWorkflow("navikt/helved-utbetaling", "utsjekk", "utsjekk.yml", Instant.EPOCH)
        fetcher.currentRun = 2
        fetcher.comparisonStatus = Status.NOT_FOUND

        service.ingestWorkflow("navikt/helved-utbetaling", "utsjekk", "utsjekk.yml", Instant.EPOCH)

        val second = assertNotNull(transaction { AuditWorkflowExecution.find("navikt/helved-utbetaling", 2) })
        assertEquals(listOf("ccc"), transaction { AuditWorkflowExecutionCommit.commitsForExecution(assertNotNull(second.id)) }.map { it.sha })
        val first = assertNotNull(transaction { AuditWorkflowExecution.find("navikt/helved-utbetaling", 1) })
        assertEquals("aaa", first.headSha)

        fetcher.currentRun = 3
        fetcher.comparisonStatus = null
        service.ingestWorkflow("navikt/helved-utbetaling", "utsjekk", "utsjekk.yml", Instant.EPOCH)

        assertEquals(listOf("aaa" to "ccc", "ccc" to "ddd"), fetcher.comparisons)
    }

    @Test
    fun `andre sammenligningsfeil og utilgjengelig head stopper auditlagring`() = runTest(TestRuntime.context) {
        val fetcher = DeploymentRangeAuditFetcher()
        val service = AuditService(
            fetcher = fetcher,
            codeRepos = emptyList(),
            jdbcCtx = TestRuntime.context,
            taskRepository = "navikt/team-helved",
        )
        service.ingestWorkflow("navikt/helved-utbetaling", "utsjekk", "utsjekk.yml", Instant.EPOCH)
        fetcher.currentRun = 2

        listOf(Status.FORBIDDEN, Status.INTERNAL_SERVER_ERROR, Status.NOT_FOUND).forEach { status ->
            fetcher.comparisonStatus = status
            fetcher.commitStatus = Status.NOT_FOUND

            val error = assertFailsWith<GithubHttpException> {
                service.ingestWorkflow("navikt/helved-utbetaling", "utsjekk", "utsjekk.yml", Instant.EPOCH)
            }

            assertEquals(status, error.status)
            assertEquals(null, transaction { AuditWorkflowExecution.find("navikt/helved-utbetaling", 2) })
        }
    }

    @Test
    fun `kobler ikke commits når prod-deploy feiler`() = runTest(TestRuntime.context) {
        val now = Instant.parse("2026-09-21T12:00:00Z")
        val fetcher = FakeAuditFetcher(now).apply { deployConclusion = "failure" }
        val service = AuditService(
            fetcher = fetcher,
            codeRepos = listOf(CodeRepoConfig("navikt/helved-utbetaling", mapOf("utsjekk" to "utsjekk.yml"))),
            jdbcCtx = TestRuntime.context,
            taskRepository = "navikt/team-helved",
        )

        service.ingestWorkflow("navikt/helved-utbetaling", "utsjekk", "utsjekk.yml", now.minusSeconds(3600))

        val run = transaction { AuditWorkflowExecution.find("navikt/helved-utbetaling", 99, 2) }
        assertNotNull(run)
        assertEquals(emptyList(), transaction { AuditWorkflowExecutionCommit.forExecution(run.id!!) })
    }

    @Test
    fun `holder workflow-cursor ved uferdig run til den er fullført`() = runTest(TestRuntime.context) {
        val createdAt = Instant.parse("2026-09-21T12:00:00Z")
        val fetcher = LongRunningWorkflowFetcher(createdAt)
        val service = AuditService(
            fetcher = fetcher,
            codeRepos = listOf(CodeRepoConfig("navikt/helved-utbetaling", mapOf("utsjekk" to "utsjekk.yml"))),
            jdbcCtx = TestRuntime.context,
            taskRepository = "navikt/team-helved",
            now = { createdAt.plusSeconds(7200) },
        )

        val cursor = service.ingestWorkflow(
            "navikt/helved-utbetaling",
            "utsjekk",
            "utsjekk.yml",
            createdAt.minusSeconds(3600),
        )
        assertEquals(createdAt, cursor)
        assertEquals(null, transaction { AuditWorkflowExecution.find("navikt/helved-utbetaling", 77) })

        fetcher.completed = true
        val nextCursor = service.ingestWorkflow(
            "navikt/helved-utbetaling",
            "utsjekk",
            "utsjekk.yml",
            cursor.minusSeconds(600),
        )

        assertEquals(createdAt.plusSeconds(7200), nextCursor)
        assertNotNull(transaction { AuditWorkflowExecution.find("navikt/helved-utbetaling", 77) })
        assertEquals(listOf(createdAt.minusSeconds(3600), createdAt.minusSeconds(600)), fetcher.requestedSince)
    }

    @Test
    fun `samme ingest er idempotent for hele auditkjeden`() = runTest(TestRuntime.context) {
        val now = Instant.parse("2026-09-21T12:00:00Z")
        val service = AuditService(
            fetcher = FakeAuditFetcher(now),
            codeRepos = listOf(CodeRepoConfig("navikt/helved-utbetaling", mapOf("utsjekk" to "utsjekk.yml"))),
            jdbcCtx = TestRuntime.context,
            taskRepository = "navikt/team-helved",
        )

        service.ingestCommits("navikt/helved-utbetaling", now.minusSeconds(3600))
        service.ingestWorkflow("navikt/helved-utbetaling", "utsjekk", "utsjekk.yml", now.minusSeconds(3600))
        service.ingestCommits("navikt/helved-utbetaling", now.minusSeconds(3600))
        service.ingestWorkflow("navikt/helved-utbetaling", "utsjekk", "utsjekk.yml", now.minusSeconds(3600))

        assertEquals(1, transaction { AuditCommit.query("SELECT * FROM audit_commit") }.size)
        assertEquals(2, transaction { AuditWorkflowExecution.query("SELECT * FROM audit_workflow_execution") }.size)
        assertEquals(2, transaction { AuditWorkflowSource.query("SELECT * FROM audit_workflow_source") }.size)
        assertEquals(2, transaction { AuditWorkflowJob.query("SELECT * FROM audit_workflow_job") }.size)
        assertEquals(2, transaction { AuditWorkflowStep.query("SELECT * FROM audit_workflow_step") }.size)
        assertEquals(1, transaction { AuditWorkflowExecutionCommit.query("SELECT * FROM audit_workflow_execution_commit") }.size)
    }

    @Test
    fun `populerer hele auditkjeden fra reelle GitHub-responser`() = runTest(TestRuntime.context) {
        val service = AuditService(
            fetcher = RealPayloadAuditFetcher(),
            codeRepos = listOf(CodeRepoConfig("navikt/helved-utbetaling", mapOf("abetal" to "abetal.yml"))),
            jdbcCtx = TestRuntime.context,
            taskRepository = "navikt/team-helved",
        )

        val since = Instant.parse("2026-09-01T00:00:00Z")
        service.ingestCommits("navikt/helved-utbetaling", since)
        service.ingestWorkflow("navikt/helved-utbetaling", "abetal", "abetal.yml", since)
        service.snapshotControls()

        val commits = transaction { AuditCommit.query("SELECT * FROM audit_commit ORDER BY committed_at") }
        assertEquals(3, commits.size)
        assertEquals(setOf(511L, 636L), commits.mapNotNull { it.taskNumber }.toSet())
        assertEquals("developer-two", commits.single { it.sha.startsWith("0fae") }.committerLogin)

        val attempts = transaction { AuditWorkflowExecution.attempts("navikt/helved-utbetaling", 34967033382) }
        assertEquals(1, attempts.size)
        val attempt = attempts.single()
        assertEquals(".github/workflows/abetal.yml", attempt.workflowPath)
        assertEquals("developer-two", attempt.actorLogin)

        val attemptId = assertNotNull(attempt.id)
        val definition = transaction { AuditWorkflowSource.find(attemptId) }
        assertNotNull(definition)
        assertEquals("name: abetal\njobs:\n  test:\n  deploy-prod:", definition.content)

        val jobs = transaction { AuditWorkflowJob.forExecution(attemptId) }
        assertEquals(setOf("package", "test", "deploy-dev", "deploy-prod"), jobs.map { it.name }.toSet())
        val steps = transaction {
            jobs.flatMap { job -> AuditWorkflowStep.forJob(assertNotNull(job.id)) }
        }
        assertEquals(5, steps.size)
        assertEquals(1, steps.count { it.conclusion == "skipped" })

        val deployedCommits = transaction { AuditWorkflowExecutionCommit.commitsForExecution(attemptId) }
        assertEquals(listOf("0fae4100f8aa7f3242fdfc58680d76cbc9ef9657"), deployedCommits.map { it.sha })

        val controls = transaction {
            AuditControlSnapshot.at("navikt/helved-utbetaling", "main", Instant.now().plusSeconds(1))
        }
        assertEquals(setOf("branch_protection", "repository_rulesets"), controls.map { it.controlType }.toSet())
        assertEquals(FetchStatus.FORBIDDEN, controls.single { it.controlType == "branch_protection" }.fetchStatus)
        assertEquals(FetchStatus.PRESENT, controls.single { it.controlType == "repository_rulesets" }.fetchStatus)
    }

    @Test
    fun `oppdaterer en administrert task-kommentar fra commits lagret av audit`() = runTest(TestRuntime.context) {
        val now = Instant.parse("2026-09-21T12:00:00Z")
        val commentClient = TaskCommentClientFake()
        val service = AuditService(
            fetcher = FakeAuditFetcher(now),
            codeRepos = listOf(CodeRepoConfig("navikt/helved-utbetaling", emptyMap())),
            jdbcCtx = TestRuntime.context,
            taskRepository = "navikt/team-helved",
            taskComments = TaskCommentProjector(commentClient, TestRuntime.context),
        )

        service.ingestCommits("navikt/helved-utbetaling", now.minusSeconds(3600))
        service.ingestCommits("navikt/helved-utbetaling", now.minusSeconds(3600))

        assertEquals(1, commentClient.created.size)
        assertEquals(0, commentClient.updated.size)
        assertTrue(commentClient.created.single().body.orEmpty().contains("abc123"))
        assertTrue(commentClient.created.single().body.orEmpty().startsWith(TaskCommentProjector.MARKER))
    }
}

private class RealPayloadAuditFetcher : AuditFetcher {
    override suspend fun task(repo: String, number: Long) = GithubTask(number, "Task", "open")
    private val json = libs.kotlinx.KotlinxJson
    private val commits = json.decodeFromString<List<GithubCommit>>(GithubPayloads.commitsResponse)
        .map { CapturedCommit(it, json.encodeToJsonElement(it)) }
    private val run = json.decodeFromString<WorkflowRunsPage>(GithubPayloads.workflowResponse)
        .workflowRuns.single()
    private val jobs = json.decodeFromString<WorkflowJobsPage>(GithubPayloads.jobsResponse)
    private val rulesets = json.parseToJsonElement(GithubPayloads.rulesetsResponse)

    override suspend fun commits(repo: String, since: Instant) = commits
    override suspend fun commit(repo: String, sha: String) = commits.single { it.value.sha == sha }
    override suspend fun runs(repo: String, workflowFile: String, since: Instant) =
        listOf(CapturedWorkflowRun(run, json.encodeToJsonElement(run)))
    override suspend fun runAttempt(repo: String, runId: Long, attempt: Int) =
        CapturedWorkflowRun(run.copy(runAttempt = attempt), json.encodeToJsonElement(run.copy(runAttempt = attempt)))
    override suspend fun compareCommits(repo: String, base: String, head: String) = commits.filter { it.value.sha == head }
    override suspend fun jobs(repo: String, runId: Long, attempt: Int) =
        CapturedWorkflowJobs(jobs, json.encodeToJsonElement(jobs))
    override suspend fun workflowSource(repo: String, workflowPath: String, sha: String) = WorkflowSource(
        path = workflowPath,
        ref = sha,
        blobSha = "f00ba4",
        content = "name: abetal\njobs:\n  test:\n  deploy-prod:",
        raw = JsonObject(mapOf("sha" to JsonPrimitive("f00ba4"))),
    )
    override suspend fun branchProtection(repo: String, branch: String) =
        CapturedControl(FetchStatus.FORBIDDEN, JsonPrimitive(401))
    override suspend fun rulesets(repo: String) = CapturedControl(
        FetchStatus.PRESENT,
        JsonObject(mapOf("summaries" to rulesets, "details" to JsonArray(emptyList()))),
    )
}

private class FakeAuditFetcher(private val now: Instant) : AuditFetcher {
    var sha = "abc123"
    var taskValue: GithubTask? = GithubTask(42, "Task", "open", listOf(GithubLabel("backend")), body = "Opprinnelig formål")
    var taskCalls = 0
    var failTask = false

    override suspend fun task(repo: String, number: Long): GithubTask? {
        taskCalls++
        check(!failTask) { "GitHub unavailable" }
        return taskValue
    }
    var protection = JsonObject(mapOf("required_reviews" to JsonPrimitive(1)))
    var protectionStatus = FetchStatus.PRESENT
    var deployConclusion = "success"
    var branchProtectionCalls = 0
    var rulesetCalls = 0

    override suspend fun commits(repo: String, since: Instant) = listOf(
        CapturedCommit(GithubCommit(
            sha = sha,
            commit = CommitDetail(
                author = CommitAuthor(now),
                committer = CommitAuthor(now.plusSeconds(1)),
                message = "Audit #42",
                verification = CommitVerification(true, "valid"),
            ),
            author = GithubUser("dev"),
            committer = GithubUser("bot"),
        ), JsonObject(mapOf("sha" to JsonPrimitive("abc123"), "extra" to JsonPrimitive("preserved")))),
    )

    override suspend fun commit(repo: String, sha: String) = commits(repo, now).single { it.value.sha == sha }

    override suspend fun runs(repo: String, workflowFile: String, since: Instant) = listOf(
        CapturedWorkflowRun(WorkflowRun(
            id = 99,
            name = "CI",
            headSha = "abc123",
            headBranch = "main",
            event = "push",
            status = "completed",
            conclusion = "success",
            createdAt = now.minusSeconds(60),
            updatedAt = now,
            htmlUrl = "https://github.example/run/99",
            runAttempt = 2,
            path = ".github/workflows/utsjekk.yml",
            actor = GithubUser("dev"),
        ), JsonObject(mapOf("id" to JsonPrimitive(99), "extra" to JsonPrimitive("preserved")))),
    )

    override suspend fun runAttempt(repo: String, runId: Long, attempt: Int): CapturedWorkflowRun {
        val latest = runs(repo, "utsjekk.yml", now).single()
        return CapturedWorkflowRun(latest.value.copy(runAttempt = attempt), latest.raw)
    }

    override suspend fun compareCommits(repo: String, base: String, head: String) = commits(repo, now)

    override suspend fun jobs(repo: String, runId: Long, attempt: Int): CapturedWorkflowJobs {
        val jobs = if (attempt == 1) {
            listOf(job(1, "test", attempt, "gradle test"))
        } else {
            listOf(job(2, "deploy-prod", attempt, "deploy", deployConclusion))
        }
        return CapturedWorkflowJobs(WorkflowJobsPage(jobs = jobs), JsonObject(emptyMap()))
    }

    override suspend fun workflowSource(repo: String, workflowPath: String, sha: String) = WorkflowSource(
        path = workflowPath,
        ref = sha,
        blobSha = "blob",
        content = "name: utsjekk",
        raw = JsonObject(mapOf("sha" to JsonPrimitive("blob"))),
    )

    override suspend fun branchProtection(repo: String, branch: String): CapturedControl {
        branchProtectionCalls++
        return CapturedControl(protectionStatus, protection)
    }

    override suspend fun rulesets(repo: String): CapturedControl {
        rulesetCalls++
        return CapturedControl(FetchStatus.PRESENT, JsonObject(emptyMap()))
    }

    private fun job(id: Long, name: String, attempt: Int, stepName: String, conclusion: String = "success") = WorkflowJob(
        id = id,
        name = name,
        status = "completed",
        conclusion = conclusion,
        startedAt = now.minusSeconds(10),
        completedAt = now,
        runId = 99,
        runAttempt = attempt,
        headSha = "abc123",
        createdAt = now.minusSeconds(20),
        steps = listOf(WorkflowStep(stepName, "completed", "success", 1)),
    )
}

private class DeploymentRangeAuditFetcher : AuditFetcher {
    override suspend fun task(repo: String, number: Long) = GithubTask(number, "BAU", "open")
    private val base = Instant.parse("2026-09-21T12:00:00Z")
    var currentRun = 1
    var comparisonStatus: Status? = null
    var commitStatus: Status? = null
    val comparisons = mutableListOf<Pair<String, String>>()

    override suspend fun commits(repo: String, since: Instant) = emptyList<CapturedCommit>()
    override suspend fun commit(repo: String, sha: String): CapturedCommit {
        commitStatus?.let { throw GithubHttpException(it) }
        return commit(sha, base.plusSeconds(currentRun.toLong()))
    }
    override suspend fun runs(repo: String, workflowFile: String, since: Instant) = listOf(run(currentRun))
    override suspend fun runAttempt(repo: String, runId: Long, attempt: Int) = run(runId.toInt())
    override suspend fun compareCommits(repo: String, base: String, head: String): List<CapturedCommit> {
        comparisons.add(base to head)
        comparisonStatus?.let { throw GithubHttpException(it) }
        return listOf(commit("bbb", this.base.plusSeconds(2)), commit(head, this.base.plusSeconds(3)))
    }
    override suspend fun jobs(repo: String, runId: Long, attempt: Int) = CapturedWorkflowJobs(
        WorkflowJobsPage(jobs = listOf(WorkflowJob(
            id = runId,
            name = "deploy-prod",
            status = "completed",
            conclusion = "success",
            startedAt = base,
            completedAt = base.plusSeconds(runId),
            runId = runId,
            runAttempt = attempt,
            headSha = if (runId == 1L) "aaa" else "ccc",
            createdAt = base,
        ))),
        JsonObject(emptyMap()),
    )
    override suspend fun workflowSource(repo: String, workflowPath: String, sha: String) = WorkflowSource(
        workflowPath, sha, "blob-$sha", "name: utsjekk", JsonObject(emptyMap()),
    )
    override suspend fun branchProtection(repo: String, branch: String) = CapturedControl(FetchStatus.PRESENT, JsonObject(emptyMap()))
    override suspend fun rulesets(repo: String) = CapturedControl(FetchStatus.PRESENT, JsonObject(emptyMap()))

    private fun run(number: Int): CapturedWorkflowRun {
        val sha = when (number) {
            1 -> "aaa"
            2 -> "ccc"
            else -> "ddd"
        }
        val run = WorkflowRun(
            id = number.toLong(),
            name = "CI",
            headSha = sha,
            headBranch = "main",
            event = "push",
            status = "completed",
            conclusion = "success",
            createdAt = base.plusSeconds(number.toLong()),
            updatedAt = base.plusSeconds(number.toLong()),
            htmlUrl = "https://github.example/run/$number",
            path = ".github/workflows/utsjekk.yml",
        )
        return CapturedWorkflowRun(run, libs.kotlinx.KotlinxJson.encodeToJsonElement(run))
    }

    private fun commit(sha: String, at: Instant): CapturedCommit {
        val commit = GithubCommit(sha, CommitDetail(CommitAuthor(at), message = sha))
        return CapturedCommit(commit, libs.kotlinx.KotlinxJson.encodeToJsonElement(commit))
    }
}

private class LongRunningWorkflowFetcher(private val createdAt: Instant) : AuditFetcher {
    override suspend fun task(repo: String, number: Long) = error("No task expected")
    var completed = false
    val requestedSince = mutableListOf<Instant>()

    override suspend fun commits(repo: String, since: Instant) = emptyList<CapturedCommit>()
    override suspend fun commit(repo: String, sha: String) = error("No deploy commit expected")
    override suspend fun runs(repo: String, workflowFile: String, since: Instant): List<CapturedWorkflowRun> {
        requestedSince.add(since)
        if (createdAt.isBefore(since)) return emptyList()
        val run = WorkflowRun(
            id = 77,
            name = "CI",
            headSha = "abc123",
            headBranch = "main",
            event = "push",
            status = if (completed) "completed" else "in_progress",
            conclusion = if (completed) "success" else null,
            createdAt = createdAt,
            updatedAt = if (completed) createdAt.plusSeconds(3600) else createdAt.plusSeconds(60),
            htmlUrl = "https://github.example/run/77",
            path = ".github/workflows/utsjekk.yml",
        )
        return listOf(CapturedWorkflowRun(run, libs.kotlinx.KotlinxJson.encodeToJsonElement(run)))
    }
    override suspend fun runAttempt(repo: String, runId: Long, attempt: Int) = error("No re-run expected")
    override suspend fun compareCommits(repo: String, base: String, head: String) = emptyList<CapturedCommit>()
    override suspend fun jobs(repo: String, runId: Long, attempt: Int) = CapturedWorkflowJobs(
        WorkflowJobsPage(jobs = listOf(WorkflowJob(
            id = 77,
            name = "test",
            status = "completed",
            conclusion = "success",
            startedAt = createdAt,
            completedAt = createdAt.plusSeconds(3600),
            runId = runId,
            runAttempt = attempt,
            headSha = "abc123",
            createdAt = createdAt,
        ))),
        JsonObject(emptyMap()),
    )
    override suspend fun workflowSource(repo: String, workflowPath: String, sha: String) = WorkflowSource(
        workflowPath, sha, "blob", "name: utsjekk", JsonObject(emptyMap()),
    )
    override suspend fun branchProtection(repo: String, branch: String) = CapturedControl(FetchStatus.PRESENT, JsonObject(emptyMap()))
    override suspend fun rulesets(repo: String) = CapturedControl(FetchStatus.PRESENT, JsonObject(emptyMap()))
}
