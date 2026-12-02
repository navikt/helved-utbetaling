package migrer

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import libs.utils.env
import java.net.URL
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant

data class AzureConfig(
    val tokenEndpoint: URL = env("AZURE_OPENID_CONFIG_TOKEN_ENDPOINT"),
    val clientId: String = env("AZURE_APP_CLIENT_ID"),
    val clientSecret: String = env("AZURE_APP_CLIENT_SECRET")
)

class AzureTokenProvider(
    private val config: AzureConfig,
    private val scope: String,
    private val client: HttpClient,
    private val now: () -> Instant = Instant::now
) {
    private val json = Json { ignoreUnknownKeys = true }
    private var cached: CachedToken? = null

    @Synchronized
    fun accessToken(): String {
        val requestedAt = now()
        cached?.takeIf { requestedAt.isBefore(it.expiresAt) }?.let { return it.accessToken }

        val response = client.send(tokenRequest(), HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() in 200..299) {
            "Azure token provider returned HTTP ${response.statusCode()}"
        }
        val token = json.decodeFromString<AzureToken>(response.body())
        check(token.access_token.isNotBlank() && token.expires_in > 0) {
            "Azure token provider returned an invalid token"
        }
        // Refresh before expiry, using request time so network latency cannot extend token lifetime.
        cached = CachedToken(token.access_token, requestedAt.plusSeconds(token.expires_in - 60))
        return token.access_token
    }

    private fun tokenRequest(): HttpRequest {
        val body = mapOf(
            "client_id" to config.clientId,
            "client_secret" to config.clientSecret,
            "scope" to scope,
            "grant_type" to "client_credentials"
        ).entries.joinToString("&") { (key, value) ->
            "$key=${URLEncoder.encode(value, Charsets.UTF_8)}"
        }
        return HttpRequest.newBuilder()
            .uri(config.tokenEndpoint.toURI())
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
    }
}

private data class CachedToken(val accessToken: String, val expiresAt: Instant)

@Serializable
private data class AzureToken(val access_token: String, val expires_in: Long)
