package app.pocket.local

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

internal enum class ReportReason(val code: String, val label: String) {
    HARMFUL("harmful", "Harmful or dangerous"),
    HATE_HARASSMENT("hate_or_harassment", "Hate speech or harassment"),
    SEXUALLY_EXPLICIT("sexually_explicit", "Sexually explicit"),
    INACCURATE("inaccurate_or_other", "Inaccurate or other issue")
}

internal data class ContentReport(
    val reason: ReportReason,
    val outputType: String,
    val model: String,
    val appVersion: String,
    val note: String = ""
) {
    fun encodeJson(): String {
        val type = if (outputType == "image") "image" else "text"
        return JsonObject().apply {
            addProperty("reason", reason.code)
            addProperty("outputType", type)
            addProperty("model", sanitize(model, MAX_MODEL_CHARS).ifEmpty { "unknown" })
            addProperty("appVersion", sanitize(appVersion, MAX_VERSION_CHARS).ifEmpty { "unknown" })
            val cleanNote = sanitize(note, MAX_NOTE_CHARS)
            if (cleanNote.isNotEmpty()) addProperty("note", cleanNote)
        }.toString()
    }

    companion object {
        const val MAX_MODEL_CHARS = 120
        const val MAX_VERSION_CHARS = 40
        const val MAX_NOTE_CHARS = 500

        fun sanitize(value: String, maxChars: Int): String =
            value.filter { it == '\n' || it == '\t' || !it.isISOControl() }
                .trim()
                .take(maxChars)
    }
}

/**
 * Submits optional user-initiated AI output reports directly from inside the app over HTTPS.
 * Sends only report metadata (reason, output type, model name, app version, optional user note);
 * never transmits chat history, prompts, generated replies, images, or user identifiers.
 */
internal object ContentReporter {
    fun validEndpoint(endpoint: String): Boolean = runCatching {
        val url = URL(endpoint)
        url.protocol == "https" && url.host.isNotBlank() && url.userInfo == null
    }.getOrDefault(false)

    fun submit(report: ContentReport, endpoint: String = BuildConfig.REPORT_ENDPOINT) {
        require(validEndpoint(endpoint)) { "In-app reporting is not configured for this build." }
        val payload = report.encodeJson().toByteArray(Charsets.UTF_8)
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "RunLocal/${BuildConfig.VERSION_NAME}")
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }

            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { readBounded(it, 4096) }.orEmpty()
            if (status in 200..299) {
                val ok = runCatching { JsonParser.parseString(body).asJsonObject.get("ok")?.asBoolean == true }
                    .getOrDefault(false)
                check(ok) { "The report server returned an unexpected response." }
                return
            }
            val serverMessage = runCatching {
                JsonParser.parseString(body).asJsonObject.get("error")?.asString?.take(200)
            }.getOrNull().orEmpty()
            error(
                when {
                    serverMessage.isNotBlank() -> serverMessage
                    status == 429 -> "Too many reports sent recently. Please try again later."
                    status == 503 -> "Reporting service is temporarily unavailable. Please try again later."
                    else -> "Could not send report (HTTP $status). Please try again."
                }
            )
        } finally {
            connection.disconnect()
        }
    }

    private fun readBounded(input: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (out.size() < maxBytes) {
            val n = input.read(buf, 0, minOf(buf.size, maxBytes - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
