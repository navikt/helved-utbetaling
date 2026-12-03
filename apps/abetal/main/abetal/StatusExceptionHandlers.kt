package abetal

import libs.kafka.KotlinxSerializer
import kotlinx.serialization.serializer
import libs.kafka.kafkaLog
import models.ApiError
import models.Fagsystem
import models.StatusReply
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.StringSerializer
import org.apache.kafka.streams.errors.ErrorHandlerContext
import org.apache.kafka.streams.errors.ProcessingExceptionHandler
import org.apache.kafka.streams.processor.api.Record

class StatusOnProcessingErrorHandler : ProcessingExceptionHandler {
    override fun configure(configs: MutableMap<String, *>) {}

    override fun handleError(
        context: ErrorHandlerContext,
        record: Record<*, *>,
        exception: Exception,
    ): ProcessingExceptionHandler.Response {
        val key = context.headers().lastHeader(ORIGINAL_KEY)
            ?.value()
            ?.let(::resolveKey)
            ?: runCatching { context.sourceRawKey() }
                .getOrNull()
                ?.let(::resolveKey)
            ?: return ProcessingExceptionHandler.Response.resume()

        val error = when (exception) {
            is ApiError -> exception
            is DeserialiseringFeiletException -> ApiError(400, exception.summary())
            else -> ApiError(500, "Feil ved prosessering av melding fra ${context.topic()} (partition=${context.partition()}, offset=${context.offset()}): ${exception.summary()}")
        }

        when {
            error.statusCode >= 500 -> kafkaLog.error(error.msg, error)
            error.statusCode >= 400 -> kafkaLog.warn(error.msg, error)
        }

        val fagsystem = fagsystemForTopic(context.topic()) ?: return ProcessingExceptionHandler.Response.resume()

        val statusRecord = statusRecord(
            key = key,
            timestamp = context.timestamp(),
            error = error,
            fagsystem = fagsystem,
        )
        return ProcessingExceptionHandler.Response.resume(listOf(statusRecord))
    }
}

private fun statusRecord(
    key: String,
    timestamp: Long,
    error: ApiError,
    fagsystem: Fagsystem,
): ProducerRecord<ByteArray?, ByteArray?> {
    val record = ProducerRecord(
        Topics.status.name,
        null,
        timestamp,
        StringSerializer().serialize(Topics.status.name, key),
        KotlinxSerializer(serializer<StatusReply>()).serialize(Topics.status.name, StatusReply.err(error))
    )
    record.headers().add(FS_KEY, fagsystem.name.toByteArray(Charsets.UTF_8))
    return record
}

private fun fagsystemForTopic(topic: String): Fagsystem? = when (topic) {
    Topics.dp.name, Topics.dpIntern.name -> Fagsystem.DAGPENGER
    Topics.aap.name, Topics.aapIntern.name -> Fagsystem.AAP
    Topics.ts.name, Topics.tsIntern.name -> Fagsystem.TILLEGGSSTØNADER
    Topics.tp.name, Topics.tpIntern.name -> Fagsystem.TILTAKSPENGER
    Topics.historisk.name, Topics.historiskIntern.name -> Fagsystem.HISTORISK
    Topics.valp.name, Topics.valpIntern.name -> Fagsystem.VALP
    else -> when {
        topic.contains("from-${Topics.dp.name}") || topic.contains("dptuple-") -> Fagsystem.DAGPENGER
        topic.contains("from-${Topics.aap.name}") || topic.contains("aaptuple-") -> Fagsystem.AAP
        topic.contains("from-${Topics.ts.name}") || topic.contains("tstuple-") -> Fagsystem.TILLEGGSSTØNADER
        topic.contains("from-${Topics.tp.name}") || topic.contains("tptuple-") -> Fagsystem.TILTAKSPENGER
        topic.contains("from-${Topics.historisk.name}") || topic.contains("historisktuple-") -> Fagsystem.HISTORISK
        topic.contains("from-${Topics.valp.name}") || topic.contains("valptuple-") -> Fagsystem.VALP
        else -> null
    }
}

private fun resolveKey(key: ByteArray?): String? =
    key?.toString(Charsets.UTF_8).takeUnless { it.isNullOrBlank() }

private fun Throwable.summary(): String {
    val cause = message
        ?.replace('\n', ' ')
        ?.trim()
        ?.take(500)
    return if (cause.isNullOrBlank()) javaClass.simpleName else "${javaClass.simpleName}: $cause"
}
