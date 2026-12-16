import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.*

class KotlinTestInventoryTest {
    private val parser = KotlinTestInventory()
    private val original = """@Test fun `existing test`() { assertEquals(1, calculate()) }"""

    @AfterEach
    fun close() {
        parser.close()
    }

    @Test
    fun `reports a changed test body`() {
        val changes = compare(source(original), source(original.replace("1,", "2,")))

        assertEquals(TestChangeKind.CHANGED, changes.single().kind)
        assertEquals("existing test()", changes.single().before.id.signature)
    }

    @Test
    fun `ignores added tests`() {
        val added = """@Test fun `new test`() { assertTrue(true) }"""

        assertTrue(compare(source(original), source("$original\n$added")).isEmpty())
        assertTrue(compare(source(""), source(added)).isEmpty())
    }

    @Test
    fun `ignores formatting and comments including commented annotations`() {
        val formatted = """
            // @Disabled("not a real annotation")
            @Test
            fun `existing test`() {
                /* comment */ assertEquals( 1, calculate( ) )
            }
        """.trimIndent()

        assertTrue(compare(source(original), source(formatted)).isEmpty())
    }

    @Test
    fun `preserves whitespace and comment text inside string literals`() {
        val before = source("""@Test fun strings() { assertEquals("a b // c", result) }""")
        val after = before.replace("a b // c", "ab // c")

        assertEquals(TestChangeKind.CHANGED, compare(before, after).single().kind)
    }

    @Test
    fun `detects newlines that change return semantics`() {
        val before = source("@Test fun earlyReturn() { return\nassertTrue(true) }")
        val after = source("@Test fun earlyReturn() { return assertTrue(true) }")

        assertEquals(TestChangeKind.CHANGED, compare(before, after).single().kind)
    }

    @Test
    fun `reports a newly disabled method once even when its body also changes`() {
        val after = source("@Disabled(\"flaky\")\n" + original.replace("1,", "2,"))

        assertEquals(TestChangeKind.DISABLED, compare(source(original), after).single().kind)
    }

    @Test
    fun `reports class level disabling for all contained and nested tests`() {
        val body = """
            $original
            @Nested class Inner {
                @Test fun `existing test`() {}
            }
        """.trimIndent()
        val changes = compare(source(body), source(body, "@Disabled"))

        assertEquals(2, changes.size)
        assertTrue(changes.all { it.kind == TestChangeKind.DISABLED })
        assertEquals(setOf("example.SampleTest", "example.SampleTest.Inner"), changes.map { it.before.id.className }.toSet())
    }

    @Test
    fun `does not report unchanged previously disabled tests`() {
        val before = source("@Disabled\n$original")

        assertTrue(compare(before, before).isEmpty())
    }

    @Test
    fun `reports annotation changes including reenabled tests`() {
        assertEquals(
            TestChangeKind.CHANGED,
            compare(source("@Disabled\n$original"), source(original)).single().kind
        )
        assertEquals(
            TestChangeKind.CHANGED,
            compare(source(original), source("@Tag(\"slow\")\n$original")).single().kind
        )
        assertEquals(
            TestChangeKind.CHANGED,
            compare(source(original), source(original, "@Tag(\"slow\")")).single().kind
        )
    }

    @Test
    fun `reports removed methods and removed test annotations`() {
        for (after in listOf(source(""), source(original.replace("@Test", "")))) {
            val change = compare(source(original), after).single()
            assertEquals(TestChangeKind.REMOVED, change.kind)
            assertNull(change.after)
        }
    }

    @Test
    fun `treats a renamed test as removal and ignores its added replacement`() {
        val changes = compare(source(original), source(original.replace("existing test", "renamed test")))

        assertEquals(TestChangeKind.REMOVED, changes.single().kind)
    }

    @Test
    fun `recognizes fully qualified and aliased test and ignore annotations`() {
        val before = """
            package example
            import kotlin.test.Test as Check
            import kotlin.test.Ignore as Skip
            class SampleTest {
                @Check fun alias() {}
                @org.junit.jupiter.api.Test fun qualified() {}
            }
        """.trimIndent()
        val after = before.replace("@Check", "@Skip @Check")
            .replace("@org.junit.jupiter.api.Test", "@org.junit.jupiter.api.Disabled @org.junit.jupiter.api.Test")

        assertEquals(2, compare(before, after).size)
        assertTrue(compare(before, after).all { it.kind == TestChangeKind.DISABLED })
    }

    @Test
    fun `recognizes JUnit test factories templates and parameterized tests`() {
        val before = """
            package example
            import org.junit.jupiter.api.*
            import org.junit.jupiter.params.ParameterizedTest
            class SampleTest {
                @TestFactory fun factory() = listOf("before")
                @TestTemplate fun template() {}
                @RepeatedTest(2) fun repeated() {}
                @ParameterizedTest fun parameterized(value: String) {}
            }
        """.trimIndent()

        assertEquals(4, inventory(before).size)
        assertEquals(TestChangeKind.CHANGED, compare(before, before.replace("before", "after")).single().kind)
    }

    @Test
    fun `does not confuse unrelated annotations with JUnit annotations`() {
        val unrelated = """
            import other.Test
            class SampleTest { @Test fun unrelated() {} }
        """.trimIndent()

        assertTrue(inventory(unrelated).isEmpty())
    }

    @Test
    fun `rejects invalid source instead of silently reporting missing tests`() {
        val error = assertFailsWith<IllegalArgumentException> { inventory("class SampleTest {") }

        assertContains(error.message.orEmpty(), "Cannot parse")
    }

    private fun compare(before: String, after: String): List<TestChange> =
        compareTests(inventory(before), inventory(after))

    private fun inventory(source: String): Map<TestId, TestDeclaration> =
        parser.read("apps:example", "apps/example/test/SampleTest.kt", source).associateBy { it.id }

    private fun source(body: String, annotations: String = ""): String = """
        package example
        import org.junit.jupiter.api.*
        $annotations
        class SampleTest {
            $body
        }
    """.trimIndent()
}
