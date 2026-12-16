import groovy.json.JsonSlurper
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.*

class GitTestChangesTest {
    @TempDir
    lateinit var directory: Path

    @BeforeEach
    fun initializeGit() {
        git("init", "--initial-branch=main")
    }

    @Test
    fun `compares committed tests across files and ignores additions and working tree changes`() {
        for (name in listOf("Changed", "Disabled", "Deleted", "Unannotated", "Unchanged", "Factory")) {
            write(name, testClass(name))
        }
        write("AlreadyDisabled", testClass("AlreadyDisabled", "@Disabled"))
        write("Factory", testClass("Factory").replace("@Test", "@TestFactory"))
        commit("Baseline tests")
        val baseline = git("rev-parse", "HEAD").trim()

        write("Changed", testClass("Changed").replace("assertTrue(true)", "assertTrue(false)"))
        write("Disabled", testClass("Disabled", "@Disabled"))
        Files.delete(directory.resolve(path("Deleted")))
        write("Unannotated", testClass("Unannotated").replace("@Test", ""))
        write("Unchanged", testClass("Unchanged").replace("@Test", "// a comment\n@Test"))
        write("Factory", testClass("Factory").replace("@Test", "@TestFactory").replace("true", "false"))
        write("Added", testClass("Added"))
        commit("Change existing tests and add a new test")
        write("Unchanged", testClass("Unchanged").replace("true", "false"))

        val report = GitTestChanges(directory.toFile()).compare(baseline, "HEAD")

        assertEquals(7, report.baselineTests)
        assertEquals(baseline, report.baselineCommit)
        assertEquals(git("rev-parse", "HEAD").trim(), report.targetCommit)
        assertEquals("HEAD", report.target)
        assertEquals(
            mapOf(
                "example.ChangedTest" to TestChangeKind.CHANGED,
                "example.DisabledTest" to TestChangeKind.DISABLED,
                "example.DeletedTest" to TestChangeKind.REMOVED,
                "example.UnannotatedTest" to TestChangeKind.REMOVED,
                "example.FactoryTest" to TestChangeKind.CHANGED
            ),
            report.changes.associate { it.before.id.className to it.kind }
        )
        assertTrue(report.changes.all { it.before.id.module == "apps:example" })
        val json = JsonSlurper().parseText(report.toJson()) as Map<*, *>
        assertEquals(7, json["baselineTests"])
        assertEquals(5, (json["changes"] as List<*>).size)
    }

    @Test
    fun `uses merge base for branches but compares explicit commits directly`() {
        write("Existing", testClass("Existing"))
        commit("Common ancestor")
        val commonAncestor = git("rev-parse", "HEAD").trim()
        git("checkout", "-b", "feature")
        write("Existing", testClass("Existing").replace("true", "false"))
        commit("Feature change")
        git("checkout", "main")
        write("MainOnly", testClass("MainOnly"))
        commit("Main advances independently")
        val mainCommit = git("rev-parse", "HEAD").trim()
        git("checkout", "feature")

        val branchReport = GitTestChanges(directory.toFile()).compare("main")
        val commitReport = GitTestChanges(directory.toFile()).compare(mainCommit)

        assertEquals(commonAncestor, branchReport.baselineCommit)
        assertEquals(TestChangeKind.CHANGED, branchReport.changes.single().kind)
        assertEquals(mainCommit, commitReport.baselineCommit)
        assertEquals(2, commitReport.changes.size)
        assertTrue(commitReport.changes.any { it.kind == TestChangeKind.REMOVED })
    }

    @Test
    fun `compares previous commit and recognizes library and model test roots`() {
        write("Example", testClass("Example"))
        writeFile("libs/example/test/LibraryTest.kt", testClass("Library"))
        writeFile("models/test/ModelTest.kt", testClass("Model"))
        commit("Baseline")
        writeFile("libs/example/test/LibraryTest.kt", testClass("Library").replace("true", "false"))
        writeFile("models/test/ModelTest.kt", testClass("Model").replace("@Test", ""))
        commit("Update library and model tests")

        val report = GitTestChanges(directory.toFile()).compare("HEAD~1")

        assertEquals(3, report.baselineTests)
        assertEquals(setOf("libs:example", "models"), report.changes.map { it.before.id.module }.toSet())
    }

    @Test
    fun `reports missing baseline with fetch guidance`() {
        write("Existing", testClass("Existing"))
        commit("Initial commit")

        val error = assertFailsWith<IllegalStateException> {
            GitTestChanges(directory.toFile()).compare("origin/missing")
        }

        assertContains(error.message.orEmpty(), "origin/missing")
        assertContains(error.message.orEmpty(), "fetch enough history")
    }

    @Test
    fun `detects uncommitted assertions by default`() {
        write("Existing", testClass("Existing"))
        commit("Baseline")
        write("Existing", testClass("Existing").replace("assertTrue(true)", "assertTrue(true); assertEquals(true, true)"))

        val report = GitTestChanges(directory.toFile()).compare("HEAD")

        assertEquals(TestChangeKind.CHANGED, report.changes.single().kind)
        assertEquals("workingTree", report.target)
        assertNull(report.targetCommit)
        val json = JsonSlurper().parseText(report.toJson()) as Map<*, *>
        assertEquals("workingTree", json["target"])
        assertNull(json["targetCommit"])
    }

    @Test
    fun `reads actual files instead of staged content`() {
        write("Existing", testClass("Existing"))
        commit("Baseline")
        write("Existing", testClass("Existing").replace("true", "false"))
        git("add", "--", path("Existing"))
        write("Existing", testClass("Existing"))

        assertTrue(GitTestChanges(directory.toFile()).compare("HEAD").changes.isEmpty())
    }

    @Test
    fun `finds staged and unstaged edits disabling and deletions but ignores additions`() {
        for (name in listOf("Changed", "Disabled", "StagedDisabled", "Deleted", "StagedDeleted", "Unannotated")) {
            write(name, testClass(name))
        }
        commit("Baseline")
        write("Changed", testClass("Changed").replace("true", "false"))
        git("add", "--", path("Changed"))
        write("Disabled", testClass("Disabled", "@Disabled"))
        write("StagedDisabled", testClass("StagedDisabled", "@Disabled"))
        git("add", "--", path("StagedDisabled"))
        Files.delete(directory.resolve(path("Deleted")))
        Files.delete(directory.resolve(path("StagedDeleted")))
        git("add", "--", path("StagedDeleted"))
        write("Unannotated", testClass("Unannotated").replace("@Test", ""))
        write("Added", testClass("Added"))

        val report = GitTestChanges(directory.toFile()).compare("HEAD")

        assertEquals(6, report.baselineTests)
        assertEquals(
            mapOf(
                "example.ChangedTest" to TestChangeKind.CHANGED,
                "example.DisabledTest" to TestChangeKind.DISABLED,
                "example.StagedDisabledTest" to TestChangeKind.DISABLED,
                "example.DeletedTest" to TestChangeKind.REMOVED,
                "example.StagedDeletedTest" to TestChangeKind.REMOVED,
                "example.UnannotatedTest" to TestChangeKind.REMOVED
            ),
            report.changes.associate { it.before.id.className to it.kind }
        )
    }

    @Test
    fun `includes untracked replacements when a test file is moved locally`() {
        write("Existing", testClass("Existing"))
        commit("Baseline")
        Files.move(directory.resolve(path("Existing")), directory.resolve(path("Moved")))

        assertTrue(GitTestChanges(directory.toFile()).compare("HEAD").changes.isEmpty())

        write("Moved", testClass("Existing").replace("true", "false"))
        val change = GitTestChanges(directory.toFile()).compare("HEAD").changes.single()
        assertEquals(TestChangeKind.CHANGED, change.kind)
        assertEquals(path("Moved"), change.after?.path)
    }

    @Test
    fun `excludes ignored untracked files from the working tree scan`() {
        write("Existing", testClass("Existing"))
        commit("Baseline")
        writeFile(".gitignore", path("Ignored"))
        write("Ignored", "not valid Kotlin {")

        assertTrue(GitTestChanges(directory.toFile()).compare("HEAD").changes.isEmpty())
    }

    @Test
    fun `compares explicit push SHAs across multiple commits regardless of current checkout`() {
        write("Changed", testClass("Changed"))
        write("Deleted", testClass("Deleted"))
        commit("Before push")
        val beforePush = git("rev-parse", "HEAD").trim()
        write("Changed", testClass("Changed").replace("true", "false"))
        commit("First pushed commit")
        Files.delete(directory.resolve(path("Deleted")))
        commit("Last pushed commit")
        val afterPush = git("rev-parse", "HEAD").trim()
        write("Changed", testClass("Changed"))
        write("Deleted", testClass("Deleted"))
        commit("Main advances after this push")

        val report = GitTestChanges(directory.toFile()).compare(beforePush, afterPush)

        assertEquals(beforePush, report.baselineCommit)
        assertEquals(afterPush, report.targetCommit)
        assertEquals(setOf(TestChangeKind.CHANGED, TestChangeKind.REMOVED), report.changes.map { it.kind }.toSet())
    }

    private fun testClass(name: String, annotations: String = ""): String = """
        package example
        import kotlin.test.*
        import org.junit.jupiter.api.Disabled
        import org.junit.jupiter.api.TestFactory
        $annotations
        class ${name}Test {
            @Test fun `existing test`() { assertTrue(true) }
        }
    """.trimIndent()

    private fun path(name: String): String = "apps/example/test/$name.kt"

    private fun write(name: String, source: String) = writeFile(path(name), source)

    private fun writeFile(path: String, source: String) {
        val target = directory.resolve(path)
        Files.createDirectories(target.parent)
        Files.writeString(target, source)
    }

    private fun commit(message: String) {
        git("add", "--all")
        git("commit", "-m", message)
    }

    private fun git(vararg arguments: String): String {
        val process = ProcessBuilder(listOf(
            "git", "-c", "user.name=Test", "-c", "user.email=test@example.com",
            "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null"
        ) + arguments).directory(directory.toFile()).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { output }
        return output
    }
}
