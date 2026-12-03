package abetal

import libs.kafka.JsonSerde
import libs.kafka.Serdes
import libs.kafka.Store
import libs.kafka.StreamsPair
import libs.kafka.StringSerde
import libs.kafka.Topology
import libs.kafka.kafkaLog
import libs.kafka.processor.Processor
import kotlinx.serialization.Serializable
import models.*
import org.apache.kafka.streams.kstream.Consumed
import org.apache.kafka.streams.processor.api.ProcessorContext
import org.apache.kafka.streams.processor.api.ProcessorSupplier
import org.apache.kafka.streams.processor.api.Record
import org.apache.kafka.streams.state.KeyValueStore
import org.apache.kafka.streams.state.StoreBuilder
import org.apache.kafka.streams.state.Stores as KafkaStores
import kotlin.time.Duration.Companion.hours

/**
 * Sperrer nye utbetalinger på en sak så lenge forrige utbetaling på saken ikke har fått terminal status (OK eller FEILET).
 *
 * Saker og utbetalinger blir først oppdatert etter positiv kvittering fra Oppdrag UR.
 * Kommer det en ny utbetaling før det, blir den utledet fra utdatert tilstand.
 * Da kan begge oppdragene få kodeEndring NY, kjedingen blir feil og vi risikerer dobbeltutbetaling.
 *
 * Sperren lagres lokalt per SakKey (samme partisjon som joinen mot saker), så sjekk og sperring skjer atomisk.
 * Status for transaksjonen som holder sperren slås opp i en global store bygget fra helved.status.v1.
 */
object SakSperre {
    fun sperrer(fagsystem: Fagsystem) = Store("helved.sak-sperre-${fagsystem.name.lowercase().replace("ø", "o")}-state-store-v1", Serdes(JsonSerde.kotlinx<SakKey>(), JsonSerde.kotlinx<Sperre>()))
    val statuser = Store("${Topics.status.name}-siste-status-state-store-v1", Serdes(StringSerde, JsonSerde.kotlinx<Status>()))

    private val terminal = setOf(Status.OK, Status.FEILET)

    /**
     * Status blir publisert i samme transaksjon som sperren settes, eller rett etter.
     * Mangler statusen lenge etter, har den blitt slettet av retention på helved.status.v1 (og storen bygget på nytt).
     */
    private val maksTidUtenStatus = 1.hours

    @Serializable
    data class Sperre(val key: String, val opprettetMs: Long)

    fun Topology.globalStatusStore() {
        intercept {
            addGlobalStore(
                KafkaStores.keyValueStoreBuilder(
                    KafkaStores.persistentKeyValueStore(statuser.name),
                    statuser.serde.key,
                    statuser.serde.value,
                ).withLoggingDisabled(),
                Topics.status.name,
                Consumed.with(Topics.status.serdes.key, Topics.status.serdes.value).withName("consume-${Topics.status.name}-siste-status"),
                ProcessorSupplier { SisteStatusProcessor() },
            )
        }
    }

    /**
     * Slipper gjennom dryrun uten å sperre.
     * Kaster 409 som blir til status FEILET på original-key via [StatusOnProcessingErrorHandler].
     * Samme key som allerede holder sperren blir droppet, ellers ville vi overskrevet statusen til den pågående transaksjonen.
     */
    fun <L, R> processor(
        fagsystem: Fagsystem,
        originalKey: (L) -> String,
        dryrun: (L) -> Boolean,
    ): Processor<SakKey, StreamsPair<L, R>, SakKey, StreamsPair<L, R>> {
        val sperrer = sperrer(fagsystem)
        return Processor(object : ProcessorSupplier<SakKey, StreamsPair<L, R>, SakKey, StreamsPair<L, R>> {
            override fun stores(): Set<StoreBuilder<*>> = setOf(
                KafkaStores.keyValueStoreBuilder(
                    KafkaStores.persistentKeyValueStore(sperrer.name),
                    sperrer.serde.key,
                    sperrer.serde.value,
                )
            )

            override fun get() = SakSperreProcessor<L, R>(sperrer.name, originalKey, dryrun)
        })
    }

    private class SakSperreProcessor<L, R>(
        private val storeName: String,
        private val originalKey: (L) -> String,
        private val dryrun: (L) -> Boolean,
    ) : org.apache.kafka.streams.processor.api.Processor<SakKey, StreamsPair<L, R>, SakKey, StreamsPair<L, R>> {
        private lateinit var context: ProcessorContext<SakKey, StreamsPair<L, R>>
        private lateinit var sperrer: KeyValueStore<SakKey, Sperre>
        private lateinit var statuser: KeyValueStore<String, Status>

        override fun init(context: ProcessorContext<SakKey, StreamsPair<L, R>>) {
            this.context = context
            sperrer = context.getStateStore(storeName)
            statuser = context.getStateStore(SakSperre.statuser.name)
        }

        override fun process(record: Record<SakKey, StreamsPair<L, R>>) {
            val request = record.value().left
            if (dryrun(request)) return context.forward(record)

            val sakKey = record.key()
            val key = originalKey(request)
            val sperre = sperrer.get(sakKey)

            when {
                sperre == null || erFerdig(sperre, record.timestamp()) -> {
                    sperrer.put(sakKey, Sperre(key, record.timestamp()))
                    context.forward(record)
                }

                sperre.key == key -> {
                    kafkaLog.warn("Ignorerer duplikat av $key på sak ${sakKey.sakId.id} (${sakKey.fagsystem}) som fortsatt er under behandling")
                }

                else -> {
                    kafkaLog.warn("Sak ${sakKey.sakId.id} (${sakKey.fagsystem}) er sperret av ${sperre.key} med status ${statuser.get(sperre.key)}. Avviser $key")
                    conflict(DocumentedErrors.Async.Utbetaling.UTBETALING_UNDER_BEHANDLING)
                }
            }
        }

        private fun erFerdig(sperre: Sperre, nowMs: Long): Boolean {
            return when (statuser.get(sperre.key)) {
                null -> nowMs - sperre.opprettetMs > maksTidUtenStatus.inWholeMilliseconds
                in terminal -> true
                else -> false
            }
        }
    }

    /**
     * HOS_OPPDRAG kan bli publisert etter at kvitteringen (OK/FEILET) er publisert.
     * Vi lar derfor ikke HOS_OPPDRAG overskrive en terminal status.
     */
    private class SisteStatusProcessor : org.apache.kafka.streams.processor.api.Processor<String, StatusReply, Void, Void> {
        private lateinit var store: KeyValueStore<String, Status>

        override fun init(context: ProcessorContext<Void, Void>) {
            store = context.getStateStore(statuser.name)
        }

        override fun process(record: Record<String, StatusReply>) {
            val key = record.key() ?: return
            val reply = record.value() ?: return
            if (reply.simulering) return
            if (reply.status == Status.HOS_OPPDRAG && store.get(key) in terminal) return
            store.put(key, reply.status)
        }
    }
}
