package libs.jdbc

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.io.File
import java.sql.ResultSet
import javax.sql.DataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import libs.jdbc.concurrency.CoroutineDatasource
import libs.utils.env
import libs.utils.logger

/**
 * The Jdbc wrapper for managing the datasource
 */
object Jdbc {
    /**
     * Initialize the datasource once.
     *
     * @param config - the jdbc configuration
     * @param hikariConfig - override default hikari configuration
     * @return the created datasource
     */
    fun initialize(
        config: JdbcConfig,
        hikariConfig: HikariConfig.() -> Unit = {},
    ): DataSource =
        HikariDataSource(
            HikariConfig().apply {
                username = config.username
                password = config.password
                jdbcUrl = config.url
                driverClassName = config.driver
                minimumIdle = 1
                maximumPoolSize = 8
            }.apply(hikariConfig)
        )
}

/**
 * Wrap a [DataSource] as a [CoroutineDatasource] suitable for use as a CoroutineContext element.
 *
 * Each app/test should construct its own [CoroutineDatasource] from its [DataSource] and pass it
 * explicitly through DI, enabling multiple datasources to coexist in a single JVM.
 */
fun DataSource.context(): CoroutineDatasource = CoroutineDatasource(this)

/**
 * Run [block] with the given [CoroutineDatasource] installed on the coroutine context.
 *
 * Equivalent to `withContext(ds + Dispatchers.IO) { block() }` when [io] is true,
 * otherwise just `withContext(ds) { block() }` (default).
 */
suspend inline fun <T> jdbc(
    ds: CoroutineDatasource,
    io: Boolean = false,
    crossinline block: suspend CoroutineScope.() -> T,
): T = if (io) {
    withContext(ds + Dispatchers.IO) { block() }
} else {
    withContext(ds) { block() }
}

data class JdbcConfig(
    val host: String = env("DB_HOST"),
    val port: String = env("DB_PORT"),
    val database: String = env("DB_DATABASE"),
    val username: String = env("DB_USERNAME"),
    val password: String = env("DB_PASSWORD"),
    val url: String = "jdbc:postgresql://$host:$port/$database",
    val driver: String = "org.postgresql.Driver",
    // Empty selects classpath migrations; non-empty overrides with filesystem directories.
    val migrations: List<File> = emptyList()
)

fun <T> ResultSet.map(block: (ResultSet) -> T): List<T> =
    sequence {
        while (next()) yield(block(this@map))
    }.toList()

fun <T : Any> ResultSet.mapNotNull(block: (ResultSet) -> T?): List<T> =
    sequence { 
        while (next()) yield(block(this@mapNotNull))
    }.toList().filterNotNull()

