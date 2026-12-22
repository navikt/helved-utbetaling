package peisschtappern

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.Serializable
import libs.jdbc.Dao
import libs.jdbc.concurrency.connection
import libs.jdbc.map
import libs.utils.logger
import libs.utils.Log
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

private val daoLog = logger("dao")
private const val STREAM_FETCH_SIZE = 100

enum class Table {
    avstemming,
    oppdrag,
    dryrun_aap,
    dryrun_tp,
    dryrun_ts,
    dryrun_dp,
    dryrun_valp,
    dryrun_historisk,
    simuleringer,
    utbetalinger,
    saker,
    aap,
    status,
    pending_utbetalinger,
    aapIntern,
    dpIntern,
    dp,
    tsIntern,
    tpIntern,
    tp,
    ts,
    historisk,
    historiskIntern,
    valp,
    valpIntern,
}

@Serializable
data class Header(
    val key: String,
    val value: String?,
) {
    companion object {
        fun fromString(str: String): Header {
            Log.debug("trying to split '$str' on ':'")
            val parts = str.split(":", limit = 2)
            return Header(parts[0], parts.getOrNull(1))
        }
    }
}

@Serializable
data class Daos(
    val version: String,
    val topic_name: String,
    val key: String,
    val value: String?,
    val partition: Int,
    val offset: Long,
    val timestamp_ms: Long,
    val stream_time_ms: Long,
    val system_time_ms: Long,
    val trace_id: String?,
    val commit: String? = null,
    val sakId: String? = null,
    val fagsystem: String? = null,
    val status: String? = null,
    val headers: List<Header> = emptyList(),
) {
    companion object : Dao<Daos> {
        override val table = "PLACEHODLER"

        override fun from(rs: ResultSet) = Daos(
            version = rs.getString("version"),
            topic_name = rs.getString("topic_name"),
            key = rs.getString("record_key"),
            value = rs.getString("record_value"),
            partition = rs.getInt("record_partition"),
            offset = rs.getLong("record_offset"),
            timestamp_ms = rs.getLong("timestamp_ms"),
            stream_time_ms = rs.getLong("stream_time_ms"),
            system_time_ms = rs.getLong("system_time_ms"),
            trace_id = rs.getString("trace_id"),
            commit = rs.getString("commit"),
            sakId = rs.getString("sak_id"),
            fagsystem = rs.getString("fagsystem"),
            status = rs.getString("status"),
            headers = rs.getString("headers")
                ?.takeIf { it.isNotEmpty() }
                ?.split(Regex(",(?=\\w[\\w-]*:)"))
                ?.map(Header::fromString)
                ?: emptyList()
        )

        suspend fun find(key: String, table: Table, limit: Int = 1000): List<Daos> {
            val sql = """
                SELECT * FROM ${table.name} 
                WHERE record_key = ? 
                ORDER BY system_time_ms DESC 
                LIMIT $limit 
            """.trimIndent()

            return query(sql) { stmt ->
                stmt.setString(1, key)
            }
        }

        suspend fun findSingle(partition: Int, offset: Long, table: Table): Daos? {
            val sql = """
                SELECT * FROM ${table.name} 
                WHERE record_partition = ? AND record_offset = ? 
            """.trimIndent()

            return query(sql) { stmt ->
                stmt.setInt(1, partition)
                stmt.setLong(2, offset)
            }.singleOrNull()
        }

        suspend fun findSingle(partition: Int, offset: Long, table: Table, systemTime: Long): Daos? {
            val sql = """
                SELECT * FROM ${table.name} 
                WHERE record_partition = ? AND record_offset = ? AND system_time_ms = ? 
            """.trimIndent()

            return query(sql) { stmt ->
                stmt.setInt(1, partition)
                stmt.setLong(2, offset)
                stmt.setLong(3, systemTime)
            }.singleOrNull()
        }

        suspend fun findOppdragWithMissingStatus(
            fom: Long? = null,
            tom: Long? = null,
            nowMs: Long = System.currentTimeMillis(),
            thresholdMs: Long = 60 * 60 * 1000 // 1 time
        ): List<OppdragUtenKvittering> {
            val sql = """
                SELECT
                    o.record_key, 
                    o.system_time_ms,
                    o.trace_id,
                    o.sak_id,
                    o.fagsystem
                FROM oppdrag o
                WHERE (? IS NULL OR o.system_time_ms > ?)
                  AND (? IS NULL OR o.system_time_ms < ?)
                  AND o.system_time_ms <= ? - ?
                  
                  AND NOT EXISTS (
                      SELECT 1
                      FROM status s
                      WHERE s.record_key = o.record_key
                  )
                  AND (
                      o.trace_id IS NULL
                      OR NOT EXISTS (
                          SELECT 1
                          FROM status s
                          WHERE s.trace_id = o.trace_id
                      )
                  )
                ORDER BY o.system_time_ms;
            """.trimIndent()

            return currentCoroutineContext().connection.prepareStatement(sql).use { stmt ->
                var i = 1
                stmt.setObject(i++, fom, Types.BIGINT)
                stmt.setObject(i++, fom, Types.BIGINT)
                stmt.setObject(i++, tom, Types.BIGINT)
                stmt.setObject(i++, tom, Types.BIGINT)
                stmt.setLong(i++, nowMs)
                stmt.setLong(i, thresholdMs)

                Log.debug(sql, stmt.toString(), daoLog)
                stmt.executeQuery().use { rs ->
                    rs.map {
                        OppdragUtenKvittering(
                            key = it.getString("record_key"),
                            trace_id = it.getString("trace_id"),
                            fagsystem = it.getString("fagsystem"),
                            sakId = it.getString("sak_id"),
                            system_time_ms = it.getLong("system_time_ms"),
                        )
                    }
                }
            }
        }

        suspend fun feiletUtbetalinger(fom: Long, tom: Long): List<Daos> {
            val sql = """
                SELECT status.*
                FROM status
                WHERE status.status = 'FEILET'
                    AND status.system_time_ms > ?
                    AND status.system_time_ms < ?
                    AND status.record_value NOT LIKE '%simulering stengt%'
            """.trimIndent()

            return currentCoroutineContext().connection.prepareStatement(sql).use { stmt ->
                stmt.setLong(1, fom)
                stmt.setLong(2, tom)

                Log.debug(sql, stmt.toString(), daoLog)
                stmt.executeQuery().use { it.map(::from) }
            }
        }

        suspend fun korrigerteFeiletUtbetalinger(since: Long): List<Dashboard.KorrigertFeiletUtbetaling> {
            val sql = """
                SELECT topic_name, record_key, reason, registered_at
                FROM korrigerte_feilet_utbetalinger
                WHERE registered_at > ?
            """.trimIndent()

            return currentCoroutineContext().connection.prepareStatement(sql).use { stmt ->
                stmt.setLong(1, since)
                stmt.executeQuery().use { rs ->
                    rs.map {
                        Dashboard.KorrigertFeiletUtbetaling(
                            topic = it.getString("topic_name"),
                            key = it.getString("record_key"),
                            reason = it.getString("reason"),
                            registeredAt = it.getLong("registered_at"),
                        )
                    }
                }
            }
        }

        suspend fun korrigerFeiletUtbetaling(
            topic: String,
            key: String,
            reason: String,
            registeredAt: Long
        ) {
            val sql = """
                INSERT INTO korrigerte_feilet_utbetalinger (topic_name, record_key, reason, registered_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (topic_name, record_key) DO UPDATE
                SET reason = EXCLUDED.reason,
                    registered_at = EXCLUDED.registered_at
            """.trimIndent()

            currentCoroutineContext().connection.prepareStatement(sql).use { stmt ->
                stmt.setString(1, topic)
                stmt.setString(2, key)
                stmt.setString(3, reason)
                stmt.setLong(4, registeredAt)
                stmt.executeUpdate()
            }
        }

        suspend fun forEachStatus(status: String, fom: Long, tom: Long, block: (Daos) -> Unit) {
            val sql = """
                SELECT
                    s.version,
                    s.topic_name,
                    s.record_key,
                    s.record_value,
                    s.record_partition,
                    s.record_offset,
                    s.timestamp_ms,
                    s.stream_time_ms,
                    s.system_time_ms,
                    s.trace_id,
                    s.commit,
                    o.sak_id,
                    s.fagsystem,
                    s.status,
                    s.headers
                FROM status s
                JOIN LATERAL (
                    SELECT sak_id
                    FROM oppdrag
                    WHERE record_key = s.record_key
                    ORDER BY system_time_ms DESC
                    LIMIT 1
                ) o ON true
                WHERE s.status = ?
                    AND s.system_time_ms > ?
                    AND s.system_time_ms < ?
                ORDER BY s.system_time_ms
            """.trimIndent()

            stream(sql, bind = { stmt ->
                stmt.setString(1, status)
                stmt.setLong(2, fom)
                stmt.setLong(3, tom)
            }) { rs -> block(from(rs)) }
        }

        suspend fun forEachUtbetalingMedForrigePending(fom: Long, tom: Long, block: (UtbetalingMedPending) -> Unit) {
            val sql = """
                SELECT u.sak_id, u.fagsystem, u.record_value AS utbetaling, p.record_value AS pending
                FROM utbetalinger u
                JOIN LATERAL (
                    SELECT record_value
                    FROM pending_utbetalinger
                    WHERE try_jsonb_get_text(record_value, 'uid') = try_jsonb_get_text(u.record_value, 'uid')
                        AND system_time_ms < u.system_time_ms
                    ORDER BY system_time_ms DESC
                    LIMIT 1
                ) p ON true
                WHERE u.system_time_ms > ?
                    AND u.system_time_ms < ?
                ORDER BY u.system_time_ms
            """.trimIndent()

            stream(sql, bind = { stmt ->
                stmt.setLong(1, fom)
                stmt.setLong(2, tom)
            }) { rs ->
                block(
                    UtbetalingMedPending(
                        sakId = rs.getString("sak_id"),
                        fagsystem = rs.getString("fagsystem"),
                        utbetaling = rs.getString("utbetaling"),
                        pending = rs.getString("pending"),
                    )
                )
            }
        }

        suspend fun forEachAvstemming(fom: Long, tom: Long, block: (String) -> Unit) {
            val sql = """
                SELECT record_value
                FROM avstemming
                WHERE system_time_ms >= ? AND system_time_ms <= ?
                    AND record_value IS NOT NULL
                ORDER BY system_time_ms DESC
            """.trimIndent()

            stream(sql, bind = { stmt ->
                stmt.setLong(1, fom)
                stmt.setLong(2, tom)
            }) { rs -> block(rs.getString("record_value")) }
        }

        private suspend fun stream(sql: String, bind: (PreparedStatement) -> Unit, block: (ResultSet) -> Unit) {
            currentCoroutineContext().connection.prepareStatement(sql).use { stmt ->
                stmt.fetchSize = STREAM_FETCH_SIZE
                bind(stmt)
                Log.debug(sql, stmt.toString(), daoLog)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) block(rs)
                }
            }
        }

        suspend fun messages(channels: List<Channel>, fom: Long? = null, tom: Long? = null, status: String? = null): List<Daos> {
            val sql = """
                WITH unified AS (${
                channels.joinToString(" UNION ALL ") { channel ->
                    """
                    SELECT 
                        version,
                        topic_name, 
                        record_key, 
                        record_value,
                        record_partition,
                        record_offset,
                        timestamp_ms,
                        stream_time_ms,
                        system_time_ms,
                        trace_id,
                        commit,
                        sak_id,
                        fagsystem,
                        status,
                        headers
                    FROM ${channel.table.name}
                    """.trimIndent()
                    }
                })
                SELECT * FROM unified
                WHERE (? IS NULL OR system_time_ms > ?)
                    AND (? IS NULL OR system_time_ms < ?)
                    AND (? IS NULL OR status = ?)
            """.trimIndent()

            return currentCoroutineContext().connection.prepareStatement(sql).use { stmt ->
                var i = 0
                stmt.setObject(++i, fom, Types.BIGINT)
                stmt.setObject(++i, fom, Types.BIGINT)
                stmt.setObject(++i, tom, Types.BIGINT)
                stmt.setObject(++i, tom, Types.BIGINT)
                stmt.setObject(++i, status, Types.VARCHAR)
                stmt.setObject(++i, status, Types.VARCHAR)

                Log.debug(sql, stmt.toString(), daoLog)
                stmt.executeQuery().use { it.map(::from) }
            }
        }

        suspend fun pagedMessages(
            channels: List<Channel>,
            page: Int,
            pageSize: Int,
            key: String? = null,
            includeValues: List<String>? = null,
            excludeValues: List<String>? = null,
            fom: Long? = null,
            tom: Long? = null,
            fagsystem: List<String>? = null,
            traceId: String? = null,
            status: List<String>? = null,
            manueltEndret: Boolean? = null,
            orderBy: String? = null,
            direction: String,
        ): Page {
            val orderClause = if (orderBy != null) {
                "ORDER BY $orderBy $direction, topic_name $direction, id $direction"
            } else ""
            val sql = """
                WITH unified AS (${channels.joinToString(" UNION ALL ") { channel -> """
                    SELECT 
                        '${channel.table.name}'::text AS source_table,
                        id,
                        version,
                        topic_name, 
                        record_key, 
                        record_value,
                        record_partition,
                        record_offset,
                        timestamp_ms,
                        stream_time_ms,
                        system_time_ms,
                        trace_id,
                        commit,
                        sak_id,
                        fagsystem,
                        status,
                        headers
                    FROM ${channel.table.name}
                """.trimIndent() }})
                SELECT source_table, id, count(*) OVER () AS total FROM unified
                WHERE (?::text IS NULL OR record_key ILIKE ?)
                    AND ( ?::text[] IS NULL OR EXISTS (
                        SELECT 1 FROM unnest(?::text[]) v
                        WHERE unified.record_value ILIKE '%' || v || '%'
                    ))
                    AND ( ?::text[] IS NULL OR NOT EXISTS (
                        SELECT 1 FROM unnest(?::text[]) v
                        WHERE unified.record_value ILIKE '%' || v || '%'
                    ))
                    AND ( ?::text[] IS NULL OR EXISTS (
                        SELECT 1 FROM unnest(?::text[]) v
                        WHERE unified.status ILIKE v
                    ))
                    AND ( ?::text[] IS NULL OR EXISTS (
                        SELECT 1 FROM unnest(?::text[]) v
                        WHERE unified.fagsystem ILIKE v
                    ))
                    AND (? IS NULL OR system_time_ms > ?)
                    AND (? IS NULL OR system_time_ms < ?)
                    AND (? IS NULL OR trace_id = ?)
                    AND (?::boolean IS NULL OR (headers ILIKE '%manuelt-endret:true%') = ?)
                $orderClause
                LIMIT ? OFFSET ?
            """.trimIndent()

            return currentCoroutineContext().connection.prepareStatement(sql).use { stmt ->
                var i = 1
                val includeArray = includeValues?.let { currentCoroutineContext().connection.createArrayOf("text", it.toTypedArray()) }
                val excludeArray = excludeValues?.let { currentCoroutineContext().connection.createArrayOf("text", it.toTypedArray()) }
                val statusArray = status?.let { currentCoroutineContext().connection.createArrayOf("text", it.toTypedArray()) }
                val fagsystemArray = fagsystem?.let { currentCoroutineContext().connection.createArrayOf("text", it.toTypedArray()) }
                stmt.setObject(i++, key, Types.VARCHAR)
                stmt.setObject(i++, key, Types.VARCHAR)
                stmt.setObject(i++, includeArray, Types.ARRAY)
                stmt.setObject(i++, includeArray, Types.ARRAY)
                stmt.setObject(i++, excludeArray, Types.ARRAY)
                stmt.setObject(i++, excludeArray, Types.ARRAY)
                stmt.setObject(i++, statusArray, Types.ARRAY)
                stmt.setObject(i++, statusArray, Types.ARRAY)
                stmt.setObject(i++, fagsystemArray, Types.ARRAY)
                stmt.setObject(i++, fagsystemArray, Types.ARRAY)
                stmt.setObject(i++, fom, Types.BIGINT)
                stmt.setObject(i++, fom, Types.BIGINT)
                stmt.setObject(i++, tom, Types.BIGINT)
                stmt.setObject(i++, tom, Types.BIGINT)
                stmt.setObject(i++, traceId, Types.VARCHAR)
                stmt.setObject(i++, traceId, Types.VARCHAR)
                stmt.setObject(i++, manueltEndret, Types.BOOLEAN)
                stmt.setObject(i++, manueltEndret, Types.BOOLEAN)
                stmt.setInt(i++, pageSize)
                stmt.setInt(i, (page - 1) * pageSize)
                Log.debug(sql, stmt.toString(), daoLog)
                stmt.executeQuery().use { rs ->
                    var total: Int? = null

                    val refs = rs.map { r ->
                        if (total == null) total = r.getInt("total")
                        r.getString("source_table") to r.getLong("id")
                    }

                    Page(items = findByIds(refs), total = total ?: 0)
                }
            }
        }

        private suspend fun findByIds(refs: List<Pair<String, Long>>): List<Daos> {
            val rows = refs.groupBy({ it.first }, { it.second }).flatMap { (table, ids) ->
                val sql = "SELECT * FROM $table WHERE id = ANY (?)"
                currentCoroutineContext().connection.prepareStatement(sql).use { stmt ->
                    stmt.setArray(1, stmt.connection.createArrayOf("bigint", ids.toTypedArray()))
                    Log.debug(sql, stmt.toString(), daoLog)
                    stmt.executeQuery().use { rs -> rs.map { (table to it.getLong("id")) to from(it) } }
                }
            }.toMap()

            return refs.mapNotNull(rows::get)
        }

        suspend fun findOppdrag(sakId: String, fagsystem: String): List<Daos> {
            val sql = """
                SELECT * 
                FROM oppdrag 
                WHERE sak_id = ? AND fagsystem = ?
            """.trimIndent()

            return query(sql) { stmt ->
                stmt.setString(1, sakId)
                stmt.setString(2, fagsystem)
            }
        }

        suspend fun findByKeys(table: Table, keys: List<String>): List<Daos> {
            val sql = """
                SELECT *
                FROM ${table.name}
                WHERE record_key = ANY (?);
            """.trimIndent()

            return query(sql) { stmt ->
                val array = stmt.connection.createArrayOf("text", keys.toTypedArray())
                stmt.setArray(1, array)
            }
        }

        suspend fun findUtbetalinger(sakId: String, fagsystem: String): List<Daos> {
            val sql = """
                SELECT * 
                FROM utbetalinger 
                WHERE sak_id = ? AND fagsystem = ?
            """.trimIndent()

            return query(sql) { stmt ->
                stmt.setString(1, sakId)
                stmt.setString(2, fagsystem)
            }
        }

        suspend fun findPendingUtbetalinger(sakId: String, fagsystem: String): List<Daos> {
            val sql = """
                SELECT * 
                FROM pending_utbetalinger 
                WHERE sak_id = ? AND fagsystem = ?
            """.trimIndent()

            return query(sql) { stmt ->
                stmt.setString(1, sakId)
                stmt.setString(2, fagsystem)
            }
        }

        suspend fun findKeys(sakId: String, table: Table?, internalTable: Table): List<String> {
            val tables = listOfNotNull(table, internalTable)
            val sql = tables.joinToString(" UNION ") {
                """
                    SELECT record_key
                    FROM ${it.name}
                    WHERE sak_id = ?
                """.trimIndent()
            }

            return query(sql, { it.getString("record_key") }) { stmt ->
                tables.indices.forEach { i ->
                    stmt.setString(i + 1, sakId)
                }
            }.filterNotNull()
        }

        suspend fun findUtbetalinger(sakId: String, table: Table): List<Daos> {
            val sql = """
                SELECT *
                FROM ${table.name}
                WHERE sak_id = ?
            """.trimIndent()

            return query(sql) { stmt ->
                stmt.setString(1, sakId)
            }
        }

        suspend fun findSimuleringer(sakId: String, fagsystem: String): List<Daos> {
            val sql = """
                SELECT *
                FROM simuleringer
                WHERE sak_id = ? AND fagsystem = ?
            """.trimIndent()

            return query(sql) { stmt ->
                stmt.setString(1, sakId)
                stmt.setString(2, fagsystem)
            }
        }

        suspend fun findSaker(sakId: String, fagsystem: String): List<Daos> {
            val sql = """
                SELECT *
                FROM saker
                WHERE sak_id = ? AND fagsystem = ?;
            """.trimIndent()

            return query(sql) { stmt ->
                stmt.setString(1, sakId)
                stmt.setString(2, fagsystem)
            }
        }

        suspend fun findAvstemmingsgrunnlag(
            fom: LocalDateTime,
            tom: LocalDateTime,
            registrertTom: Long
        ): List<Pair<String, LocalDateTime>> {
            val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd-HH.mm.ss.SSSSSS")
            val sql = """
                SELECT DISTINCT btrim(fagsystem) AS fagsystem, nokkel_avstemming
                FROM oppdrag
                WHERE nokkel_avstemming >= ? AND nokkel_avstemming <= ?
                    AND system_time_ms <= ?
            """.trimIndent()
            return query(sql, mapper = { rs ->
                rs.getString("fagsystem") to LocalDateTime.parse(rs.getString("nokkel_avstemming"), formatter)
            }) { stmt ->
                stmt.setString(1, fom.format(formatter))
                stmt.setString(2, tom.format(formatter))
                stmt.setLong(3, registrertTom)
            }.filterNotNull()
        }

        suspend fun findAvstemminger(fom: Long, tom: Long): List<Daos> {
            val sql = """
                SELECT *
                FROM avstemming
                WHERE system_time_ms >= ? AND system_time_ms <= ?
                ORDER BY system_time_ms DESC
            """.trimIndent()

            return query(sql) { stmt ->
                stmt.setLong(1, fom)
                stmt.setLong(2, tom)
            }
        }
    }

    suspend fun insert(table: Table): Int {
        val sql = """
            INSERT INTO ${table.name} (
                version,
                topic_name,
                record_key,
                record_value,
                record_partition,
                record_offset,
                timestamp_ms,
                stream_time_ms,
                system_time_ms,
                trace_id,
                commit,
                headers
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()

        return update(sql) { stmt ->
            stmt.setString(1, version)
            stmt.setString(2, topic_name)
            stmt.setString(3, key)
            stmt.setString(4, value)
            stmt.setObject(5, partition)
            stmt.setObject(6, offset)
            stmt.setObject(7, timestamp_ms)
            stmt.setObject(8, stream_time_ms)
            stmt.setObject(9, system_time_ms)
            stmt.setObject(10, trace_id)
            stmt.setObject(11, commit)
            stmt.setObject(12, headers.joinToString(",") { "${it.key}:${it.value}" })
        }
    }
}
