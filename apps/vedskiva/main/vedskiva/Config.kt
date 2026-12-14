package vedskiva

import libs.auth.AzureConfig
import libs.kafka.StreamsConfig
import libs.jdbc.JdbcConfig
import libs.utils.env

data class Config(
    val kafka: StreamsConfig = StreamsConfig(),
    val jdbc: JdbcConfig = JdbcConfig(
        url = env("DB_JDBC_URL"),
    ),
    val azure: AzureConfig = AzureConfig()
)
