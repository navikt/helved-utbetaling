package migrer

import libs.kafka.StreamsConfig
import libs.utils.env
import java.net.URI
import java.net.URL
import java.util.*

data class Config(
    val abetal: URL = URI("http://abetal").toURL(),
    val peis: URL = URI("http://peisschtappern").toURL(),
    val peisScope: String = env("PEISSCHTAPPERN_SCOPE"),
    val azure: AzureConfig = AzureConfig(),
    val kafka: StreamsConfig = StreamsConfig(
        additionalProperties = Properties().apply {
            this[org.apache.kafka.streams.StreamsConfig.RETRY_BACKOFF_MS_CONFIG] = 1000
            this[org.apache.kafka.streams.StreamsConfig.RECONNECT_BACKOFF_MS_CONFIG] = 1000
            this[org.apache.kafka.streams.StreamsConfig.RECONNECT_BACKOFF_MAX_MS_CONFIG] = 5000
        }
    ),
)
