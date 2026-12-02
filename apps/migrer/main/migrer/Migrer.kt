package migrer

import io.micrometer.core.instrument.binder.logging.LogbackMetrics
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import libs.kafka.KafkaStreams
import libs.kafka.Streams
import libs.kafka.Topology
import libs.utils.Log
import org.http4k.core.HttpHandler
import org.http4k.core.then
import org.http4k.filter.MicrometerMetrics
import org.http4k.filter.ServerFilters
import org.http4k.routing.routes
import org.http4k.server.ServerConfig
import org.http4k.server.SunHttpLoom
import org.http4k.server.asServer
import java.net.URI
import java.net.ConnectException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

fun main() {
    Thread.currentThread().setUncaughtExceptionHandler { _, e ->
        Log.error("Uhåndtert feil ${e.javaClass.canonicalName}", e)
    }

    val app = migrer()
    val server = app.handler
        .asServer(SunHttpLoom(8080, ServerConfig.StopMode.Graceful(Duration.ofSeconds(50))))
        .start()

    Runtime.getRuntime().addShutdownHook(Thread {
        try {
            app.close()
        } finally {
            server.stop()
        }
    })

    server.block()
}

class Migrer(val handler: HttpHandler, private val closeables: List<AutoCloseable>) : AutoCloseable {
    override fun close() = closeables.forEach { it.close() }
}

fun migrer(
    config: Config = Config(),
    kafka: Streams = KafkaStreams(),
    peis: PeisClient = PeisClient(config),
    service: Service = Service(peis),
    topology: Topology = createTopology(kafka, service)
): Migrer {
    val prometheus = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    val logbackMetrics = LogbackMetrics().also { it.bindTo(prometheus) }

    val handler = ServerFilters.MicrometerMetrics.RequestTimer(prometheus)
        .then(ServerFilters.MicrometerMetrics.RequestCounter(prometheus))
        .then(routes(
            probes(kafka, prometheus),
            migrationRoutes(service),
        ))


    // prefetch all old to new uids for dagpenge utbetalinger
    service.loadUids()

    // val httpClient = HttpClient.newBuilder()
    //     .connectTimeout(Duration.ofSeconds(1))
    //     .build()
    //
    // Pause migration while abetal is ready; resume while it is unavailable.
    // kafka.start(topology, config.kafka, prometheus) {
    //     runCatching {
    //         val request = HttpRequest.newBuilder()
    //             .uri(URI("${config.abetal}/actuator/ready"))
    //             .timeout(Duration.ofSeconds(2))
    //             .GET()
    //             .build()
    //         httpClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() in 500..599
    //     }.getOrElse { it is ConnectException }
    // }

    return Migrer(
        handler,
        listOf(
            // kafka,
            AutoCloseable { service.logSummary() }, logbackMetrics, AutoCloseable { prometheus.close() }
        )
    )
}
