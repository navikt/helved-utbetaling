package utsjekk.utbetaling

import libs.jdbc.*
import libs.utils.*
import libs.kotlinx.KotlinxJson
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.LocalDateTime
import java.util.UUID

enum class DatabaseError {
    Conflict,
    Unknown,
}

suspend fun <T> tryResult(block: suspend () -> T): Result<T, Throwable> {
    return Result.catch { block() }
}

data class UtbetalingDao(
    val data: Utbetaling,
    val status: Status = Status.IKKE_PÅBEGYNT,
    val stønad: Stønadstype = data.stønad,
    val created_at: LocalDateTime = LocalDateTime.now(),
    val updated_at: LocalDateTime = created_at,
    val deleted_at: LocalDateTime? = null,
    val migrated_at: LocalDateTime? = null,
) {
    companion object : Dao<UtbetalingDao> {
        override val table = "utbetaling"

        override fun from(rs: ResultSet) = UtbetalingDao(
            data = KotlinxJson.decodeFromString(rs.getString("data")),
            stønad = rs.getString("stønad").let(Stønadstype::valueOf),
            status = rs.getString("status").let(Status::valueOf),
            created_at = rs.getTimestamp("created_at").toLocalDateTime(),
            updated_at = rs.getTimestamp("updated_at").toLocalDateTime(),
            deleted_at = rs.getTimestamp("deleted_at")?.toLocalDateTime(),
            migrated_at = rs.getTimestamp("migrated_at")?.toLocalDateTime(),
        )

        suspend fun findOrNull(id: UtbetalingId, history: Boolean = false): UtbetalingDao? {
            val sql = """
                SELECT * FROM $table
                WHERE utbetaling_id = ?
                ORDER BY created_at DESC
                LIMIT 1
            """.trimIndent()

            return query(sql) { stmt -> stmt.setObject(1, id.id) }
                .singleOrNull { it.deleted_at == null || history }
        }

        suspend fun findLastOk(id: UtbetalingId): UtbetalingDao? {
            val sql = """
                SELECT * FROM $table
                WHERE utbetaling_id = ?
                AND status = 'OK'
                ORDER BY created_at DESC
                LIMIT 1
            """.trimIndent()

            return query(sql) { stmt -> stmt.setObject(1, id.id) }
                .singleOrNull()
        }

        suspend fun find(sakId: SakId, history: Boolean = false): List<UtbetalingDao> {
            val sql = """
                SELECT * FROM $table
                WHERE sak_id = ?
            """.trimIndent()

            return query(sql) { stmt -> stmt.setObject(1, sakId.id) }
                .filter { it.deleted_at == null || history }
        }

        /**
         * En sak regnes som migrert dersom minst én utbetaling (inkl. historikk) for samme fagsystem er migrert.
         */
        suspend fun isMigrated(sakId: SakId, stønad: Stønadstype): Boolean =
            find(sakId, history = true).any {
                it.migrated_at != null && it.stønad.asFagsystemStr() == stønad.asFagsystemStr()
            }

        /**
         * Markerer alle rader (inkl. historikk) for en utbetaling som migrert.
         * En migrert utbetaling skal ikke lenger kunne endres via REST-APIet.
         * Låser radene, så samtidige kall venter.
         * @return false om utbetalingen allerede er migrert
         */
        suspend fun markMigrated(id: UtbetalingId): Boolean {
            val sql = """
                UPDATE $table
                SET migrated_at = ?
                WHERE utbetaling_id = ?
                  AND migrated_at IS NULL
            """.trimIndent()

            return update(sql) { stmt ->
                stmt.setTimestamp(1, Timestamp.valueOf(LocalDateTime.now()))
                stmt.setObject(2, id.id)
            } > 0
        }
    }

    suspend fun insert(id: UtbetalingId): Result<Unit, DatabaseError> {
        val sql = """
            INSERT INTO $table (
                id,
                utbetaling_id,
                sak_id, 
                behandling_id, 
                personident, 
                stønad,
                created_at,
                updated_at,
                data,
                status
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)
        """.trimIndent()

        return tryResult {
            update(sql) { stmt -> 
                stmt.setObject(1, UUID.randomUUID())
                stmt.setObject(2, id.id)
                stmt.setString(3, data.sakId.id)
                stmt.setString(4, data.behandlingId.id)
                stmt.setString(5, data.personident.ident)
                stmt.setString(6, data.stønad.name)
                stmt.setTimestamp(7, Timestamp.valueOf(created_at))
                stmt.setTimestamp(8, Timestamp.valueOf(updated_at))
                stmt.setString(9, KotlinxJson.encodeToString(data))
                stmt.setString(10, status.name)
            }
        }.map { Unit }
            .mapErr { DatabaseError.Unknown }
    }

    suspend fun update(id: UtbetalingId): Result<Unit, DatabaseError> {
        // inner most select is used to get the latest utbetaling for a given utbetaling_id
        val sql = """
            UPDATE $table
            SET updated_at = ?, status = ?
            WHERE utbetaling_id = ? AND id IN (
                SELECT id 
                FROM $table
                WHERE utbetaling_id = ?
                ORDER BY created_at DESC
                LIMIT 1
            )
            AND (deleted_at IS NULL OR status = 'FEILET_MOT_OPPDRAG')
        """.trimIndent()

        return tryResult {
            update(sql) { stmt -> 
                stmt.setTimestamp(1, Timestamp.valueOf(LocalDateTime.now()))
                stmt.setString(2, status.name)
                stmt.setObject(3, id.id)
                stmt.setObject(4, id.id)
            }
        }.map { Unit }
            .mapErr { DatabaseError.Unknown }
    }

    /**
     * Vi ønsker å markerer utbetalingen (inkl all historikk) som deleted 
     * slik at det gjenspeiler opphøret hos PO Utbetaling.
     */
    suspend fun delete(id: UtbetalingId): Result<Unit, DatabaseError> {
        val sql = """
            UPDATE $table
            SET deleted_at = ?
            WHERE utbetaling_id = ?
        """.trimIndent()

        return tryResult {
            update(sql) { stmt -> 
                stmt.setTimestamp(1, Timestamp.valueOf(LocalDateTime.now()))
                stmt.setObject(2, id.id)
            }
        }.map { Unit }
            .mapErr { DatabaseError.Unknown }
    }
}
