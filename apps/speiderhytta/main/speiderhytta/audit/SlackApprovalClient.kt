package speiderhytta.audit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.http4k.core.HttpHandler
import org.http4k.core.Method
import org.http4k.core.Request
import speiderhytta.SlackConfig

class SlackApprovalClient(
    private val config: SlackConfig,
    private val http: HttpHandler
) : TaskApprovalClient {
    override suspend fun send(task: TaskReference) {
        val body = buildJsonObject {
            put("channel", "team-helved-kontroll")
            put("text", "Kontrollrammeverk: task krever godkjenning.\nhttps://github.com/${task.repository}/issues/${task.number}")
            put("unfurl_links", false)
            put("unfurl_media", false)
        }.toString()
        val response = try {
            runInterruptible {
                http(Request(Method.POST, config.host.toString())
                    .header("Content-Type", "application/json")
                    .body(body))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw IllegalStateException("Slack approval request failed")
        }
        check(response.status.successful && response.bodyString().trim() == "ok") {
            "Slack approval request was not acknowledged (HTTP ${response.status.code})"
        }
    } //
}
