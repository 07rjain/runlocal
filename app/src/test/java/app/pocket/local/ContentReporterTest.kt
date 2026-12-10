package app.pocket.local

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class ContentReporterTest {
    @Test fun encodesBoundedMetadataOnlyPayload() {
        val longNote = "a".repeat(ContentReport.MAX_NOTE_CHARS + 50)
        val report = ContentReport(
            reason = ReportReason.HARMFUL,
            outputType = "text",
            model = "  Qwen3 0.6B\u0000  ",
            appVersion = "1.0.0-rc16",
            note = "  $longNote  "
        )
        val json = JsonParser.parseString(report.encodeJson()).asJsonObject
        assertEquals("harmful", json.get("reason").asString)
        assertEquals("text", json.get("outputType").asString)
        assertEquals("Qwen3 0.6B", json.get("model").asString)
        assertEquals("1.0.0-rc16", json.get("appVersion").asString)
        assertEquals(ContentReport.MAX_NOTE_CHARS, json.get("note").asString.length)
        assertFalse(json.has("prompt"))
        assertFalse(json.has("reply"))
    }

    @Test fun omitsEmptyOptionalNoteAndNormalizesOutputType() {
        val report = ContentReport(
            reason = ReportReason.INACCURATE,
            outputType = "image",
            model = "",
            appVersion = "",
            note = "   "
        )
        val json = JsonParser.parseString(report.encodeJson()).asJsonObject
        assertEquals("image", json.get("outputType").asString)
        assertEquals("unknown", json.get("model").asString)
        assertEquals("unknown", json.get("appVersion").asString)
        assertFalse(json.has("note"))
    }

    @Test fun validatesHttpsEndpointsOnly() {
        assertTrue(ContentReporter.validEndpoint("https://runlocal-android.vercel.app/api/report"))
        assertFalse(ContentReporter.validEndpoint("http://runlocal-android.vercel.app/api/report"))
        assertFalse(ContentReporter.validEndpoint("https://user@runlocal-android.vercel.app/api/report"))
        assertFalse(ContentReporter.validEndpoint(""))
    }
}
