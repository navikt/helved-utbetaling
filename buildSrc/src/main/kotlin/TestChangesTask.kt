import groovy.json.JsonOutput
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkerExecutor
import org.gradle.workers.WorkParameters

@DisableCachingByDefault(because = "Git revisions and working-tree files are read at execution time.")
abstract class TestChangesTask : DefaultTask() {
    @get:Inject
    abstract val workerExecutor: WorkerExecutor

    @get:Internal
    abstract val repositoryDirectory: DirectoryProperty

    @get:Classpath
    abstract val compilerClasspath: ConfigurableFileCollection

    @get:Input
    abstract val baseline: Property<String>

    @get:Input
    abstract val target: Property<String>

    @get:Input
    abstract val failOnChanges: Property<Boolean>

    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    init {
        // Git refs and working-tree files can change without declared inputs changing.
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun reportChanges() {
        val task = this
        workerExecutor.classLoaderIsolation {
            classpath.from(compilerClasspath)
        }.submit(TestChangesWorkAction::class.java) {
            repositoryDirectory.set(task.repositoryDirectory)
            baseline.set(task.baseline)
            target.set(task.target)
            failOnChanges.set(task.failOnChanges)
            reportFile.set(task.reportFile)
        }
    }
}

interface TestChangesParameters : WorkParameters {
    val repositoryDirectory: DirectoryProperty
    val baseline: Property<String>
    val target: Property<String>
    val failOnChanges: Property<Boolean>
    val reportFile: RegularFileProperty
}

abstract class TestChangesWorkAction : WorkAction<TestChangesParameters> {
    override fun execute() {
        val logger = Logging.getLogger(TestChangesWorkAction::class.java)
        val report = GitTestChanges(parameters.repositoryDirectory.get().asFile)
            .compare(parameters.baseline.get(), parameters.target.get())
        val output = parameters.reportFile.get().asFile
        output.parentFile.mkdirs()
        output.writeText(report.toJson() + "\n")

        logger.lifecycle("Comparing ${report.baselineCommit} -> ${report.targetCommit ?: report.target} (${report.baselineTests} baseline tests)")
        for (change in report.changes) {
            val test = change.before.id
            val location = change.after ?: change.before
            logger.lifecycle("${change.kind}  ${test.module}  ${test.className}#${test.signature}  (${location.path}:${location.line})")
        }
        logger.lifecycle("${report.changes.size} existing tests changed, disabled, or removed. Added tests ignored.")
        logger.lifecycle("Report: $output")

        if (parameters.failOnChanges.get() && report.changes.isNotEmpty()) {
            throw GradleException("Existing tests changed, were disabled, or were removed. See $output")
        }
    }
}

fun TestChangesReport.toJson(): String = JsonOutput.prettyPrint(JsonOutput.toJson(mapOf(
    "baseline" to baseline,
    "baselineCommit" to baselineCommit,
    "target" to target,
    "targetCommit" to targetCommit,
    "baselineTests" to baselineTests,
    "changes" to changes.map { change ->
        mapOf(
            "status" to change.kind.name,
            "module" to change.before.id.module,
            "className" to change.before.id.className,
            "signature" to change.before.id.signature,
            "before" to mapOf("path" to change.before.path, "line" to change.before.line),
            "after" to change.after?.let { mapOf("path" to it.path, "line" to it.line) }
        )
    }
)))
