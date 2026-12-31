package app.pocket.local

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class TranscriptionAdaptersTest {
    private val catalog = File("src/main/assets/model-catalog.json").readText()

    private fun spec(id: String): SpeechModelSpec {
        val listing = ModelCatalog.parse(catalog, strictAdapters = true).single { it.id == id }
        assertEquals(ModelTask.DICTATE, listing.task)
        assertTrue(listing.experimental)
        assertEquals("CPU", listing.processor)
        val spec = (listing.source as CatalogSource.Speech).spec
        assertEquals(spec, RecipeAdapter.decode(RecipeAdapter.encode(spec)))
        assertThrows(IllegalArgumentException::class.java) {
            transcriptionConfig(spec, File("test"), ProcessingBackend.GPU)
        }
        return spec
    }

    @Test fun tinyAsrUsesGreedyTransducerWithJoiner() {
        val model = transcriptionConfig(spec("tinyasr-en"), File("test"), ProcessingBackend.CPU)
        assertEquals("cpu", model.provider)
        assertEquals(File("test/joiner.onnx").absolutePath, model.transducer.joiner)
        assertEquals(File("test/encoder.onnx").absolutePath, model.transducer.encoder)
        assertEquals(File("test/decoder.onnx").absolutePath, model.transducer.decoder)
        assertTrue(model.cohereTranscribe.encoder.isEmpty())
    }

    @Test fun cohereUsesV2LanguageDetectionAndSeparateDecoder() {
        val model = transcriptionConfig(spec("cohere-transcribe-2-nano"), File("test"), ProcessingBackend.CPU)
        assertEquals("auto", model.cohereTranscribe.language)
        assertEquals(File("test/encoder.onnx").absolutePath, model.cohereTranscribe.encoder)
        assertEquals(File("test/decoder.onnx").absolutePath, model.cohereTranscribe.decoder)
        assertTrue(model.transducer.joiner.isEmpty())
    }

    @Test fun rejectMixedRevisionsAndUnsupportedLanguages() {
        val revision = spec("tinyasr-en").files.first().revision
        assertThrows(IllegalArgumentException::class.java) {
            ModelCatalog.parse(catalog.replaceFirst(revision, "0".repeat(40)), strictAdapters = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ModelCatalog.parse(catalog.replace("\"language\": \"auto\"", "\"language\": \"hi\""), strictAdapters = true)
        }
    }

    // Opt in with RUNLOCAL_ASR_FIXTURES and -PnativeSmokeDir pointing to a host Sherpa JNI build.
    @Test fun hostTranscriptionUsesAppWavReaderAndCachedRecognizer() {
        val root = System.getenv("RUNLOCAL_ASR_FIXTURES")
        org.junit.Assume.assumeTrue(!root.isNullOrBlank())
        SherpaRecognizerCache().use { cache ->
            fun decode(id: String, clip: String): String {
                val dir = File(root, id)
                return cache.transcribe(spec(id), dir, File(dir, clip), { false })
            }
            val tiny = decode("tinyasr-en", "0.wav")
            assertTrue(tiny.contains("communication", ignoreCase = true))
            val cohere = "cohere-transcribe-2-nano"
            val english = decode(cohere, "en_us-1671__row_000110.wav")
            assertTrue(english.contains("Congress", ignoreCase = true))
            val french = decode(cohere, "fr_fr-1735__row_000425.wav")
            assertTrue(french.contains("chercheurs", ignoreCase = true))
            assertEquals(tiny, decode("tinyasr-en", "0.wav"))
        }
    }

    @Test fun longRecordingSplitsNearSilenceWithoutDroppingOrRepeatingSamples() {
        val rate = 8000
        val samples = FloatArray(120 * rate) { (it + 1).toFloat() }
        samples.fill(0f, 29 * rate, 30 * rate)
        val parts = cohereSegments(samples, rate).toList()
        assertTrue(parts.first().size in 29 * rate..30 * rate)
        assertTrue(parts.all { it.size in rate..32 * rate })
        var offset = 0
        for (part in parts) {
            assertArrayEquals(samples.copyOfRange(offset, offset + part.size), part, 0f)
            offset += part.size
        }
        assertEquals(samples.size, offset)
        val short = FloatArray(rate)
        assertSame(short, cohereSegments(short, rate).single())
    }
}
