package abetal

import abetal.SakSperre.globalStatusStore
import libs.kafka.*
import libs.kafka.processor.EnrichMetadataProcessor
import libs.kafka.processor.Processor
import libs.kafka.stream.MappedStream
import libs.utils.appLog
import libs.utils.intoUids
import libs.utils.sha256
import libs.xml.XMLMapper
import models.*
import no.nav.system.os.tjenester.simulerfpservice.simulerfpservicegrensesnitt.SimulerBeregningRequest
import no.trygdeetaten.skjema.oppdrag.Oppdrag
import kotlinx.serialization.Serializable
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlin.math.floor
import kotlin.math.ln

const val FS_KEY = "fagsystem"
const val ORIGINAL_KEY = "original-key"

object Topics {
    val dp = Topic("teamdagpenger.utbetaling.v1", bytes())
    val aap = Topic("aap.utbetaling.v1", bytes())
    val ts = Topic("tilleggsstonader.utbetaling.v1", bytes())
    val historisk = Topic("historisk.utbetaling.v1", bytes())
    val valp = Topic("team-mulighetsrommet.tilskudd.utbetaling-v1", bytes())
    val tp = Topic("tpts.utbetaling-v1", bytes())

    val utbetalinger = Topic("helved.utbetalinger.v1", json<Utbetaling>())
    val oppdrag = Topic("helved.oppdrag.v1", xml<Oppdrag>())
    val simulering = Topic("helved.simuleringer.v1", jaxb<SimulerBeregningRequest>())
    val status = Topic("helved.status.v1", json<StatusReply>())
    val saker = Topic("helved.saker.v1", jsonjsonSet<SakKey, UtbetalingId>())
    val pendingUtbetalinger = Topic("helved.pending-utbetalinger.v1", json<Utbetaling>())
    val dpIntern = Topic("helved.utbetalinger-dp.v1", bytes())
    val aapIntern = Topic("helved.utbetalinger-aap.v1", bytes())
    val tsIntern = Topic("helved.utbetalinger-ts.v1", bytes())
    val historiskIntern = Topic("helved.utbetalinger-historisk.v1", bytes())
    val valpIntern = Topic("helved.utbetalinger-valp.v1", bytes())
    val tpIntern = Topic("helved.utbetalinger-tp.v1", bytes())
    val dryrunAap = Topic("helved.dryrun-aap.v1", json<Simulering>())
    val dryrunDp = Topic("helved.dryrun-dp.v1", json<Simulering>())
    val dryrunTs = Topic("helved.dryrun-ts.v1", json<Simulering>())
    val dryrunTp = Topic("helved.dryrun-tp.v1", json<Simulering>())
    val retryOppdrag = Topic("helved.retry-oppdrag.v1", xml<Oppdrag>())
    val dryrunValp = Topic("helved.dryrun-valp.v1", json<Simulering>())
    val dryrunHistorisk = Topic("helved.dryrun-historisk.v1", json<Simulering>())
}

object Tables {
    val utbetalinger = Table(Topics.utbetalinger, stateStoreName = "${Topics.utbetalinger.name}-state-store-v4")
    val pendingUtbetalinger = Table(Topics.pendingUtbetalinger, stateStoreName = "${Topics.pendingUtbetalinger.name}-state-store-v4")
    val saker = Table(Topics.saker)
}

object Stores {
    val utbetalinger = Store(Tables.utbetalinger)
}

fun createTopology(kafka: Streams): Topology = topology {
    globalKTable(Tables.utbetalinger)
    val pendingUtbetalinger = consume(Tables.pendingUtbetalinger)
    val saker = consume(Tables.saker)
    dpStream(saker, kafka)
    aapStream(saker, kafka)
    tsStream(saker, kafka)
    tpStream(saker, kafka)
    historiskStream(saker, kafka)
    valpStream(saker, kafka)
    successfulUtbetalingStream(pendingUtbetalinger)
    // Må legges til sist for å ikke forskyve sub-topology-id-ene (task-id) til eksisterende strømmer
    globalStatusStore()
}

@Serializable
data class AapTuple(val key: String, val value: AapUtbetaling)
@Serializable
data class DpTuple(val key: String, val value: DpUtbetaling)
@Serializable
data class TsTuple(
    val transactionId: String?, // FIXME: denne kan kanskje fjernes nå 
    val dto: TsDto?,            // FIXME: denne kan kanskje fjernes nå
    val key: String?,
    val value: TsDto?
)

@Serializable
data class HistoriskTuple(val key: String, val value: HistoriskUtbetaling)
@Serializable
data class TpTuple(val key: String, val value: TpUtbetaling)
@Serializable
data class ValpTuple(val key: String, val value: ValpUtbetaling)

/**
 * Dagpenger sender hele saken sin hver gang, som inneholder en eller fler meldeperioder.
 * Hos oss er en meldeperiode for en stønadstype = en utbetaling. 
 * Dvs at fler stønadstyper innenfor en meldeperiode blir til forskjellige utbetalinger.
 * Alle utbetalingene blir så transformert til Oppdrag eller Simulering (dryrun).
 * Fordi en utbetaling blir til ett oppdrag/simulering blir oppdrag/simulering akkumulert til ett.
 * Aggregatet som nå er ett oppdrag/simulering blir sendt til Oppdrag UR.
 * Alle utbetalingene som ligger i oppdraget/simuleringen legges på pending-utbetalinger. 
 * Ved suksess flyttes pending-utbetalinger til utbetalinger, 
 */
fun Topology.dpStream(
    saker: KTable<SakKey, Set<UtbetalingId>>,
    kafka: Streams,
) {
    consume(Topics.dp)
        .repartition(Topics.dp, 3, "from-${Topics.dp.name}")
        .merge(consume(Topics.dpIntern))
        .map { key, payload -> DpTuple(key, deserialize<DpUtbetaling>(Topics.dp.name, payload)) }
        .includeHeader(ORIGINAL_KEY) { it.key }
        .rekey { (_, dp) -> SakKey(SakId(dp.sakId), Fagsystem.DAGPENGER) }
        .leftJoin(Serde.json(), Serde.json(), saker, "dptuple-leftjoin-saker")
        .peek { key, _, saker -> kafkaLog.info("joined with saker on key:$key. Uids: $saker") }
        .includeHeader(FS_KEY) { Fagsystem.DAGPENGER.name }
        .processor(SakSperre.processor(Fagsystem.DAGPENGER, { it.key }, { it.value.dryrun }))
        .branch(Guard::ifNoMeldeperiode, Guard::replyOk)
        .default {
            this
                .map { _, (req, uids) -> DpDto.splitToDomain(req.key, req.value, uids) }
                .rekey { _, dtos -> dtos.first().originalKey }
                .map { _, utbetalinger ->
                    require(utbetalinger.all { it.dryrun } || utbetalinger.none { it.dryrun }) {
                        "Kan ikke blande dryrun og ikke-dryrun utbetalinger"
                    }

                    if (utbetalinger.any { it.dryrun }) {
                        return@map Result.catch {
                            val store = kafka.getStore(Stores.utbetalinger)
                            val aggregate = utbetalinger.map { StreamsPair(it, store.getOrNull(it.uid.toString())) }
                            AggregateService.utledSimulering(aggregate)
                        }
                            .map(StreamResult::SimuleringOk)
                            .getOrElse(StreamResult::SimuleringError)
                    }

                    Result.catch {
                        val store = kafka.getStore(Stores.utbetalinger)
                        val aggregate = utbetalinger.map { StreamsPair(it, store.getOrNull(it.uid.toString())) }
                        AggregateService.utledOppdrag(aggregate)
                    }
                        .map(StreamResult::OppdragOk)
                        .getOrElse(StreamResult::OppdragError)
                }
                .branch({ it is StreamResult.OppdragError }, ::replyOppdragError)
                .branch({ it is StreamResult.SimuleringError }) { replySimuleringError(Fagsystem.DAGPENGER, this) }
                .branch({ it is StreamResult.OppdragOk }, ::replyOppdragOk)
                .branch({ it is StreamResult.SimuleringOk }) { replySimuleringOk(Fagsystem.DAGPENGER, this) }
        }
}

fun Topology.aapStream(
    saker: KTable<SakKey, Set<UtbetalingId>>,
    kafka: Streams,
) {
    consume(Topics.aap)
        .repartition(Topics.aap, 3, "from-${Topics.aap.name}")
        .merge(consume(Topics.aapIntern))
        .map { key, payload -> AapTuple(key, deserialize<AapUtbetaling>(Topics.aap.name, payload)) }
        .includeHeader(ORIGINAL_KEY) { it.key }
        .rekey { (_, aap) -> SakKey(SakId(aap.sakId), Fagsystem.AAP) }
        .leftJoin(Serde.json(), Serde.json(), saker, "aaptuple-leftjoin-saker")
        .peek { key, _, saker -> kafkaLog.info("joined with saker on key:$key. Uids: $saker") }
        .includeHeader(FS_KEY) { Fagsystem.AAP.name }
        .processor(SakSperre.processor(Fagsystem.AAP, { it.key }, { it.value.dryrun }))
        .branch(Guard::ifNoAapUtbetalinger, Guard::replyOkAap)
        .default {
            this.map { sakKey, (req, uids) -> AapDto.splitToDomain(sakKey.sakId, req.key, req.value, uids) }
                .rekey { _, dtos -> dtos.first().originalKey }
                .map { value ->
                    val store = kafka.getStore(Stores.utbetalinger)
                    val aggregate = value.map { StreamsPair(it, store.getOrNull(it.uid.toString())) }
                    require(value.all { it.dryrun } || value.none { it.dryrun }) {
                        "Kan ikke blande dryrun og ikke-dryrun utbetalinger"
                    }
                    if (value.any { it.dryrun }) {
                        return@map Result.catch { AggregateService.utledSimulering(aggregate) }
                            .map(StreamResult::SimuleringOk)
                            .getOrElse(StreamResult::SimuleringError)
                    }
                    Result.catch { AggregateService.utledOppdrag(aggregate) }
                        .map(StreamResult::OppdragOk)
                        .getOrElse(StreamResult::OppdragError)
                }
                .branch({ it is StreamResult.OppdragError }, ::replyOppdragError)
                .branch({ it is StreamResult.SimuleringError }) { replySimuleringError(Fagsystem.AAP, this) }
                .branch({ it is StreamResult.OppdragOk }, ::replyOppdragOk)
                .branch({ it is StreamResult.SimuleringOk }) { replySimuleringOk(Fagsystem.AAP, this) }
        }
}

fun Topology.tsStream(
    saker: KTable<SakKey, Set<UtbetalingId>>,
    kafka: Streams,
) {
    consume(Topics.ts)
        .repartition(Topics.ts, 3, "from-${Topics.ts.name}")
        .merge(consume(Topics.tsIntern))
        .map { key, payload -> TsTuple(null, null, key, deserialize<TsDto>(Topics.ts.name, payload)) }
        .includeHeader(ORIGINAL_KEY) { it.key ?: it.transactionId!! }
        .rekey { (_, dto, _, value) ->
            val ts = dto ?: value!!
            SakKey(SakId(ts.sakId), Fagsystem.TILLEGGSSTØNADER)
        }
        .leftJoin(Serde.json(), Serde.json(), saker, "tstuple-leftjoin-saker")
        .peek { key, _, saker -> kafkaLog.info("joined with saker on key:$key. Uids: $saker") }
        .includeHeader(FS_KEY) { Fagsystem.TILLEGGSSTØNADER.name }
        .processor(SakSperre.processor(Fagsystem.TILLEGGSSTØNADER, { it.key ?: it.transactionId!! }, { (it.value ?: it.dto)?.dryrun == true }))
        .rekey { tuple, _ -> tuple.key ?: tuple.transactionId!! }
        .branch(Guard::ifNoUtbetalinger, Guard::replyOkTs)
        .default {
            this
                .map { _, (req, uids) ->
                    val dto = req.value ?: req.dto!!
                    val key = req.key ?: req.transactionId!!
                    val utbetalinger = TsDto.toDomain(SakId(dto.sakId), key, dto, uids)
                    val store = kafka.getStore(Stores.utbetalinger)
                    val aggregate = utbetalinger.map { StreamsPair(it, store.getOrNull(it.uid.toString())) }
                    require(utbetalinger.all { it.dryrun } || utbetalinger.none { it.dryrun }) {
                        "Kan ikke blande dryrun og ikke-dryrun utbetalinger"
                    }
                    if (utbetalinger.any { it.dryrun }) {
                        return@map Result.catch { AggregateService.utledSimulering(aggregate) }
                            .map(StreamResult::SimuleringOk)
                            .getOrElse(StreamResult::SimuleringError)
                    }
                    Result.catch { AggregateService.utledOppdrag(aggregate) }
                        .map(StreamResult::OppdragOk)
                        .getOrElse(StreamResult::OppdragError)
                }
                .branch({ it is StreamResult.OppdragError }, ::replyOppdragError)
                .branch({ it is StreamResult.SimuleringError }) { replySimuleringError(Fagsystem.TILLEGGSSTØNADER, this) }
                .branch({ it is StreamResult.OppdragOk }, ::replyOppdragOk)
                .branch({ it is StreamResult.SimuleringOk }) { replySimuleringOk(Fagsystem.TILLEGGSSTØNADER, this) }
        }
}

fun Topology.tpStream(
    saker: KTable<SakKey, Set<UtbetalingId>>,
    kafka: Streams,
) {
    consume(Topics.tp)
        .repartition(Topics.tp, 3, "from-${Topics.tp.name}")
        .merge(consume(Topics.tpIntern))
        .map { key, payload -> TpTuple(key, deserialize<TpUtbetaling>(Topics.tp.name, payload)) }
        .includeHeader(ORIGINAL_KEY) { it.key }
        .rekey { (_, tp) -> SakKey(SakId(tp.sakId), Fagsystem.TILTAKSPENGER) }
        .leftJoin(Serde.json(), Serde.json(), saker, "tptuple-leftjoin-saker")
        .peek { key, _, saker -> kafkaLog.info("joined with saker on key:$key. Uids: $saker") }
        .includeHeader(FS_KEY) { Fagsystem.TILTAKSPENGER.name }
        .processor(SakSperre.processor(Fagsystem.TILTAKSPENGER, { it.key }, { it.value.dryrun }))
        .branch(Guard::ifNoPerioder, Guard::replyOkTp)
        .default {
            this.map { sakKey, (req, uids) -> TpDto.splitToDomain(sakKey.sakId, req.key, req.value, uids) }
                .rekey { _, dtos -> dtos.first().originalKey }
                .map { utbetalinger ->
                    val store = kafka.getStore(Stores.utbetalinger)
                    val aggregate = utbetalinger.map { StreamsPair(it, store.getOrNull(it.uid.toString())) }
                    require(utbetalinger.all { it.dryrun } || utbetalinger.none { it.dryrun }) {
                        "Kan ikke blande dryrun og ikke-dryrun utbetalinger"
                    }
                    if (utbetalinger.any { it.dryrun }) {
                        return@map Result.catch { AggregateService.utledSimulering(aggregate) }
                            .map(StreamResult::SimuleringOk)
                            .getOrElse(StreamResult::SimuleringError)
                    }
                    Result.catch { AggregateService.utledOppdrag(aggregate) }
                        .map(StreamResult::OppdragOk)
                        .getOrElse(StreamResult::OppdragError)
                }
                .branch({ it is StreamResult.OppdragError }, ::replyOppdragError)
                .branch({ it is StreamResult.SimuleringError }) { replySimuleringError(Fagsystem.TILTAKSPENGER, this) }
                .branch({ it is StreamResult.OppdragOk }, ::replyOppdragOk)
                .branch({ it is StreamResult.SimuleringOk }) { replySimuleringOk(Fagsystem.TILTAKSPENGER, this) }
        }
}

fun Topology.historiskStream(
    saker: KTable<SakKey, Set<UtbetalingId>>,
    kafka: Streams,
) {
    consume(Topics.historisk)
        .repartition(Topics.historisk, 3, "from-${Topics.historisk.name}")
        .merge(consume(Topics.historiskIntern))
        .map { key, payload -> HistoriskTuple(key, deserialize<HistoriskUtbetaling>(Topics.historisk.name, payload)) }
        .includeHeader(ORIGINAL_KEY) { it.key }
        .rekey { (_, historisk) -> SakKey(SakId(historisk.sakId), Fagsystem.HISTORISK) }
        .leftJoin(Serde.json(), Serde.json(), saker, "historisktuple-leftjoin-saker")
        .peek { key, _, saker -> kafkaLog.info("joined with saker on key:$key. Uids: $saker") }
        .includeHeader(FS_KEY) { Fagsystem.HISTORISK.name }
        .processor(SakSperre.processor(Fagsystem.HISTORISK, { it.key }, { it.value.dryrun }))
        .map { req, uids -> HistoriskUtbetaling.toDomain(req.key, req.value, uids) }
        .rekey { dto -> dto.originalKey }
        .map { new ->
            val store = kafka.getStore(Stores.utbetalinger)
            val aggregate = listOf(StreamsPair(new, store.getOrNull(new.uid.toString())))

            if (new.dryrun) {
                return@map Result.catch { AggregateService.utledSimulering(aggregate) }
                    .map(StreamResult::SimuleringOk)
                    .getOrElse(StreamResult::SimuleringError)
            }

            Result.catch { AggregateService.utledOppdrag(aggregate) }
                .map(StreamResult::OppdragOk)
                .getOrElse(StreamResult::OppdragError)
        }
        .branch({ it is StreamResult.OppdragError }, ::replyOppdragError)
        .branch({ it is StreamResult.SimuleringError }) { replySimuleringError(Fagsystem.HISTORISK, this) }
        .branch({ it is StreamResult.OppdragOk }, ::replyOppdragOk)
        .branch({ it is StreamResult.SimuleringOk }) { replySimuleringOk(Fagsystem.HISTORISK, this) }
}

fun Topology.valpStream(
    saker: KTable<SakKey, Set<UtbetalingId>>,
    kafka: Streams,
) {
    consume(Topics.valp)
        .repartition(Topics.valp, 3, "from-${Topics.valp.name}")
        .merge(consume(Topics.valpIntern))
        .map { key, payload -> ValpTuple(key, deserialize<ValpUtbetaling>(Topics.valp.name, payload)) }
        .includeHeader(ORIGINAL_KEY) { it.key }
        .rekey { (_, valp) -> SakKey(SakId(valp.sakId), Fagsystem.VALP) }
        .leftJoin(Serde.json(), Serde.json(), saker, "valptuple-leftjoin-saker")
        .peek { key, _, saker -> kafkaLog.info("joined with saker on key:$key. Uids: $saker") }
        .includeHeader(FS_KEY) { Fagsystem.VALP.name }
        .processor(SakSperre.processor(Fagsystem.VALP, { it.key }, { it.value.dryrun }))
        .map { req, uids -> ValpUtbetaling.toDomain(req.key, req.value, uids) }
        .rekey { dto -> dto.originalKey }
        .map { new ->
            val store = kafka.getStore(Stores.utbetalinger)
            val aggregate = listOf(StreamsPair(new, store.getOrNull(new.uid.toString())))

            if (new.dryrun) {
                return@map Result.catch { AggregateService.utledSimulering(aggregate) }
                    .map(StreamResult::SimuleringOk)
                    .getOrElse(StreamResult::SimuleringError)
            }

            Result.catch { AggregateService.utledOppdrag(aggregate) }
                .map(StreamResult::OppdragOk)
                .getOrElse(StreamResult::OppdragError)
        }
        .branch({ it is StreamResult.OppdragError }, ::replyOppdragError)
        .branch({ it is StreamResult.SimuleringError }) { replySimuleringError(Fagsystem.VALP, this) }
        .branch({ it is StreamResult.OppdragOk }, ::replyOppdragOk)
        .branch({ it is StreamResult.SimuleringOk }) { replySimuleringOk(Fagsystem.VALP, this) }
}

/**
 * Dagpenger har ikke alltid meldeperioder, 
 * da avbryter vi og svarer med OK med en gang.
 * Dryrun svarer med Info.OkUtenEndring på dryrun-topicet, ellers StatusReply.ok() på status.
 **/
private object Guard {
    // Dagpenger
    fun ifNoMeldeperiode(pair: StreamsPair<DpTuple, Set<UtbetalingId>?>): Boolean {
        val (utbetalinger, saker) = pair.left.value.utbetalinger to pair.right
        val harIngenUtbetaling = utbetalinger.none { it.utbetaltBeløp > 0u }
        return harIngenUtbetaling && saker.isNullOrEmpty()
    }

    fun replyOk(branch: MappedStream<SakKey, StreamsPair<DpTuple, Set<UtbetalingId>?>>) {
        branch.rekey { (dpTuple, _) -> dpTuple.key }
            .branch({ it.left.value.dryrun }) {
                map {
                    appLog.info("idempotens guard (DP) - will reply OK uten endring (dryrun) for sakId=${it.left.value.sakId}")
                    Info.OkUtenEndring(Fagsystem.DAGPENGER)
                }.produce(Topics.dryrunDp)
            }
            .default {
                map {
                    appLog.info("idempotens guard (DP) - will reply OK for sakId=${it.left.value.sakId}")
                    StatusReply.ok()
                }.produce(Topics.status)
            }
    }

    fun ifNoAapUtbetalinger(pair: StreamsPair<AapTuple, Set<UtbetalingId>?>): Boolean {
        val (utbetalinger, saker) = pair.left.value.utbetalinger to pair.right
        return utbetalinger.isEmpty() && saker.isNullOrEmpty()
    }

    fun replyOkAap(branch: MappedStream<SakKey, StreamsPair<AapTuple, Set<UtbetalingId>?>>) {
        branch.rekey { (aapTuple, _) -> aapTuple.key }
            .branch({ it.left.value.dryrun }) {
                map {
                    appLog.info("idempotens guard (AAP) - will reply OK uten endring (dryrun) for sakId=${it.left.value.sakId}")
                    Info.OkUtenEndring(Fagsystem.AAP)
                }.produce(Topics.dryrunAap)
            }
            .default {
                map {
                    appLog.info("idempotens guard (AAP) - will reply OK for sakId=${it.left.value.sakId}")
                    StatusReply.ok()
                }.produce(Topics.status)
            }
    }

    // Tiltakspenger
    fun ifNoPerioder(pair: StreamsPair<TpTuple, Set<UtbetalingId>?>): Boolean {
        val (perioder, saker) = pair.left.value.perioder to pair.right
        return perioder.isEmpty() && saker.isNullOrEmpty()
    }

    fun replyOkTp(branch: MappedStream<SakKey, StreamsPair<TpTuple, Set<UtbetalingId>?>>) {
        branch.rekey { (tpTuple, _) -> tpTuple.key }
            .branch({ it.left.value.dryrun }) {
                map {
                    appLog.info("idempotens guard (TP) - will reply OK uten endring (dryrun) for sakId=${it.left.value.sakId}")
                    Info.OkUtenEndring(Fagsystem.TILTAKSPENGER)
                }.produce(Topics.dryrunTp)
            }
            .default {
                map {
                    appLog.info("idempotens guard (TP) - will reply OK for sakId=${it.left.value.sakId}")
                    StatusReply.ok()
                }.produce(Topics.status)
            }
    }

    // Tilleggsstønader
    fun ifNoUtbetalinger(pair: StreamsPair<TsTuple, Set<UtbetalingId>?>): Boolean {
        if (pair.left.dto != null) appLog.warn("TsTuple.dto is still in use")
        if (pair.left.transactionId != null) appLog.warn("TsTuple.transactionId is still in use")
        val dto = pair.left.value ?: pair.left.dto!!
        val (utbetalinger, saker) = dto.utbetalinger to pair.right
        return utbetalinger.isEmpty() && saker.isNullOrEmpty()
    }

    fun replyOkTs(branch: MappedStream<String, StreamsPair<TsTuple, Set<UtbetalingId>?>>) {
        branch
            .branch({ (it.left.value ?: it.left.dto)?.dryrun == true }) {
                map {
                    appLog.info("idempotens guard (TS) - will reply OK uten endring (dryrun) for sakId=${it.left.value?.sakId}")
                    Info.OkUtenEndring(Fagsystem.TILLEGGSSTØNADER)
                }.produce(Topics.dryrunTs)
            }
            .default {
                map {
                    appLog.info("idempotens guard (TS) - will reply OK for sakId=${it.left.value?.sakId}")
                    StatusReply.ok()
                }.produce(Topics.status)
            }
    }
}

private fun Oppdrag.info(): String {
    val last = oppdrag110?.oppdragsLinje150s?.lastOrNull()
    return """
        ${oppdrag110?.kodeFagomraade ?: "?"} 
        sak:${oppdrag110?.fagsystemId ?: "?"} 
        last.beh:${last?.henvisning ?: "-"} 
        last.delytelse:${last?.delytelseId ?: "-"}
    """.trimMargin()
}

@Serializable
data class KeyValueAndUids(
    val originalKey: String,
    @Serializable(with = OppdragSerializer::class)
    val originalValue: Oppdrag,
    val uids: List<String>,
)

object OppdragSerializer : KSerializer<Oppdrag> {
    private val mapper = XMLMapper<Oppdrag>()
    override val descriptor = PrimitiveSerialDescriptor("Oppdrag", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Oppdrag) = encoder.encodeString(mapper.writeValueAsString(value))
    override fun deserialize(decoder: Decoder): Oppdrag = mapper.readValue(decoder.decodeString())
}

/**
 * Vi må vente med å lagre helved.utbetalinger.v1 til vi har fått en positiv kvittering.
 * Hvis vi ikke klarer å validere med feil og Oppdrag UR svarer med 08 eller 12,
 * så er det fortsatt den forrige utbetalingen som skal gjelde.
 * Vi bruker Oppdrag (request) som kafka-key og må derfor fjerne mmel fra Oppdrag (response) for å trigge en join.
 * Resultatet av joinen kan ikke være null, da har vi en bug.
 * TODO: når vi ikke har utsjekk lengre, skal status utledes her sammen med flyttinga.
 */
fun Topology.successfulUtbetalingStream(pending: KTable<String, Utbetaling>) {
    consume(Topics.oppdrag)
        .merge(consume(Topics.retryOppdrag))
        .processor(Processor { EnrichMetadataProcessor() })
        .filter { key, (oppdrag: Oppdrag, meta) ->
            val hasKvittering = oppdrag.mmel?.alvorlighetsgrad?.trimEnd() in listOf("00", "04")
            if (!hasKvittering) return@filter false

            val uids = meta.headers["uids"].intoUids()
            if (uids.isEmpty()) {
                appLog.info("Håndteres ikke i abetal. Oppdragsinfo: ${oppdrag.info()}")
                return@filter false
            }

            val retries = meta.headers["retries"]?.toIntOrNull() ?: 0
            val maxRetries = meta.headers["maxRetries"]?.toIntOrNull() ?: maxRetriesFor(uids.size)
            val shouldRetry = retries < maxRetries

            appLog.info("Prøver å ferdigstille oppdrag $key med uids ${meta.headers["uids"]} forsøk $retries av $maxRetries")
            if (!shouldRetry) {
                appLog.error("Fant ikke pending utbetaling. Oppdragsinfo: ${oppdrag.info()}")
            }
            shouldRetry
        }
        .flatMapKeyAndValue { key, (oppdrag, meta) ->
            val uids = meta.headers["uids"].intoUids()
            uids.map { uid -> KeyValue(uid, KeyValueAndUids(key, oppdrag, uids)) }
        }
        .leftJoin(Serde.string(), Serde.json(), pending, "pk-leftjoin-pending")
        .branch({ (keyAndValue, pending) -> (pending == null || !pendingMatchesOppdrag(pending, keyAndValue.originalValue)) && keyAndValue.uids.isNotEmpty() }) {
            this.processor(Processor { EnrichMetadataProcessor() })
                .includeHeader("retries") { (_: StreamsPair<KeyValueAndUids, Utbetaling?>, meta) ->
                    val retries = meta.headers["retries"]?.toIntOrNull() ?: 0
                    (retries + 1).toString()
                }
                .includeHeader("uids") { (streamsPair: StreamsPair<KeyValueAndUids, Utbetaling?>) ->
                    streamsPair.left.uids.joinToString(",")
                }
                .mapKeyAndValue { _, (streamsPair: StreamsPair<KeyValueAndUids, Utbetaling?>, _) ->
                    KeyValue(streamsPair.left.originalKey, streamsPair.left.originalValue)
                }
                .produce(Topics.retryOppdrag)
        }
        .branch({ (keyAndValue, pending) -> pending != null && pendingMatchesOppdrag(pending, keyAndValue.originalValue) }) {
            this.map { (_, pending) -> pending!! }
                .produce(Topics.utbetalinger)
        }
        .default {
            forEach { _, (kv: KeyValueAndUids, _) ->
                error("Denne burde ikke oppstå oppdrag: ${kv.originalKey}")
            }
        }
}

private const val defaultMaxRetries = 1000

/**
* retries vil være eksponensiell ved fler uids i et oppdrag.
* Hver gang en uid mangler, vil uids.size antall oppdrag bli produsert til retry-topic.
* f.ek 5 uids i et oppdrag feiler -> 5 retries blir opprettet, disse 5 splitter 5 nye hver = 25 oppdrag opprettes, osv
* Med logaritmisk kalkulere maxRetries får vi kompensert for dette
* uids.size 1    = 1000 retires
* uids.size 2    = 8 retires hver
* uids.size 3    = 5 retires hver
* ...
* uids.size 10   = 2 retires hver
* uids.size 1000 = 1 retires hver
*/
private fun maxRetriesFor(uidCount: Int): Int {
    if (uidCount <= 1) return defaultMaxRetries

    return floor(
        ln(1 + defaultMaxRetries.toDouble() * (uidCount - 1) / uidCount) /
            ln(uidCount.toDouble())
    ).toInt()
}

/**
 * Verifiser at pending utbetaling tilhører dette oppdraget.
 * Uten denne sjekken kan en stale KTable (som ikke har rukket å konsumere
 * den nyeste pending-meldingen) levere forrige generasjon til joinen.
 * Vi sammenligner behandlingId (henvisning i oppdragslinjene) mot pending sin behandlingId.
 */
private fun pendingMatchesOppdrag(pending: Utbetaling, oppdrag: Oppdrag): Boolean {
    val linjer = oppdrag.oppdrag110.oppdragsLinje150s
    if (linjer.isEmpty()) return true // ingen linjer å validere mot, anta match
    val sameBehandlingId = pending.behandlingId.id == linjer.last().henvisning.trimEnd()
    // Oppdrag bestående av fler utbetalinger kan ikke bare se på siste oppdragslinje
    val hasDelytelseId = linjer.any { it.delytelseId.trimEnd() == pending.lastPeriodeId.toString() }
    return sameBehandlingId && hasDelytelseId
}

typealias DryrunAggregate = Pair<Boolean, List<SimulerBeregningRequest>>
typealias OppdragAggregate = Pair<Oppdrag, List<Utbetaling>>

private val DryrunAggregate.isRequested: Boolean get() = first
private val DryrunAggregate.requests: List<SimulerBeregningRequest> get() = second

sealed interface StreamResult {
    data class OppdragOk(val oppdrag: List<OppdragAggregate>) : StreamResult
    data class SimuleringOk(val simulering: DryrunAggregate) : StreamResult

    data class OppdragError(val status: StatusReply) : StreamResult
    data class SimuleringError(val status: StatusReply) : StreamResult
}

private fun replyOppdragOk(branch: MappedStream<String, StreamResult>) {
    val result = branch.map { (it as StreamResult.OppdragOk).oppdrag }
    result.saveUtbetalingerAsPending()
    result.sendOppdrag()
    result.replyOkIfIdempotentOppdrag()
}

private fun replySimuleringOk(fagsystem: Fagsystem, branch: MappedStream<String, StreamResult>) {
    val result = branch.map { (it as StreamResult.SimuleringOk).simulering }
    result.sendSimulering()
    result.replyOkUtenEndringSimulering(fagsystem)
}

private fun replyOppdragError(branch: MappedStream<String, StreamResult>) {
    branch.map { (it as StreamResult.OppdragError).status }.produce(Topics.status)
}

private fun feiletSimulering(fs: Fagsystem, err: StreamResult.SimuleringError): Simulering {
    return Info.Feilet(fs, err.status.error?.msg ?: "ukjent feil")
}

private fun replySimuleringError(fagsystem: Fagsystem, branch: MappedStream<String, StreamResult>) {
    branch.map { it as StreamResult.SimuleringError }
        .branch({ fagsystem == Fagsystem.AAP }) {
            map { feiletSimulering(fagsystem, it) }.produce(Topics.dryrunAap)
        }
        .branch({ fagsystem == Fagsystem.DAGPENGER }) {
            map { feiletSimulering(fagsystem, it) }.produce(Topics.dryrunDp)
        }
        .branch({ fagsystem == Fagsystem.TILLEGGSSTØNADER }) {
            map { feiletSimulering(fagsystem, it) }.produce(Topics.dryrunTs)
        }
        .branch({ fagsystem == Fagsystem.TILTAKSPENGER }) {
            map { feiletSimulering(fagsystem, it) }.produce(Topics.dryrunTp)
        }
        .branch({ fagsystem == Fagsystem.VALP }) {
            map { feiletSimulering(fagsystem, it) }.produce(Topics.dryrunValp)
        }
        .branch({ fagsystem == Fagsystem.HISTORISK }) {
            map { feiletSimulering(fagsystem, it) }.produce(Topics.dryrunHistorisk)
        }
        .default {
            map { it.status.copy(simulering = true) }.produce(Topics.status)
        }
}

private fun MappedStream<String, List<OppdragAggregate>>.replyOkIfIdempotentOppdrag() {
    this
        .filter { it.isEmpty() }
        .map {
            appLog.info("idempotent aggregat kicked in. Will reply OK")
            StatusReply.ok()
        }
        .produce(Topics.status)
}

private fun MappedStream<String, DryrunAggregate>.replyOkUtenEndringSimulering(fagsystem: Fagsystem) {
    val ok = this
        .filter { it.isRequested && it.requests.isEmpty() }
        .map { Info.OkUtenEndring(fagsystem) }

    ok
        .branch({ (it as Info).fagsystem == Fagsystem.AAP }) { produce(Topics.dryrunAap) }
        .branch({ (it as Info).fagsystem == Fagsystem.DAGPENGER }) { produce(Topics.dryrunDp) }
        .branch({ (it as Info).fagsystem == Fagsystem.TILLEGGSSTØNADER }) { produce(Topics.dryrunTs) }
        .branch({ (it as Info).fagsystem == Fagsystem.TILTAKSPENGER }) { produce(Topics.dryrunTp) }
        .branch({ (it as Info).fagsystem == Fagsystem.VALP }) { produce(Topics.dryrunValp) }
        .branch({ (it as Info).fagsystem == Fagsystem.HISTORISK }) { produce(Topics.dryrunHistorisk) }
}

private fun MappedStream<String, List<OppdragAggregate>>.sendOppdrag() {
    val oppdrag = this
        .flatMap { it }
        .includeHeader("uids") { (_, utbetalinger) -> utbetalinger.joinToString(",") { it.uid.toString() } }
        .map { (oppdrag, _) -> oppdrag }

    oppdrag.produce(Topics.oppdrag)
    oppdrag.map(StatusReply::mottatt).produce(Topics.status)
}

private fun MappedStream<String, DryrunAggregate>.sendSimulering() {
    this
        .flatMap { it.requests }
        .produce(Topics.simulering)
}

val oppdragMapper = XMLMapper<Oppdrag>()

private fun MappedStream<String, List<OppdragAggregate>>.saveUtbetalingerAsPending() {
    this
        .flatMap { it }
        .includeHeader("hash_key") { (oppdrag, _) -> oppdragMapper.writeValueAsString(oppdrag).sha256() }
        .flatMapKeyAndValue { _, (_, utbetalinger) -> utbetalinger.map { KeyValue(it.uid.toString(), it) } }
        .produce(Topics.pendingUtbetalinger)
}
