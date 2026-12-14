package libs.jdbc

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import libs.jdbc.concurrency.CoroutineDatasource
import libs.jdbc.concurrency.connection
import libs.jdbc.concurrency.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MigrationTest {
    private val ctx = CoroutineDatasource(Jdbc.initialize(h2))

    @TempDir
    lateinit var temp: Path

    @Test
    fun `discover default classpath migrations`() = runTest(ctx) {
        Migrator().migrate()
        assertEquals(listOf("V1__classpath.sql"), Migration.all().map { it.filename })
        assertTrue(Migration.all().all { it.success })
    }

    @Test
    fun `classpath and filesystem migrations have identical checksums`() = runTest(ctx) {
        Migrator(File("test/migrations/valid")).migrate()
        val applied = Migration.all()
        Migrator(classpath = "migrations/valid").migrate()
        assertEquals(applied, Migration.all())
    }

    @Test
    fun `classpath preserves utf8 migration filenames and checksums`() = runTest(ctx) {
        Migrator(File("test/migrations/utf8")).migrate()
        val applied = Migration.all()
        Migrator(classpath = "migrations/utf8").migrate()
        assertEquals(applied, Migration.all())
    }

    @Test
    fun `empty filesystem override selects classpath migrations`() = runTest(ctx) {
        Migrator(emptyList()).migrate()
        assertEquals(listOf("V1__classpath.sql"), Migration.all().map { it.filename })
    }

    @Test
    fun `missing classpath migrations fail clearly`() {
        val err = assertThrows<IllegalStateException> { Migrator(classpath = "missing-migrations") }
        assertEquals("No migration scripts found on classpath: missing-migrations", err.message)
    }

    @Test
    fun `discover migrations in jar without directory entries`() = runTest(ctx) {
        withMigrationJar(mapOf("custom/V1__jar.sql" to "CREATE TABLE test_table (id INT);")) {
            Migrator(classpath = "/custom/").migrate()
            assertEquals(listOf("V1__jar.sql"), Migration.all().map { it.filename })
            assertTrue(Migration.all().all { it.success })
        }
    }

    @Test
    fun `duplicate migration versions are rejected`() = runTest(ctx) {
        withMigrationJar(mapOf(
            "duplicates/V1__first.sql" to "SELECT 1;",
            "duplicates/V1__second.sql" to "SELECT 2;"
        )) {
            val err = assertThrows<IllegalStateException> { Migrator(classpath = "duplicates").migrate() }
            assertEquals("Duplicate migration versions: 1", err.message)
        }
    }

    private suspend fun withMigrationJar(scripts: Map<String, String>, block: suspend () -> Unit) {
        val jar = temp.resolve("migrations.jar").toFile()
        JarOutputStream(jar.outputStream()).use { out ->
            scripts.forEach { (name, sql) ->
                out.putNextEntry(JarEntry(name))
                out.write(sql.toByteArray(Charsets.UTF_8))
                out.closeEntry()
            }
        }
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        URLClassLoader(arrayOf(jar.toURI().toURL()), previous).use { loader ->
            thread.contextClassLoader = loader
            try {
                block()
            } finally {
                thread.contextClassLoader = previous
            }
        }
    }

    @AfterEach
    fun cleanup() {
        runBlocking {
            withContext(ctx) {
                transaction {
                    coroutineContext.connection.prepareStatement("DROP TABLE IF EXISTS migrations, test_table, test_table2, test_table3")
                        .execute()
                }
            }
        }
    }

    @Test
    fun `location is not a dir`() = runTest {
        val err = assertThrows<IllegalStateException> {
            Migrator(File("test/migrations/valid/1.sql"))
        }

        val expected = "Specified location is not a directory: ${File("test/migrations/valid/1.sql").absolutePath}"
        val actual = requireNotNull(err.message)

        assertTrue(
            actual.contains(expected),
            """
               excpected: $expected
               actual:    $actual
            """.trimMargin()
        )
    }

    @Test
    fun `allow no files`() = runTest(ctx) {
        Migrator(File("test/migrations/empty")).migrate()
    }

    @Test
    fun `can create migrations table`() = runTest(ctx) {
        Migrator(File("test/migrations/valid")).migrate()
        Migrator(File("test/migrations/valid")).migrate()
    }

    @Test
    fun `can migrate scripts`() = runTest(ctx) {
        Migrator(File("test/migrations/valid")).migrate()
    }

    @Test
    fun `can migrate scripts from multiple locations`() = runTest(ctx) {
        Migrator(
            listOf(
                File("test/migrations/valid"),
                File("test/migrations2/"),
            )
        ).migrate()
    }

    @Test
    fun `migrations are idempotent`() = runTest(ctx) {
        val migrator = Migrator(File("test/migrations/valid"))
        migrator.migrate()
        migrator.migrate()
    }

    @Test
    fun `sequence is corrupted`() = runTest(ctx) {
        val migrator = Migrator(File("test/migrations/wrong_seq"))
        val err = assertThrows<IllegalStateException> {
            migrator.migrate()
        }
        assertEquals("A version was not incremented by 1: registred order: 1, 3", err.message)
    }

    @Test
    fun `checksum is corrupted`() = runTest(ctx) {
        Migrator(File("test/migrations/valid")).migrate()

        val err = assertThrows<IllegalStateException> {
            Migrator(File("test/migrations/wrong_checksum")).migrate()
        }
        assertEquals("Checksum differs from existing migration: 1.sql", err.message)
    }

    @Test
    fun `can read utf8 filenames`() = runTest(ctx) {
        Migrator(File("test/migrations/utf8")).migrate()
    }
}

private val h2 = JdbcConfig(
    host = "stub",
    port = "5432",
    database = "test_db",
    username = "sa",
    password = "",
    url = "jdbc:h2:mem:test_db;MODE=PostgreSQL",
    driver = "org.h2.Driver",
)
