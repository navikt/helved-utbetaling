package migrer

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import models.DpUtbetaling
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant

class PeisClient(
    private val config: Config,
    private val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build(),
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val azure: AzureTokenProvider = AzureTokenProvider(config.azure, config.peisScope, client)
) {
    fun fetchPage(topic: String, page: Int, cutoff: Instant, pageSize: Int = 500): Page {
        require(page > 0) { "Page must be positive" }
        require(pageSize > 0) { "Page size must be positive" }
        val query = mapOf(
            "topics" to topic,
            "page" to page.toString(),
            "pageSize" to pageSize.toString(),
            "orderBy" to "timestamp",
            "direction" to "ASC",
            "tom" to cutoff.toString()
        ).entries.joinToString("&") { (key, value) ->
            "$key=${URLEncoder.encode(value, Charsets.UTF_8)}"
        }
        val request = HttpRequest.newBuilder()
            .uri(URI("${config.peis.toString().trimEnd('/')}/api/messages?$query"))
            .timeout(Duration.ofSeconds(60))
            .header("Authorization", "Bearer ${azure.accessToken()}")
            .GET()
            .build()

        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == 200) {
            "Peisschtappern returned HTTP ${response.statusCode()}"
        }
        return json.decodeFromString<Page>(response.body())
    }

    fun fetchMessages(
        topic: String,
        cutoff: Instant = Instant.now(),
        pageSize: Int = 500,
        onMessage: (Daos) -> Unit
    ): Int {
        var page = 1
        var fetched = 0
        var total: Int? = null
        while (true) {
            val response = fetchPage(topic, page, cutoff, pageSize)
            val expectedTotal = total ?: response.total.also { total = it }
            check(expectedTotal >= 0 && response.total == expectedTotal) {
                "Peisschtappern record count changed while fetching $topic"
            }
            check(response.items.size <= pageSize && response.items.size <= expectedTotal - fetched) {
                "Peisschtappern returned too many records on page $page for $topic"
            }
            check(response.items.isNotEmpty() || fetched == expectedTotal) {
                "Peisschtappern returned an empty page before all records were fetched for $topic"
            }
            response.items.forEach(onMessage)
            fetched += response.items.size
            if (fetched == expectedTotal) return fetched
            check(response.items.size == pageSize) {
                "Peisschtappern returned an incomplete page before all records were fetched for $topic"
            }
            page++
        }
    }

    fun fetchDpMessages(
        cutoff: Instant = Instant.now(),
        pageSize: Int = 500,
        onMessage: (DpUtbetaling) -> Unit
    ): Int = fetchMessages("teamdagpenger.utbetaling.v1", cutoff, pageSize) { message ->
        message.value?.let { value ->
            onMessage(json.decodeFromString<DpUtbetaling>(value))
        }
    }
}

@Serializable
data class Page(
    val items: List<Daos>,
    val total: Int,
)

@Serializable
data class Daos(
    val key: String,
    val value: String?,
    val headers: List<Header> = emptyList()
)

@Serializable
data class Header(
    val key: String,
    val value: String?,
)
