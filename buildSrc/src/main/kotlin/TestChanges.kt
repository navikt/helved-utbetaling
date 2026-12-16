import java.io.File

enum class TestChangeKind { CHANGED, DISABLED, REMOVED }

data class TestChange(val kind: TestChangeKind, val before: TestDeclaration, val after: TestDeclaration?)

data class TestChangesReport(
    val baseline: String,
    val baselineCommit: String,
    val target: String,
    val targetCommit: String?,
    val baselineTests: Int,
    val changes: List<TestChange>
)

fun compareTests(
    baseline: Map<TestId, TestDeclaration>,
    current: Map<TestId, TestDeclaration>
): List<TestChange> = baseline.values.mapNotNull { before ->
    val after = current[before.id]
    val kind = when {
        after == null -> TestChangeKind.REMOVED
        !before.disabled && after.disabled -> TestChangeKind.DISABLED
        before.disabled != after.disabled || before.structure != after.structure -> TestChangeKind.CHANGED
        else -> return@mapNotNull null
    }
    TestChange(kind, before, after)
}.sortedWith(compareBy({ it.before.id.module }, { it.before.id.className }, { it.before.id.signature }))

class GitTestChanges(private val directory: File) {
    fun compare(baseline: String, target: String = "workingTree"): TestChangesReport {
        val targetCommit = if (target == "workingTree") null else resolve(target)
        val comparisonCommit = targetCommit ?: resolve("HEAD")
        val requestedCommit = resolve(baseline)
        val symbolicRef = git("rev-parse", "--verify", "--symbolic-full-name", "--end-of-options", baseline).trim()
        val baselineCommit = if (symbolicRef.startsWith("refs/heads/") || symbolicRef.startsWith("refs/remotes/")) {
            git("merge-base", requestedCommit, comparisonCommit).trim()
        } else {
            requestedCommit
        }

        return KotlinTestInventory().use { parser ->
            val before = inventory(baselineCommit, parser)
            val after = if (baselineCommit == targetCommit) before else inventory(targetCommit, parser)
            TestChangesReport(baseline, baselineCommit, target, targetCommit, before.size, compareTests(before, after))
        }
    }

    private fun resolve(reference: String): String =
        git("rev-parse", "--verify", "--end-of-options", "$reference^{commit}").trim()

    private fun inventory(commit: String?, parser: KotlinTestInventory): Map<TestId, TestDeclaration> {
        val paths = if (commit == null) {
            git("ls-files", "-z", "--cached", "--others", "--exclude-standard")
        } else {
            git("ls-tree", "-r", "-z", "--name-only", commit)
        }.split('\u0000').distinct().filter { testSourcePath.matches(it) }
            .filter { commit != null || directory.resolve(it).isFile }
        val tests = paths.flatMap { path ->
            val module = path.substringBefore("/test/").replace('/', ':')
            val source = if (commit == null) directory.resolve(path).readText(Charsets.UTF_8) else git("show", "$commit:$path")
            parser.read(module, path, source)
        }
        val inventory = tests.associateBy { it.id }
        check(inventory.size == tests.size) { "Duplicate test identities in ${commit ?: "working tree"}." }
        return inventory
    }

    private fun git(vararg arguments: String): String {
        val process = ProcessBuilder(listOf("git", "--no-pager") + arguments)
            .directory(directory)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        check(process.waitFor() == 0) {
            "Git ${arguments.joinToString(" ")} failed: ${output.trim()}\n" +
                "Ensure the baseline exists locally and fetch enough history to compare revisions."
        }
        return output
    }
}

private val testSourcePath = Regex("(?:(?:apps|libs)/[^/]+|models)/test/.+\\.kt")
