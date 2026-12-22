package branntaarn

import org.http4k.core.*
import libs.utils.appLog

class SlackClient(
    private val config: Config,
    private val http: HttpHandler,
) {
    fun postAggregated(grouped: Map<String, List<ManglendeKvittering>>) {
        if (grouped.isEmpty()) return
        post(jsonAggregated(grouped, config))
    }

    fun postPendingMismatches(mismatches: List<PendingMismatch>) {
        if (mismatches.isEmpty()) return
        post(jsonPendingMismatches(mismatches, config))
    }

    fun postDobbeltutbetalinger(suspects: List<Dobbeltutbetaling>) {
        if (suspects.isEmpty()) return
        post(jsonDobbeltutbetalinger(suspects, config))
    }

    private fun post(body: String) {
        val response = http(
            Request(Method.POST, config.slack.host.toString())
                .header("Content-Type", "application/json")
                .body(body)
        )
        if (!response.status.successful) {
            appLog.warn("Failed to post Slack alert: ${response.status}")
        }
    }
}

private fun jsonAggregated(
    grouped: Map<String, List<Brann>>,
    config: Config
): String {
    val totalCount = grouped.values.sumOf { it.size }
    val fagsystemCount = grouped.size
    val fagsystemText = if (fagsystemCount == 1) "fagsystem" else "fagsystems"

    val blocks = buildList {
        // Header
        add("""
        {
          "type": "header",
          "text": {
            "type": "plain_text",
            "text": "${emoji(config)} Branntårn Alert (${config.nais.cluster})",
            "emoji": true
          }
        }
        """.trimIndent())

        // Summary
        add("""
        {
          "type": "section",
          "text": {
            "type": "mrkdwn",
            "text": "*$totalCount missing kvitteringer across $fagsystemCount $fagsystemText*"
          }
        }
        """.trimIndent())

        add("""{"type": "divider"}""")

        // Per-fagsystem sections (sorted alphabetically)
        grouped.entries.sortedBy { it.key }.forEach { (fagsystem, branner) ->
            val sakIds = branner.map { it.sakId }
            val displayLimit = 20
            val sakIdText = if (sakIds.size <= displayLimit) {
                sakIds.joinToString(", ")
            } else {
                val shown = sakIds.take(displayLimit).joinToString(", ")
                val remaining = sakIds.size - displayLimit
                "$shown _(+$remaining more not shown)_"
            }

            add("""
            {
              "type": "section",
              "text": {
                "type": "mrkdwn",
                "text": "*$fagsystem* - ${branner.size} missing\nSak: $sakIdText"
              }
            }
            """.trimIndent())

            add("""{"type": "divider"}""")
        }
    }

    return """{
  "channel": "team-hel-ved-alerts",
  "blocks": [
    ${blocks.joinToString(",\n    ")}
  ]
}"""
}

private fun emoji(config: Config): String {
    return when (config.nais.cluster) {
        "prod-gcp" -> "🔥"
        else -> ""
    }
}

private fun jsonPendingMismatches(
    mismatches: List<PendingMismatch>,
    config: Config
): String {
    val grouped = mismatches.groupBy { it.fagsystem ?: "ukjent" }
    val totalCount = mismatches.size
    val fagsystemCount = grouped.size
    val fagsystemText = if (fagsystemCount == 1) "fagsystem" else "fagsystems"

    val blocks = buildList {
        add("""
        {
          "type": "header",
          "text": {
            "type": "plain_text",
            "text": "${emoji(config)} Pending Mismatch Alert (${config.nais.cluster})",
            "emoji": true
          }
        }
        """.trimIndent())

        add("""
        {
          "type": "section",
          "text": {
            "type": "mrkdwn",
            "text": "*$totalCount pending/utbetaling mismatch(es) across $fagsystemCount $fagsystemText*\nPeriodene i pending og utbetaling samsvarer ikke."
          }
        }
        """.trimIndent())

        add("""{"type": "divider"}""")

        grouped.entries.sortedBy { it.key }.forEach { (fagsystem, items) ->
            val displayLimit = 20
            val uidText = if (items.size <= displayLimit) {
                items.joinToString(", ") { it.uid }
            } else {
                val shown = items.take(displayLimit).joinToString(", ") { it.uid }
                val remaining = items.size - displayLimit
                "$shown _(+$remaining more not shown)_"
            }

            add("""
            {
              "type": "section",
              "text": {
                "type": "mrkdwn",
                "text": "*$fagsystem* - ${items.size} mismatch(es)\nUID: $uidText"
              }
            }
            """.trimIndent())

            add("""{"type": "divider"}""")
        }
    }

    return """{
  "channel": "team-hel-ved-alerts",
  "blocks": [
    ${blocks.joinToString(",\n    ")}
  ]
}"""
}

internal fun jsonDobbeltutbetalinger(suspects: List<Dobbeltutbetaling>, config: Config): String {
    val totalCount = suspects.size

    val blocks = buildList {
        add("""
        {
          "type": "header",
          "text": {
            "type": "plain_text",
            "text": "${emoji(config)} Dobbeltutbetaling oppdaget (${config.nais.cluster})",
            "emoji": true
          }
        }
        """.trimIndent())

        add("""
        {
          "type": "section",
          "text": {
            "type": "mrkdwn",
            "text": "*$totalCount dobbeltutbetaling(er) funnet siste 24 timer*\nSamme betalingslinje er bekreftet OK mer enn én gang."
          }
        }
        """.trimIndent())

        add("""{"type": "divider"}""")

        val displayLimit = 20
        suspects.take(displayLimit).forEach { suspect ->
            val peisenUrl = Uri.of("${config.peisen.host}/sak")
                .query("sakId", suspect.sakId)
                .query("fagsystem", suspect.fagsystem)
            add("""
            {
              "type": "section",
              "text": {
                "type": "mrkdwn",
                "text": "*${suspect.sakId}* — ${suspect.fagsystem}\nPeriode: ${suspect.fom} – ${suspect.tom} | Beløp: ${suspect.beløp} | Antall OK: ${suspect.antallKilder}"
              },
              "accessory": {
                "type": "button",
                "text": { "type": "plain_text", "text": "peisen :wood:", "emoji": true },
                "url": "$peisenUrl",
                "action_id": "button-action-4"
              }
            }
            """.trimIndent())

            add("""{"type": "divider"}""")
        }

        if (suspects.size > displayLimit) {
            val remaining = suspects.size - displayLimit
            add("""
            {
              "type": "section",
              "text": {
                "type": "mrkdwn",
                "text": "_(+$remaining flere ikke vist)_"
              }
            }
            """.trimIndent())
        }
    }

    return """{
  "channel": "team-hel-ved-alerts",
  "blocks": [
    ${blocks.joinToString(",\n    ")}
  ]
}"""
}
