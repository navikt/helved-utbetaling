package migrer

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import libs.kafka.StreamsConfig
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder

class PeisFake : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("localhost", 0), 0)
    val requests = mutableListOf<Map<String, String>>()
    var status = 200
    var response: (Map<String, String>) -> Page = { Page(emptyList(), 0) }
    val config: Config

    init {
        server.createContext("/api/messages") { exchange ->
            val query = exchange.requestURI.rawQuery.split("&").associate { parameter ->
                val (key, value) = parameter.split("=", limit = 2)
                key to URLDecoder.decode(value, Charsets.UTF_8)
            }
            requests.add(query)
            val body = Json.encodeToString(response(query)).toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        config = Config(
            peis = URI("http://localhost:${server.address.port}").toURL(),
            kafka = StreamsConfig(applicationId = "migrer-test", brokers = "localhost:9092", ssl = null)
        )
    }

    fun messages(vararg messages: models.DpUtbetaling) {
        val items = messages.mapIndexed { index, message -> Daos("$index", Json.encodeToString(message)) }
        response = { query ->
            val page = query.getValue("page").toInt()
            val pageSize = query.getValue("pageSize").toInt()
            Page(items.drop((page - 1) * pageSize).take(pageSize), items.size)
        }
    }

    override fun close() = server.stop(0)
}
