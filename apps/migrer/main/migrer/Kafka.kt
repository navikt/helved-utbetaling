package migrer

import libs.kafka.*
import libs.kafka.processor.EnrichMetadataProcessor
import libs.kafka.processor.Processor
import models.*

object Topics {
    val utbetalinger = Topic("helved.utbetalinger.v1", json<Utbetaling>())
    val status = Topic("helved.status.v1", json<StatusReply>())
}

const val MIGRATED = "MigratedUIdFrom"

fun createTopology(kafka: Streams, service: Service): Topology = topology {
    consume(Topics.status)

    val utbetalinger = consume(Topics.utbetalinger)
        .filter { it.fagsystem == Fagsystem.DAGPENGER }
        .processor(Processor { EnrichMetadataProcessor() })
        .filter { (_, meta) -> meta.headers[MIGRATED] == null }
        .flatMapKeyAndValue { key, (dto, _) ->
            val newUid = service.getNewUId(dto)
            if (newUid == null) emptyList() else listOf(KeyValue(key, dto to newUid))
        }
        .includeHeader(MIGRATED) { (dto, _) -> dto.uid.toString() }

    utbetalinger
        .mapKeyAndValue { _, (dto, newUid) ->
            KeyValue(newUid.toString(), dto.copy(uid = newUid))
        }
        .produce(Topics.utbetalinger)

    // syntetisk DELETE for å fjerne fra saker-topicet
    // tombstone for å fjerne den fra utbetalinger-topic
    utbetalinger
        .map { (dto, _) -> dto.copy(action = Action.DELETE) }
        .produce(Topics.utbetalinger)
        // TODO: tombstone alle som er migrerte
}
