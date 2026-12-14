package libs.jdbc

import io.github.classgraph.ClassGraph
import libs.jdbc.concurrency.connection
import libs.jdbc.concurrency.transaction
import libs.utils.Resource
import libs.utils.Log
import libs.utils.jdbcLog
import java.io.File
import java.security.MessageDigest
import java.sql.ResultSet
import java.time.LocalDateTime


/**
 * A database migration tool.
 *
 * Reads scripts from `migrations/` on the classpath by default, including inside JARs.
 * Pass a classpath prefix or filesystem directories to override discovery.
 */
class Migrator private constructor(private val scripts: Array<MigrationScript>) {
    constructor(classpath: String = "migrations") : this(classpathScripts(classpath).toTypedArray())
    constructor(locations: List<File>) : this(
        if (locations.isEmpty()) classpathScripts("migrations").toTypedArray()
        else locations.flatMap { it.getSqlFiles() }.map { MigrationScript(it.name, it.readBytes()) }.toTypedArray()
    )
    constructor(location: File) : this(listOf(location))

    /**
     * Execute all the migrations scripts.
     *
     * - Will skip existing migrations
     * - Will fail if scripts are changed
     * - Will fail if scripts are not versioned in sequence
     * - Will fail if migrated scripts are missing
     *
     * @throws IllegalStateException on failure.
     */
    suspend fun migrate() {
        // Bootstrap the migrations table if it doesn't exist yet. Idempotent.
        executeSql(Resource.read("/migrations.sql"))

        val migrations = Migration.all().sortedBy { it.version }
        val candidates = scripts.map(MigrationWithScript::from).sortedBy { it.migration.version }
        val duplicates = candidates.groupBy { it.migration.version }.filterValues { it.size > 1 }
        check(duplicates.isEmpty()) { "Duplicate migration versions: ${duplicates.keys.sorted().joinToString()}" }

        // Fast-path: DB is already at HEAD with matching checksums.
        // Skips the per-call validation/log noise so test forks that clone
        // a pre-migrated template don't pay this cost twice.
        if (atHead(migrations, candidates)) return

        val candidateWithMigration = candidates.associateWith { (candidate, _) ->
            migrations.find { it.version == candidate.version }
        }

        // Versions are sequenced
        val sequences = candidates.windowed(2, 1) { (a, b) -> isValidSequence(a.migration, b.migration) }
        if (sequences.any { !it }) {
            val order = candidates.map { it.migration.version }.joinToString()
            error("A version was not incremented by 1: registred order: $order")
        }

        // Checksum is not changed
        candidateWithMigration.forEach {
            validateChecksum(it.value, it.key)
        }

        // All applied migrations scripts are found in location
        migrations.forEach { migration ->
            if (migration.version !in candidates.map { it.migration.version }) {
                error("migration script applied is missing in location: ${migration.filename}")
            }
        }

        // Register new candidates
        candidateWithMigration.forEach { (candidate, migration) ->
            if (migration == null) {
                Migration.insert(candidate.migration)
            }
        }

        // To be migrated
        candidateWithMigration
            .filterValues { migration ->
                when (migration) {
                    null -> true
                    else -> !migration.success.also { if (it) Log.info("Migration [SKIP] ${migration.filename}", jdbcLog) }
                }
            }
            .forEach { (candidate, migration) ->
                try {
                    transaction {
                        migrate(candidate.script)

                        when (migration) {
                            null -> Migration.update(candidate.migration.copy(success = true))
                            else -> Migration.update(migration.copy(success = true, checksum = candidate.migration.checksum))
                        }

                        Log.info("Migration [DONE] ${candidate.script.name}", jdbcLog)
                    }
                } catch (e: Exception) {
                    Log.error("Migration [FAIL] ${candidate.script.name}", e, jdbcLog)
                }
            }
    }

    private fun validateChecksum(migration: Migration?, candidate: MigrationWithScript) {
        migration?.let {
            if (!migration.success) {
                return
            }

            if (migration.checksum != candidate.migration.checksum) {
                Log.info("${candidate.script.name}, checksum: ${candidate.migration.checksum} != previously migrated ${migration.checksum}", jdbcLog)
                error("Checksum differs from existing migration: ${candidate.script.name}")
            }
        }
    }

    private suspend fun migrate(script: MigrationScript) {
        transaction {
            val sql = script.bytes.toString(Charsets.UTF_8)
            coroutineContext.connection.prepareStatement(sql).execute()
            Log.debug(sql, jdbcLog)
        }
    }

    private fun isValidSequence(left: Migration, right: Migration): Boolean {
        return left.version == right.version - 1
    }

    /**
     * True when every candidate file maps to a successful migration row
     * with a matching checksum (i.e. there is nothing to apply and nothing
     * to verify-and-fail). Cheap pre-flight to short-circuit `migrate()`
     * when the DB is fresh from a template.
     */
    private fun atHead(applied: List<Migration>, candidates: List<MigrationWithScript>): Boolean {
        if (applied.size != candidates.size) return false
        val byVersion = applied.associateBy { it.version }
        return candidates.all { (candidate, _) ->
            val row = byVersion[candidate.version] ?: return false
            row.success && row.checksum == candidate.checksum
        }
    }

    private suspend fun executeSql(sql: String) =
        transaction {
            coroutineContext.connection.prepareStatement(sql).execute()
            Log.debug(sql, jdbcLog)
        }
}

private fun classpathScripts(classpath: String): List<MigrationScript> {
    val prefix = classpath.trim('/')
    require(prefix.isNotBlank()) { "Migration classpath prefix must not be empty" }
    return ClassGraph().acceptPaths(prefix).scan(2).use { scan ->
        scan.getResourcesWithExtension("sql")
            .filter { it.path.substringBeforeLast('/') == prefix }
            .map { MigrationScript(it.path.substringAfterLast('/'), it.load()) }
            .also { check(it.isNotEmpty()) { "No migration scripts found on classpath: $prefix" } }
    }
}

private fun File.getSqlFiles(): List<File> = listFiles()
    ?.let { files -> files.filter { it.extension == "sql" } }
    ?: error("Specified location is not a directory: $absolutePath")

internal class MigrationScript(val name: String, val bytes: ByteArray)

internal data class MigrationWithScript(val migration: Migration, val script: MigrationScript) {
    companion object {
        fun from(script: MigrationScript) = MigrationWithScript(Migration.from(script), script)
    }
}

internal data class Migration(
    val version: Int,
    val filename: String,
    val checksum: String,
    val created_at: LocalDateTime,
    val success: Boolean,
) {
    companion object {
        fun from(script: MigrationScript) = Migration(
            version = version(script.name),
            filename = script.name,
            checksum = checksum(script.bytes),
            created_at = LocalDateTime.now(),
            success = false,
        )

        fun from(rs: ResultSet) = Migration(
            version = rs.getInt("version"),
            filename = rs.getString("filename"),
            checksum = rs.getString("checksum"),
            created_at = rs.getTimestamp("created_at").toLocalDateTime(),
            success = rs.getBoolean("success"),
        )

        suspend fun all(): List<Migration> = transaction {
            coroutineContext.connection
                .prepareStatement("SELECT * FROM migrations")
                .use { stmt ->
                    Log.debug("SELECT * FROM migrations", stmt.toString())
                    stmt.executeQuery().map(::from)
                }
        }

        suspend fun insert(migration: Migration) = transaction {
            coroutineContext.connection
                .prepareStatement("INSERT INTO migrations (version, filename, checksum, created_at, success) VALUES (?, ?, ?, ?, ?)")
                .use { stmt ->
                    stmt.setInt(1, migration.version)
                    stmt.setString(2, migration.filename)
                    stmt.setString(3, migration.checksum)
                    stmt.setObject(4, migration.created_at)
                    stmt.setBoolean(5, migration.success)
                    Log.debug(stmt.toString())
                    stmt.executeUpdate()
                }
        }

        suspend fun update(migration: Migration) = transaction {
            coroutineContext.connection
                .prepareStatement("UPDATE migrations SET success = ?, checksum = ? WHERE version = ?")
                .use { stmt ->
                    stmt.setBoolean(1, migration.success)
                    stmt.setString(2, migration.checksum)
                    stmt.setInt(3, migration.version)
                    Log.debug("UPDATE migrations SET success = ?, checksum = ? WHERE version = ?", stmt.toString())
                    stmt.executeUpdate()
                }
        }
    }
}

private val DIGIT_PATTERN = Regex("\\d+")

private fun version(name: String): Int {
    return DIGIT_PATTERN.findAll(name)
        .map { it.value.toInt() }
        .firstOrNull() // first digit is the version
        ?: error("Version must be included in sql-filename: $name")
}

private fun checksum(bytes: ByteArray): String {
    val md = MessageDigest.getInstance("MD5")
    md.update(bytes)
    return buildString {
        md.digest().forEach {
            append(String.format("%02x", it))
        }
    }
}
