package migrer

import models.*
import libs.utils.Log
import kotlinx.serialization.Serializable
import java.time.Instant

class Service(private val client: PeisClient) {
    private val pod = System.getenv("HOSTNAME") ?: "unknown"
    private val startedAt = Instant.now().toString()
    private var uids: Map<UtbetalingId, UtbetalingId> = emptyMap()
    private var blockedSaker: Set<SakId> = emptySet()
    private var conflicts = 0
    private val encountered = mutableSetOf<UtbetalingId>()
    private val prepared = mutableSetOf<UtbetalingId>()
    private val skipped = mutableSetOf<UtbetalingId>()
    private val missing = mutableSetOf<UtbetalingId>()
    private var processed = 0

    @Synchronized
    fun loadUids() {
        val candidates = mutableMapOf<UtbetalingId, MutableSet<Mapping>>()
        client.fetchDpMessages { dto ->
            dto.utbetalinger.filter { it.utbetaltBeløp > 0u }.forEach { dag ->
                val stønad = dag.stønadstype()
                val old = oldDpUId(dto.sakId, dag.meldeperiode, stønad)
                val new = newDpUId(dto.sakId, dag.meldeperiode, stønad)
                candidates.getOrPut(old) { mutableSetOf() }
                    .add(Mapping(SakId(dto.sakId), dag.meldeperiode, stønad, new))
            }
        }
        val collisions = candidates.filterValues { it.size > 1 }
        conflicts = collisions.size
        blockedSaker = collisions.values.flatten().map { it.sakId }.toSet()
        collisions.forEach { (old, replacements) ->
            Log.error("UID migration conflict; affected saker will be skipped", "old=$old, candidates=$replacements")
        }
        uids = candidates.filterValues { mappings -> mappings.none { it.sakId in blockedSaker } }
            .mapValues { (_, mappings) -> mappings.single().newUid }
        logSummary()
    }

    @Synchronized
    fun getNewUId(dto: Utbetaling): UtbetalingId? {
        processed++
        encountered.add(dto.uid)
        val newUid = when {
            dto.sakId in blockedSaker -> {
                skipped.add(dto.uid)
                null
            }
            dto.uid !in uids -> {
                if (missing.add(dto.uid)) {
                    Log.error("UID migration mapping missing; payment skipped", "old=${dto.uid}, sakId=${dto.sakId}")
                }
                null
            }
            else -> uids.getValue(dto.uid).also { prepared.add(dto.uid) }
        }
        if (processed % 1000 == 0) logSummary()
        return newUid
    }

    @Synchronized
    fun snapshot(): MigrationSummary = MigrationSummary(
        pod = pod,
        startedAt = startedAt,
        recordsProcessed = processed,
        conflictingOldUids = conflicts,
        blockedSaker = blockedSaker.size,
        eligibleOldUids = uids.keys.map { it.toString() }.sorted(),
        encounteredOldUids = encountered.map { it.toString() }.sorted(),
        preparedOldUids = prepared.map { it.toString() }.sorted(),
        skippedOldUids = skipped.map { it.toString() }.sorted(),
        missingMappingOldUids = missing.map { it.toString() }.sorted(),
        remainingOldUids = (uids.keys - encountered).map { it.toString() }.sorted()
    )

    @Synchronized
    fun summary(): String = """
        UID migration
        =============
        Pod: $pod
        Started at: $startedAt
        Eligible mappings: ${uids.size}
        Conflicting old UIDs: $conflicts
        Blocked saker: ${blockedSaker.size}

        This pod, since startup (not commit confirmation)
        Records processed: $processed
        Unique UIDs encountered: ${encountered.size}
        Unique UIDs prepared: ${prepared.size}
        Unique UIDs skipped due to conflicts: ${skipped.size}
        Unique UIDs missing a mapping: ${missing.size}

        Eligible UIDs not encountered by this pod: ${(uids.keys - encountered).size}
        Combine all pod exports before identifying globally missing UIDs.
    """.trimIndent()

    fun logSummary() {
        Log.info(summary())
    }
}

@Serializable
data class MigrationSummary(
    val pod: String,
    val startedAt: String,
    val recordsProcessed: Int,
    val conflictingOldUids: Int,
    val blockedSaker: Int,
    val eligibleOldUids: List<String>,
    val encounteredOldUids: List<String>,
    val preparedOldUids: List<String>,
    val skippedOldUids: List<String>,
    val missingMappingOldUids: List<String>,
    val remainingOldUids: List<String>,
    val scope: String = "This pod since startup; prepared UIDs are not commit confirmation"
)

private data class Mapping(
    val sakId: SakId,
    val meldeperiode: String,
    val stønad: StønadTypeDagpenger,
    val newUid: UtbetalingId
)
