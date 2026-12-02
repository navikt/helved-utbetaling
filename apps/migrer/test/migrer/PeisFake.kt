package migrer

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import libs.kafka.StreamsConfig
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder

class PeisFake : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("localhost", 0), 0)
    val requests = mutableListOf<Map<String, String>>()
    val authorizationHeaders = mutableListOf<String?>()
    val tokenRequests = mutableListOf<Map<String, String>>()
    var status = 200
    var tokenStatus = 200
    var token = "peisschtappern-access-token"
    var expiresIn = 3600L
    var response: (Map<String, String>) -> Page = { Page(emptyList(), 0) }
    val config: Config

    init {
        server.createContext("/api/messages") { exchange ->
            val query = parameters(exchange.requestURI.rawQuery)
            requests.add(query)
            val authorization = exchange.requestHeaders.getFirst("Authorization")
            authorizationHeaders.add(authorization)
            val authorized = authorization == "Bearer $token"
            val body = if (authorized) Json.encodeToString(response(query)) else "Unauthorized"
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(if (authorized) status else 401, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/oauth2/v2.0/token") { exchange ->
            tokenRequests.add(parameters(exchange.requestBody.bufferedReader().use { it.readText() }))
            val body = buildJsonObject {
                put("access_token", token)
                put("expires_in", expiresIn)
                put("token_type", "Bearer")
            }.toString().toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(tokenStatus, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        config = Config(
            peis = URI("http://localhost:${server.address.port}").toURL(),
            peisScope = "api://dev-gcp.helved.peisschtappern/.default",
            azure = AzureConfig(
                tokenEndpoint = URI("http://localhost:${server.address.port}/oauth2/v2.0/token").toURL(),
                clientId = "migrer-test-client",
                clientSecret = "test-secret+/=& "
            ),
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

    private fun parameters(body: String): Map<String, String> = body.split("&").associate { parameter ->
        val (key, value) = parameter.split("=", limit = 2)
        key to URLDecoder.decode(value, Charsets.UTF_8)
    }
}
